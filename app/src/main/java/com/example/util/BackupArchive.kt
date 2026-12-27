package com.example.util

import android.content.Context
import org.json.JSONObject
import java.io.*
import java.util.zip.ZipFile
import java.util.zip.CRC32

/** No live file is replaced during validation. Room references fresh immutable covers. */
internal object BackupArchive {
    const val MAX_ROW = 4 * 1024 * 1024
    const val MAX_COVER = 16L * 1024 * 1024
    private const val MB = 1024L * 1024
    private const val LIMIT = 2048L * MB

    private fun InputStream.copyLimited(out: OutputStream, limit: Long, crc: Long? = null): Long {
        val buf = ByteArray(32768)
        val check = CRC32()
        var count = 0L
        while (true) {
            val n = read(buf)
            if (n < 0) break
            count += n
            require(count <= limit) { "Backup exceeds size limit" }
            check.update(buf, 0, n)
            out.write(buf, 0, n)
        }
        require(crc == null || check.value == crc) { "Damaged archive entry" }
        return count
    }

    fun metadata(input: InputStream): String = ByteArrayOutputStream().also {
        input.copyLimited(it, 32 * MB)
    }.toString("UTF-8")

    fun validate(root: JSONObject) {
        require(!root.has("format") || root.getString("format") == "novel_hoarder_archive")
        require(!root.has("version") || root.getInt("version") in 1..3) { "Unsupported backup version" }
        val books = root.getJSONArray("books")
        val ids = HashSet<String>()
        for (i in 0 until books.length()) {
            val book = books.getJSONObject(i)
            val id = book.getString("id")
            require(id.isNotBlank() && ids.add(id)) { "Invalid or duplicate book ID" }
            book.getString("title")
        }
    }

    fun verify(file: File) {
        ZipFile(file).use { zip ->
            val root = JSONObject(zip.getInputStream(requireNotNull(zip.getEntry("backup_metadata.json"))).use(::metadata))
            validate(root)
            require(zip.size() <= 50000) { "Too many backup files" }
            val sink = object : OutputStream() {
                override fun write(b: Int) {}
                override fun write(b: ByteArray, off: Int, len: Int) {}
            }
            var remaining = LIMIT
            for (e in zip.entries().asSequence()) {
                if (e.name.startsWith("covers/")) require(e.size <= MAX_COVER) { "Cover exceeds 16 MB" }
                remaining -= zip.getInputStream(e).use { it.copyLimited(sink, remaining, e.crc) }
            }
            repeat(root.getJSONArray("books").length()) { require(zip.getEntry("chapters/$it.jsonl") != null) }
        }
    }

    suspend fun stage(context: Context, input: InputStream, apply: suspend (JSONObject, List<File>) -> Int): Int {
        val temp = File(context.cacheDir, "restore-" + java.util.UUID.randomUUID())
        check(temp.mkdirs())
        try {
            val source = File(temp, "source.zip")
            source.outputStream().use { input.copyLimited(it, LIMIT) }
            val root: JSONObject
            val files = mutableMapOf<String, File>()
            ZipFile(source).use { zip ->
                require(zip.size() in 1..50000)
                var remaining = LIMIT
                for (e in zip.entries().asSequence()) {
                    if (e.isDirectory) continue
                    val name = e.name
                    val cap = when {
                        name == "backup_metadata.json" || name == "backup.json" -> 32 * MB
                        name.matches(Regex("chapters/[0-9]+[.]jsonl")) -> LIMIT
                        name.startsWith("covers/") && name == "covers/" + File(name).name -> MAX_COVER
                        else -> error("Unexpected backup entry $name")
                    }
                    require(name !in files && e.size in 0L..minOf(cap, remaining))
                    val file = File(temp, files.size.toString())
                    file.outputStream().use { out ->
                        remaining -= zip.getInputStream(e).use { it.copyLimited(out, e.size, e.crc) }
                    }
                    files[name] = file
                }
                val meta = files.filterKeys { !it.contains('/') }.values.single()
                root = JSONObject(meta.readText())
                validate(root)
            }
            val books = root.getJSONArray("books")
            val chapters = mutableListOf<File>()
            val ids = HashSet<String>()
            if (root.optInt("version") == 3) {
                repeat(books.length()) { i ->
                    val file = files.getValue("chapters/$i.jsonl")
                    val owner = books.getJSONObject(i).getString("id")
                    file.inputStream().use { input ->
                        var len = 0
                        val chunk = ByteArray(32768)
                        while (true) {
                            val n = input.read(chunk)
                            if (n < 0) break
                            for (j in 0 until n) {
                                len = if (chunk[j].toInt() == 10) 0 else len + 1
                                require(len <= MAX_ROW) { "Chapter too large" }
                            }
                        }
                    }
                    file.forEachLine { line ->
                        val row = JSONObject(line)
                        require(row.getString("bookId") == owner && row.getString("id").isNotBlank() &&
                            ids.add(row.getString("id"))) { "Invalid chapter entry" }
                        row.getString("content")
                    }
                    chapters += file
                }
            }
            require(chapters.size == files.keys.count { it.startsWith("chapters/") })
            val covers = File(context.filesDir, "covers").apply { mkdirs() }
            val copied = mutableListOf<File>()
            try {
              repeat(books.length()) { i ->
                val b = books.getJSONObject(i)
                val old = File(b.optString("coverLocalPath")).name
                val cover = files["covers/$old"]
                if (cover != null) {
                    val dest = File.createTempFile("restored-", ".img", covers)
                    copied += dest
                    cover.copyTo(dest, overwrite = true)
                    b.put("coverLocalPath", dest.absolutePath)
                } else b.remove("coverLocalPath")
              }
              return apply(root, chapters)
            } catch (e: Throwable) {
                copied.forEach { it.delete() }
                throw e
            }
        } finally { temp.deleteRecursively() }
    }
}

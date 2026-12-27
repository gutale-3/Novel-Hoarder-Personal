package com.example.sync

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.util.Base64
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.local.AppDatabase
import com.example.data.local.BookEntity
import com.example.data.local.ChapterEntity
import com.example.data.repository.NovelRepository
import com.example.data.sync.CloudStore
import com.example.data.sync.CloudSync
import com.example.data.sync.SyncCrypto
import com.example.data.sync.SyncDevices
import com.example.util.ContentHash
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/** Signing in with a username and password, against the real sync server code (needs node). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AccountSyncTest {
    private val base: Context = ApplicationProvider.getApplicationContext()
    private val phones = mutableListOf<Phone>()
    private var server: Process? = null

    /** Locked to an old password's space, like the live server. */
    private val url: String by lazy {
        val script = listOf("../sync-server/local-server.mjs", "sync-server/local-server.mjs").map(::File).firstOrNull { it.exists() }
        assumeTrue("sync-server not found", script != null)
        val process = runCatching {
            ProcessBuilder("node", script!!.path, "0").apply {
                environment()["ALLOWED_SPACES"] = SyncCrypto.fromPassword(OLD).space
                redirectErrorStream(true)
            }.start()
        }.getOrNull()
        assumeTrue("node is not installed", process != null)
        server = process
        "http://127.0.0.1:" + process!!.inputStream.bufferedReader().readLine().substringAfter("listening ").trim()
    }

    private inner class Phone(private val tag: String) : ContextWrapper(base) {
        override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = baseContext.getSharedPreferences("$tag-$name", mode)
        override fun getApplicationContext(): Context = this
        override fun getCacheDir(): File = File(baseContext.cacheDir, "phone-$tag").apply { mkdirs() }
        val savedList get() = cacheDir.listFiles()!!.singleOrNull { it.name.startsWith("sync_list_") }
        val db = Room.inMemoryDatabaseBuilder(baseContext, AppDatabase::class.java).allowMainThreadQueries().build()
        val repo = NovelRepository(db.bookDao())
        val sync = CloudSync(this, repo).apply { setServiceUrl(url) }
        init { phones += this }
        suspend fun add(id: String) = repo.insertBookAndChapters(
            BookEntity(id, "https://site/$id", "Novel $id", "A", "", null, null, null, 1),
            listOf(ChapterEntity("${id}_1", id, "1", 1, "One", "https://site/$id/1", "text of $id", hash = ContentHash.of("text of $id")))
        )
        suspend fun full() { sync.syncNow().getOrThrow(); sync.syncText().getOrThrow() }
        suspend fun novels() = repo.getAllBooks().map { it.id }.sorted()
    }

    @After fun close() { phones.forEach { it.db.close() }; server?.destroy() }

    @Test fun sameUsernameAndPasswordConnectsPhones(): Unit = runBlocking {
        val a = Phone("a"); val b = Phone("b")
        a.add("x"); b.add("y")
        a.sync.signIn("Admin", "my secret 1", create = true).getOrThrow(); a.full()
        b.sync.signIn(" admin ", "my secret 1", create = false).getOrThrow(); b.full()
        a.full()
        assertEquals(listOf("x", "y"), a.novels())
        assertEquals(listOf("x", "y"), b.novels())
        assertEquals("text of x", b.repo.getChapter("x_1")!!.content)
        assertEquals("admin", b.sync.username())
        b.sync.signOut()
        assertNull(b.sync.username())
    }

    @Test fun mistakesAreExplainedAndChangeNothing(): Unit = runBlocking {
        val a = Phone("c"); a.add("x")
        a.sync.signIn("reader", "my secret 1", create = true).getOrThrow()
        val b = Phone("d")
        assertTrue(b.sync.signIn("reader", "my secret 2", create = false).exceptionOrNull() is CloudStore.WrongPasswordException)
        assertTrue(b.sync.signIn("raeder", "my secret 1", create = false).exceptionOrNull()!!.message!!.contains("no account with"))
        assertTrue(b.sync.signIn("reader", "other pass", create = true).exceptionOrNull()!!.message!!.contains("taken"))
        assertTrue(b.sync.signIn("no", "my secret 1", create = true).isFailure)
        assertTrue(b.sync.signIn("reader2", "short", create = true).isFailure)
        assertTrue(!b.sync.hasPassword())
        // A failed switch leaves the phone signed in where it was.
        a.sync.signIn("reader", "wrong one", create = false)
        assertEquals("reader", a.sync.username())
        a.sync.syncNow().getOrThrow()
    }

    @Test fun anOldPasswordPhoneCanMoveToAUsername(): Unit = runBlocking {
        val a = Phone("e"); val b = Phone("f")
        a.add("x"); a.sync.setPassword(OLD).getOrThrow(); a.full()
        assertNull(a.sync.username())
        a.sync.signIn("mover", "my secret 1", create = true).getOrThrow(); a.full()
        b.sync.signIn("mover", "my secret 1", create = false).getOrThrow(); b.full()
        assertEquals(listOf("x"), b.novels())
        assertEquals("text of x", b.repo.getChapter("x_1")!!.content)
        // The old password still opens the old copy.
        val c = Phone("g"); c.sync.setPassword(OLD).getOrThrow()
        assertEquals(listOf("x"), c.novels())
    }

    @Test fun aDamagedCopyOfTheListIsReplaced_andSigningOutRemovesIt(): Unit = runBlocking {
        val a = Phone("h"); val b = Phone("i")
        a.add("x"); a.sync.signIn("copies", "my secret 1", create = true).getOrThrow()
        b.sync.signIn("copies", "my secret 1", create = false).getOrThrow()
        val good = b.savedList!!.readText()
        // Same start, so the server answers "you have it already", but the rest can't be read.
        b.savedList!!.writeText(good.take(60) + "AAAA" + good.drop(64))
        b.sync.syncNow().getOrThrow()
        assertEquals(good, b.savedList!!.readText())
        // Another phone's change is still noticed.
        a.add("y"); a.sync.syncNow().getOrThrow(); b.sync.syncNow().getOrThrow()
        assertEquals(listOf("x", "y"), b.novels())
        b.sync.signOut()
        assertNull(b.savedList)
    }

    @Test fun devicesShowWhetherTheyMatch_andWhatCameFromWhere(): Unit = runBlocking {
        val a = Phone("j"); val b = Phone("k")
        a.add("x"); a.sync.signIn("counting", "my secret 1", create = true).getOrThrow()
        b.add("y"); b.sync.signIn("counting", "my secret 1", create = false).getOrThrow()
        assertEquals(listOf(true to 2, false to 1), b.sync.devices().map { it.isThis to it.novels })
        assertTrue(b.sync.history().first().text.contains("Got “Novel x” from another device"))
        a.sync.syncNow().getOrThrow(); b.sync.syncNow().getOrThrow()
        for (p in listOf(a, b)) assertEquals("Both devices have the same 2 novels.", SyncDevices.summary(p.sync.devices()))
        val listed = a.sync.history().size
        a.sync.syncNow().getOrThrow()
        assertEquals("a sync with nothing new isn't listed", listed, a.sync.history().size)
        assertTrue(a.sync.storageUsed()!!.let { it.bytes in 1 until it.limit })
        b.sync.signOut(); assertTrue(b.sync.devices().isEmpty())
    }

    @Test fun chapterTextCanWaitForWifi_whileTheListStillSyncs(): Unit = runBlocking {
        val a = Phone("l"); val b = Phone("m")
        a.add("x"); a.sync.signIn("wifi", "my secret 1", create = true).getOrThrow(); a.full()
        b.sync.isMeteredNetwork = { true }; b.sync.setTextOnWifiOnly(true)
        b.sync.signIn("wifi", "my secret 1", create = false).getOrThrow(); b.full()
        assertEquals(listOf("x"), b.novels())
        assertEquals("", b.repo.getChapter("x_1")!!.content)
        assertTrue(b.sync.textStatus().message.contains("waiting for Wi-Fi"))
        b.sync.isMeteredNetwork = { false }; b.full()
        assertEquals("text of x", b.repo.getChapter("x_1")!!.content)
    }

    /** Versions before 132 stored files uncompressed. */
    @Test fun olderFilesCanBeRead_andOlderVersionsCantMisreadNewOnes() {
        val crypto = SyncCrypto.fromAccount("admin", "password one")
        val key = SecretKeySpec(Base64.decode(crypto.export().split("|")[2], Base64.NO_WRAP), "AES")
        fun oldEncrypt(plain: String): String {
            val iv = ByteArray(12) { it.toByte() }
            val c = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, iv)) }
            return Base64.encodeToString(iv + c.doFinal(plain.toByteArray()), Base64.NO_WRAP)
        }
        fun oldDecrypt(text: String): String {
            val all = Base64.decode(text, Base64.NO_WRAP)
            val c = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, all, 0, 12)) }
            return String(c.doFinal(all, 12, all.size - 12))
        }
        val text = "{\"list\":\"Ünïcode 小说 " + "word ".repeat(2000) + "\"}"
        assertEquals(text, oldDecrypt(oldEncrypt(text)))
        assertEquals(text, crypto.decrypt(oldEncrypt(text)))
        val now = crypto.encrypt(text)
        assertEquals(text, crypto.decrypt(now))
        assertTrue(now.length * 10 < text.length)
        for (size in 0..40) assertTrue(runCatching { oldDecrypt(crypto.encrypt("x".repeat(size))) }.isFailure)
    }

    @Test fun theUsernamePicksTheMailboxAndThePasswordTheKey() {
        val one = SyncCrypto.fromAccount("Admin", "password one")
        val two = SyncCrypto.fromAccount("admin", "password two")
        assertEquals(one.space, two.space)
        assertNotEquals(one.token, two.token)
        assertTrue(runCatching { two.decrypt(one.encrypt("secret")) }.isFailure)
        assertNotEquals(one.space, SyncCrypto.fromAccount("admin2", "password one").space)
    }

    private companion object { const val OLD = "correct horse battery" }
}

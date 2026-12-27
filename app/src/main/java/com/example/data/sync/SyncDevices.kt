package com.example.data.sync

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.provider.Settings
import com.example.util.ContentHash
import org.json.JSONObject
import java.util.UUID

/** One phone or tablet signed in to the account, as it last described itself. */
data class SyncDevice(val id: String, val name: String, val novels: Int, val library: String, val at: Long, val isThis: Boolean)

/**
 * A small shared file in which every device writes how many novels it has, so that each one can show
 * whether they all match. It is separate from the shared list so that app versions that don't know it
 * neither remove it nor sync more often because of it. Two devices writing at the same moment can drop
 * one entry; that device adds itself again on its next sync.
 */
internal class SyncDevices(private val context: Context, private val prefs: SharedPreferences) {

    private val ownId: String
        get() = prefs.getString(KEY_ID, null)
            ?: UUID.randomUUID().toString().take(8).also { prefs.edit().putString(KEY_ID, it).apply() }

    private fun ownName(): String =
        runCatching { Settings.Global.getString(context.contentResolver, "device_name") }.getOrNull()?.trim()?.takeIf { it.isNotEmpty() }
            ?: Build.MODEL?.takeIf { it.isNotBlank() } ?: "Android device"

    /** This device's entry is refreshed when its library changed, or once an hour to show it is still in use. */
    fun update(read: () -> String?, write: (String) -> Unit, bookIds: Collection<String>, now: Long = System.currentTimeMillis()) {
        val all = read()?.let { runCatching { JSONObject(it) }.getOrNull() } ?: JSONObject()
        val name = ownName()
        val library = ContentHash.of(bookIds.sorted().joinToString("\n"))
        val own = all.optJSONObject(ownId)
        val current = own != null && own.optString("name") == name && own.optString("library") == library &&
            now - own.optLong("at") in 0 until REFRESH_MS
        if (!current) {
            for (id in all.keys().asSequence().toList()) {
                if (now - (all.optJSONObject(id)?.optLong("at") ?: 0L) > FORGET_MS) all.remove(id)
            }
            all.put(ownId, JSONObject().put("name", name).put("novels", bookIds.size).put("library", library).put("at", now))
            write(all.toString())
        }
        prefs.edit().putString(KEY_SEEN, all.toString()).apply()
    }

    /** As of the last sync, this device first. */
    fun known(): List<SyncDevice> {
        val all = prefs.getString(KEY_SEEN, null)?.let { runCatching { JSONObject(it) }.getOrNull() } ?: return emptyList()
        return all.keys().asSequence().mapNotNull { id ->
            all.optJSONObject(id)?.let {
                SyncDevice(id, it.optString("name"), it.optInt("novels"), it.optString("library"), it.optLong("at"), id == ownId)
            }
        }.sortedWith(compareByDescending<SyncDevice> { it.isThis }.thenByDescending { it.at }).toList()
    }

    companion object {
        const val FILE = "devices.json"
        private const val KEY_ID = "device_id"
        const val KEY_SEEN = "devices_seen"
        private const val REFRESH_MS = 60 * 60 * 1000L
        private const val FORGET_MS = 30 * 24 * 60 * 60 * 1000L

        /** One plain sentence that says whether the devices match. */
        fun summary(devices: List<SyncDevice>): String {
            val own = devices.firstOrNull { it.isThis } ?: return ""
            fun novels(n: Int) = if (n == 1) "1 novel" else "$n novels"
            val others = devices.filterNot { it.isThis }
            val different = others.filter { it.library != own.library }
            return when {
                others.isEmpty() -> "${novels(own.novels)} on this device. No other device has synced with this version yet."
                different.isEmpty() -> "${if (devices.size == 2) "Both devices have" else "All ${devices.size} devices have"} the same ${novels(own.novels)}."
                else -> "Not the same yet: open Inkvault on ${different.joinToString(" and ") { it.name }} and tap Sync now, then do the same here."
            }
        }
    }
}

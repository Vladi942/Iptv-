package de.meinprojekt.iptvplayer

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

enum class AfrMode(val label: String) {
    OFF("Aus"),
    SEAMLESS_ONLY("Nahtlos (Standard)"),
    ALWAYS("Immer (inkl. TV-Moduswechsel)")
}

data class PlaylistConfig(
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    val sourceType: String, // "url" oder "file"
    val url: String = "",
    val epgUrl: String = "", // manuelle Override-URL oder leer -> auto aus #EXTM3U
    val autoEpgUrl: String = "",
    val catchupCorrectionHours: Int = 0,
    val lastUpdatedMs: Long = 0L
) {
    val effectiveEpgUrl: String
        get() = epgUrl.ifBlank { autoEpgUrl }.trim()
}

data class Channel(
    val id: String,
    val playlistId: String,
    val name: String,
    val url: String,
    val group: String = "Allgemein",
    val logo: String? = null,
    val tvgId: String = "",
    val catchupMode: String = "",
    val catchupSource: String = "",
    val catchupDays: Int = 7,
    val catchupCorrectionHours: Int = 0
) {
    val favoriteKey: String get() = "$playlistId|$url"
    val hasCatchUp: Boolean
        get() = catchupMode.isNotBlank() || catchupSource.isNotBlank()
}

data class EpgProgram(
    val channelId: String,
    val title: String,
    val description: String = "",
    val startMs: Long,
    val endMs: Long
) {
    fun isLive(nowMs: Long): Boolean = nowMs in startMs until endMs
    fun isPast(nowMs: Long): Boolean = endMs <= nowMs
}

data class AppSettings(
    val activePlaylistId: String = ALL_PLAYLISTS_ID,
    val epgRefreshIntervalMinutes: Int = 720, // 0 = manuell, sonst min. 15 Min (WorkManager)
    val lastEpgSyncMs: Long = 0L,
    val controlsOpacity: Float = 0.85f,       // 0.2f .. 1.0f
    val controlsTimeoutSeconds: Int = 4,      // 0 = nie automatisch ausblenden
    val autoPlayLastChannel: Boolean = false,
    val lastChannelPlaylistId: String = "",
    val lastChannelUrl: String = "",
    val afrMode: AfrMode = AfrMode.SEAMLESS_ONLY
) {
    companion object {
        const val ALL_PLAYLISTS_ID = "__all__"
        const val FAVORITES_ORDER_KEY = "__favorites__"
    }
}

class IptvStore(context: Context) {
    private val prefs = context.getSharedPreferences("iptv_store_v2", Context.MODE_PRIVATE)
    val playlistsDir: File = File(context.filesDir, "playlists").apply { mkdirs() }
    val epgCacheFile: File = File(context.filesDir, "epg_cache.json")

    fun playlistFile(playlistId: String): File = File(playlistsDir, "$playlistId.m3u")

    fun loadPlaylists(): List<PlaylistConfig> = runCatching {
        val arr = JSONArray(prefs.getString("playlists", "[]") ?: "[]")
        List(arr.length()) { i ->
            val o = arr.getJSONObject(i)
            PlaylistConfig(
                id = o.getString("id"),
                name = o.getString("name"),
                sourceType = o.optString("sourceType", "url"),
                url = o.optString("url", ""),
                epgUrl = o.optString("epgUrl", ""),
                autoEpgUrl = o.optString("autoEpgUrl", ""),
                catchupCorrectionHours = o.optInt("catchupCorrectionHours", 0),
                lastUpdatedMs = o.optLong("lastUpdatedMs", 0L)
            )
        }
    }.getOrDefault(emptyList())

    fun savePlaylists(list: List<PlaylistConfig>) {
        val arr = JSONArray()
        list.forEach { p ->
            arr.put(
                JSONObject().apply {
                    put("id", p.id)
                    put("name", p.name)
                    put("sourceType", p.sourceType)
                    put("url", p.url)
                    put("epgUrl", p.epgUrl)
                    put("autoEpgUrl", p.autoEpgUrl)
                    put("catchupCorrectionHours", p.catchupCorrectionHours)
                    put("lastUpdatedMs", p.lastUpdatedMs)
                }
            )
        }
        prefs.edit().putString("playlists", arr.toString()).apply()
    }

    fun loadFavoritesOrder(): List<String> = runCatching {
        val arr = JSONArray(prefs.getString("favorites_order", "[]") ?: "[]")
        List(arr.length()) { i -> arr.getString(i) }
    }.getOrDefault(emptyList())

    fun saveFavoritesOrder(order: List<String>) {
        val arr = JSONArray()
        order.forEach { arr.put(it) }
        prefs.edit().putString("favorites_order", arr.toString()).apply()
    }

    fun loadChannelOrder(scopeKey: String): List<String> = runCatching {
        val arr = JSONArray(prefs.getString("order_$scopeKey", "[]") ?: "[]")
        List(arr.length()) { i -> arr.getString(i) }
    }.getOrDefault(emptyList())

    fun saveChannelOrder(scopeKey: String, orderedUrls: List<String>) {
        val arr = JSONArray()
        orderedUrls.forEach { arr.put(it) }
        prefs.edit().putString("order_$scopeKey", arr.toString()).apply()
    }

    fun removeChannelOrder(scopeKey: String) {
        prefs.edit().remove("order_$scopeKey").apply()
    }

    fun loadSettings(): AppSettings = runCatching {
        val afrName = prefs.getString("afrMode", AfrMode.SEAMLESS_ONLY.name)
        AppSettings(
            activePlaylistId = prefs.getString("activePlaylistId", AppSettings.ALL_PLAYLISTS_ID)
                ?: AppSettings.ALL_PLAYLISTS_ID,
            epgRefreshIntervalMinutes = prefs.getInt("epgRefreshIntervalMinutes", 720),
            lastEpgSyncMs = prefs.getLong("lastEpgSyncMs", 0L),
            controlsOpacity = prefs.getFloat("controlsOpacity", 0.85f).coerceIn(0.2f, 1.0f),
            controlsTimeoutSeconds = prefs.getInt("controlsTimeoutSeconds", 4).coerceIn(0, 15),
            autoPlayLastChannel = prefs.getBoolean("autoPlayLastChannel", false),
            lastChannelPlaylistId = prefs.getString("lastChannelPlaylistId", "") ?: "",
            lastChannelUrl = prefs.getString("lastChannelUrl", "") ?: "",
            afrMode = AfrMode.entries.firstOrNull { it.name == afrName } ?: AfrMode.SEAMLESS_ONLY
        )
    }.getOrDefault(AppSettings())

    fun saveSettings(s: AppSettings) {
        prefs.edit()
            .putString("activePlaylistId", s.activePlaylistId)
            .putInt("epgRefreshIntervalMinutes", s.epgRefreshIntervalMinutes)
            .putLong("lastEpgSyncMs", s.lastEpgSyncMs)
            .putFloat("controlsOpacity", s.controlsOpacity.coerceIn(0.2f, 1.0f))
            .putInt("controlsTimeoutSeconds", s.controlsTimeoutSeconds.coerceIn(0, 15))
            .putBoolean("autoPlayLastChannel", s.autoPlayLastChannel)
            .putString("lastChannelPlaylistId", s.lastChannelPlaylistId)
            .putString("lastChannelUrl", s.lastChannelUrl)
            .putString("afrMode", s.afrMode.name)
            .apply()
    }

    fun saveEpgCache(map: Map<String, List<EpgProgram>>) {
        val root = JSONObject()
        map.forEach { (chKey, programs) ->
            val arr = JSONArray()
            programs.forEach { pr ->
                arr.put(
                    JSONObject().apply {
                        put("c", pr.channelId)
                        put("t", pr.title)
                        put("d", pr.description)
                        put("s", pr.startMs)
                        put("e", pr.endMs)
                    }
                )
            }
            root.put(chKey, arr)
        }
        epgCacheFile.writeText(root.toString())
    }

    fun loadEpgCache(): Map<String, List<EpgProgram>> = runCatching {
        if (!epgCacheFile.exists()) return emptyMap()
        val root = JSONObject(epgCacheFile.readText())
        val out = mutableMapOf<String, List<EpgProgram>>()
        val keys = root.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            val arr = root.getJSONArray(k)
            val list = List(arr.length()) { i ->
                val o = arr.getJSONObject(i)
                EpgProgram(
                    channelId = o.getString("c"),
                    title = o.getString("t"),
                    description = o.optString("d", ""),
                    startMs = o.getLong("s"),
                    endMs = o.getLong("e")
                )
            }
            out[k] = list
        }
        out
    }.getOrDefault(emptyMap())
}

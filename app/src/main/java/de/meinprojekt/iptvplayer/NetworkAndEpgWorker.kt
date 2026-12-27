package de.meinprojekt.iptvplayer

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.util.Locale
import java.util.concurrent.TimeUnit

object NetworkClient {
    val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(45, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    suspend fun downloadText(url: String): String = withContext(Dispatchers.IO) {
        val req = Request.Builder()
            .url(url.trim())
            .header("User-Agent", "IPTV-Player/1.0")
            .build()
        http.newCall(req).execute().use { res ->
            if (!res.isSuccessful) throw IOException("HTTP ${res.code}: Download fehlgeschlagen.")
            res.body?.string() ?: throw IOException("Leere Serverantwort.")
        }
    }

    suspend fun syncAllEpg(context: Context): Map<String, List<EpgProgram>> =
        withContext(Dispatchers.IO) {
            val store = IptvStore(context)
            val playlists = store.loadPlaylists()
            val allowedKeys = mutableSetOf<String>()
            val epgUrls = mutableSetOf<String>()

            playlists.forEach { pl ->
                val f = store.playlistFile(pl.id)
                if (f.exists()) {
                    val parsed = M3uParser.parse(pl.id, f.readText())
                    parsed.channels.forEach { ch ->
                        if (ch.tvgId.isNotBlank()) allowedKeys.add(ch.tvgId.lowercase(Locale.ROOT))
                        allowedKeys.add(ch.name.lowercase(Locale.ROOT))
                    }
                }
                if (pl.effectiveEpgUrl.isNotBlank()) epgUrls.add(pl.effectiveEpgUrl)
            }

            if (epgUrls.isEmpty()) return@withContext store.loadEpgCache()

            val merged = mutableMapOf<String, MutableList<EpgProgram>>()
            epgUrls.forEach { epgUrl ->
                runCatching {
                    val req = Request.Builder()
                        .url(epgUrl)
                        .header("User-Agent", "IPTV-Player/1.0")
                        .build()
                    http.newCall(req).execute().use { res ->
                        if (res.isSuccessful) {
                            res.body?.byteStream()?.use { stream ->
                                val parsed = XmltvParser.parseFiltered(stream, allowedKeys)
                                parsed.forEach { (k, progs) ->
                                    merged.getOrPut(k) { mutableListOf() }.addAll(progs)
                                }
                            }
                        }
                    }
                }
            }

            val clean = merged.mapValues { (_, list) ->
                list.distinctBy { "${it.startMs}_${it.title}" }.sortedBy { it.startMs }
            }
            if (clean.isNotEmpty()) {
                store.saveEpgCache(clean)
                val updated = store.loadSettings().copy(lastEpgSyncMs = System.currentTimeMillis())
                store.saveSettings(updated)
            }
            clean
        }
}

class EpgSyncWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {
    override suspend fun doWork(): Result = runCatching {
        NetworkClient.syncAllEpg(applicationContext)
        Result.success()
    }.getOrElse { Result.retry() }

    companion object {
        private const val UNIQUE_NAME = "epg_periodic_sync"

        fun schedule(context: Context, intervalMinutes: Int) {
            val wm = WorkManager.getInstance(context)
            if (intervalMinutes <= 0) {
                wm.cancelUniqueWork(UNIQUE_NAME)
                return
            }
            val safeMinutes = intervalMinutes.coerceAtLeast(15).toLong()
            val req = PeriodicWorkRequestBuilder<EpgSyncWorker>(safeMinutes, TimeUnit.MINUTES)
                .setConstraints(
                    Constraints.Builder()
                        .setRequiredNetworkType(NetworkType.CONNECTED)
                        .build()
                )
                .build()
            wm.enqueueUniquePeriodicWork(
                UNIQUE_NAME,
                ExistingPeriodicWorkPolicy.UPDATE,
                req
            )
        }
    }
}

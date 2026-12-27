package de.meinprojekt.iptvplayer

import android.util.Xml
import org.xmlpull.v1.XmlPullParser
import java.io.BufferedInputStream
import java.io.InputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.zip.GZIPInputStream

data class ParsedPlaylist(
    val detectedEpgUrl: String = "",
    val channels: List<Channel>
)

object M3uParser {
    private val groupRegex = Regex("""group-title="([^"]*)"""")
    private val logoRegex = Regex("""tvg-logo="([^"]*)"""")
    private val nameRegex = Regex("""tvg-name="([^"]*)"""")
    private val tvgIdRegex = Regex("""tvg-id="([^"]*)"""")
    private val urlTvgRegex = Regex("""(?:url-tvg|x-tvg-url)="([^"]*)"""")
    private val catchupRegex = Regex("""catchup="([^"]*)"""")
    private val catchupSourceRegex = Regex("""catchup-source="([^"]*)"""")
    private val catchupDaysRegex = Regex("""catchup-days="(\d+)"""")
    private val catchupCorrRegex = Regex("""catchup-correction="(-?\d+)"""")
    private val timeshiftRegex = Regex("""timeshift="(\d+)"""")

    fun parse(playlistId: String, raw: String): ParsedPlaylist {
        val channels = mutableListOf<Channel>()
        val lines = raw.removePrefix("\uFEFF").lineSequence().map { it.trim() }

        var detectedEpgUrl = ""
        var globalCatchupMode = ""
        var globalCatchupSource = ""
        var globalCatchupDays = 7
        var globalCatchupCorr = 0

        var pendingName: String? = null
        var pendingGroup = "Allgemein"
        var pendingLogo: String? = null
        var pendingTvgId = ""
        var pendingCatchupMode = ""
        var pendingCatchupSource = ""
        var pendingCatchupDays = 7
        var pendingCatchupCorr = 0

        for (line in lines) {
            if (line.isEmpty()) continue
            when {
                line.startsWith("#EXTM3U", ignoreCase = true) -> {
                    detectedEpgUrl = urlTvgRegex.find(line)?.groupValues?.get(1)
                        ?.substringBefore(',')?.trim().orEmpty()
                    globalCatchupMode = catchupRegex.find(line)?.groupValues?.get(1)?.trim().orEmpty()
                    if (globalCatchupMode.isBlank() && timeshiftRegex.containsMatchIn(line)) {
                        globalCatchupMode = "shift"
                    }
                    globalCatchupSource = catchupSourceRegex.find(line)?.groupValues?.get(1)?.trim().orEmpty()
                    globalCatchupDays = catchupDaysRegex.find(line)?.groupValues?.get(1)?.toIntOrNull()
                        ?: timeshiftRegex.find(line)?.groupValues?.get(1)?.toIntOrNull()
                        ?: 7
                    globalCatchupCorr = catchupCorrRegex.find(line)?.groupValues?.get(1)?.toIntOrNull() ?: 0
                }
                line.startsWith("#EXTINF", ignoreCase = true) -> {
                    pendingGroup = groupRegex.find(line)?.groupValues?.get(1)
                        ?.takeIf { it.isNotBlank() } ?: "Allgemein"
                    pendingLogo = logoRegex.find(line)?.groupValues?.get(1)
                        ?.takeIf { it.isNotBlank() }
                    pendingTvgId = tvgIdRegex.find(line)?.groupValues?.get(1)?.trim().orEmpty()

                    val chCatchup = catchupRegex.find(line)?.groupValues?.get(1)?.trim().orEmpty()
                    val chTimeshift = timeshiftRegex.find(line)?.groupValues?.get(1)?.toIntOrNull()
                    pendingCatchupMode = when {
                        chCatchup.isNotBlank() -> chCatchup
                        chTimeshift != null -> "shift"
                        else -> globalCatchupMode
                    }
                    pendingCatchupSource = catchupSourceRegex.find(line)?.groupValues?.get(1)?.trim()
                        ?.takeIf { it.isNotBlank() } ?: globalCatchupSource
                    pendingCatchupDays = catchupDaysRegex.find(line)?.groupValues?.get(1)?.toIntOrNull()
                        ?: chTimeshift
                        ?: globalCatchupDays
                    pendingCatchupCorr = catchupCorrRegex.find(line)?.groupValues?.get(1)?.toIntOrNull()
                        ?: globalCatchupCorr

                    val commaIdx = line.lastIndexOf(',')
                    val title = if (commaIdx != -1 && commaIdx < line.length - 1) {
                        line.substring(commaIdx + 1).trim()
                    } else ""
                    pendingName = title.ifBlank {
                        nameRegex.find(line)?.groupValues?.get(1)?.trim() ?: "Unbenannter Sender"
                    }
                }
                line.startsWith("#") -> Unit
                line.startsWith("http://", true) ||
                    line.startsWith("https://", true) ||
                    line.startsWith("rtsp://", true) -> {
                    channels.add(
                        Channel(
                            id = "${playlistId}_${channels.size}_${line.hashCode()}",
                            playlistId = playlistId,
                            name = pendingName ?: line.substringAfterLast('/').ifBlank { "Stream" },
                            url = line,
                            group = pendingGroup,
                            logo = pendingLogo,
                            tvgId = pendingTvgId,
                            catchupMode = pendingCatchupMode,
                            catchupSource = pendingCatchupSource,
                            catchupDays = pendingCatchupDays,
                            catchupCorrectionHours = pendingCatchupCorr
                        )
                    )
                    pendingName = null
                    pendingGroup = "Allgemein"
                    pendingLogo = null
                    pendingTvgId = ""
                    pendingCatchupMode = globalCatchupMode
                    pendingCatchupSource = globalCatchupSource
                    pendingCatchupDays = globalCatchupDays
                    pendingCatchupCorr = globalCatchupCorr
                }
            }
        }
        return ParsedPlaylist(detectedEpgUrl = detectedEpgUrl, channels = channels)
    }
}

object CatchUpUrlBuilder {
    private val xtreamLiveRegex = Regex("""^(https?://[^/]+)/(?:live/)?([^/]+)/([^/]+)/(\d+)(\.[a-zA-Z0-9]+)?$""")

    fun buildUrl(
        channel: Channel,
        program: EpgProgram,
        playlistCorrectionHours: Int
    ): String {
        val totalCorrHours = channel.catchupCorrectionHours + playlistCorrectionHours
        val corrMs = totalCorrHours * 3_600_000L
        val startMs = program.startMs - corrMs
        val endMs = program.endMs - corrMs
        val durationSec = ((endMs - startMs) / 1000L).coerceAtLeast(60L)
        val nowSec = System.currentTimeMillis() / 1000L
        val startSec = startMs / 1000L
        val endSec = endMs / 1000L
        val offsetSec = (nowSec - startSec).coerceAtLeast(0L)

        val mode = channel.catchupMode.lowercase(Locale.ROOT)
        val rawSource = channel.catchupSource

        if (rawSource.isNotBlank()) {
            val expanded = expandPlaceholders(rawSource, startMs, endMs, durationSec, offsetSec)
            return when {
                mode == "append" -> channel.url + expanded
                expanded.startsWith("http://", true) || expanded.startsWith("https://", true) -> expanded
                else -> channel.url + expanded
            }
        }

        return when (mode) {
            "xc" -> {
                val m = xtreamLiveRegex.find(channel.url)
                if (m != null) {
                    val (host, user, pass, streamId, ext) = m.destructured
                    val durMin = (durationSec / 60L).coerceAtLeast(1L)
                    val stamp = formatUtc(startMs, "yyyy-MM-dd:HH-mm")
                    val extension = ext.ifBlank { ".ts" }
                    "$host/timeshift/$user/$pass/$durMin/$stamp/$streamId$extension"
                } else {
                    val sep = if (channel.url.contains('?')) "&" else "?"
                    "${channel.url}${sep}utc=$startSec&lutc=$endSec"
                }
            }
            "flussonic" -> {
                val base = channel.url
                when {
                    base.contains("index.m3u8") -> base.replace("index.m3u8", "index-$startSec-$durationSec.m3u8")
                    base.contains("video.m3u8") -> base.replace("video.m3u8", "video-$startSec-$durationSec.m3u8")
                    base.contains("mpegts") -> base.replace("mpegts", "timeshift_abs-$startSec.ts")
                    else -> {
                        val sep = if (base.contains('?')) "&" else "?"
                        "$base${sep}utc=$startSec&lutc=$nowSec"
                    }
                }
            }
            else -> {
                val sep = if (channel.url.contains('?')) "&" else "?"
                "${channel.url}${sep}utc=$startSec&lutc=$nowSec"
            }
        }
    }

    private fun expandPlaceholders(
        template: String,
        startMs: Long,
        endMs: Long,
        durationSec: Long,
        offsetSec: Long
    ): String {
        val startSec = startMs / 1000L
        val endSec = endMs / 1000L
        var result = template
            .replace("{utc}", startSec.toString())
            .replace("\${start}", startSec.toString())
            .replace("{utcend}", endSec.toString())
            .replace("\${end}", endSec.toString())
            .replace("\${(b)10}", startSec.toString())
            .replace("\${(e)10}", endSec.toString())
            .replace("\${(b)13}", startMs.toString())
            .replace("\${(e)13}", endMs.toString())
            .replace("{duration}", durationSec.toString())
            .replace("{offset}", offsetSec.toString())
            .replace("{start_iso}", formatUtc(startMs, "yyyy-MM-dd'T'HH:mm:ss'Z'"))
            .replace("{end_iso}", formatUtc(endMs, "yyyy-MM-dd'T'HH:mm:ss'Z'"))
            .replace("{Y}", formatUtc(startMs, "yyyy"))
            .replace("{m}", formatUtc(startMs, "MM"))
            .replace("{d}", formatUtc(startMs, "dd"))
            .replace("{H}", formatUtc(startMs, "HH"))
            .replace("{M}", formatUtc(startMs, "mm"))
            .replace("{S}", formatUtc(startMs, "ss"))

        val dynamicRegex = Regex("""\$?\{(utc|utcend|start|end|\(b\)|\(e\)):?([^}]+)\}""")
        result = dynamicRegex.replace(result) { match ->
            val kind = match.groupValues[1]
            val rawPattern = match.groupValues[2]
            val ts = if (kind == "utcend" || kind == "end" || kind == "(e)") endMs else startMs
            val javaPattern = rawPattern
                .replace("Y", "yyyy")
                .replace("m", "MM")
                .replace("d", "dd")
                .replace("H", "HH")
                .replace("M", "mm")
                .replace("S", "ss")
            val useLocal = kind == "start" || kind == "end"
            runCatching {
                if (useLocal) formatLocal(ts, javaPattern) else formatUtc(ts, javaPattern)
            }.getOrDefault(match.value)
        }
        return result
    }

    private fun formatUtc(ms: Long, pattern: String): String =
        SimpleDateFormat(pattern, Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }.format(Date(ms))

    private fun formatLocal(ms: Long, pattern: String): String =
        SimpleDateFormat(pattern, Locale.US).format(Date(ms))
}

object XmltvParser {
    private val xmltvTimeRegex = Regex("""^(\d{14})(?:\s*([+-]\d{4}|Z))?""")

    fun parseFiltered(
        rawStream: InputStream,
        allowedChannelKeys: Set<String>
    ): Map<String, List<EpgProgram>> {
        val buffered = BufferedInputStream(rawStream)
        buffered.mark(2)
        val b1 = buffered.read()
        val b2 = buffered.read()
        buffered.reset()
        val inputStream = if (b1 == 0x1f && b2 == 0x8b) GZIPInputStream(buffered) else buffered

        val parser = Xml.newPullParser().apply {
            setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
            setInput(inputStream, null)
        }

        val result = mutableMapOf<String, MutableList<EpgProgram>>()
        var eventType = parser.eventType

        val now = System.currentTimeMillis()
        val minAllowedStart = now - 8L * 86_400_000L
        val maxAllowedStart = now + 3L * 86_400_000L

        var curChannel = ""
        var curStart = 0L
        var curEnd = 0L
        var curTitle = ""
        var curDesc = ""
        var keepProgram = false
        var insideTag = ""

        while (eventType != XmlPullParser.END_DOCUMENT) {
            when (eventType) {
                XmlPullParser.START_TAG -> when (parser.name) {
                    "programme" -> {
                        curChannel = parser.getAttributeValue(null, "channel")?.trim().orEmpty()
                        val key = curChannel.lowercase(Locale.ROOT)
                        curStart = parseXmltvTime(parser.getAttributeValue(null, "start"))
                        curEnd = parseXmltvTime(parser.getAttributeValue(null, "stop"))
                        curTitle = ""
                        curDesc = ""
                        keepProgram = key.isNotEmpty() &&
                            (allowedChannelKeys.isEmpty() || key in allowedChannelKeys) &&
                            curStart in minAllowedStart..maxAllowedStart &&
                            curEnd > curStart
                    }
                    "title", "desc" -> if (keepProgram) insideTag = parser.name
                }
                XmlPullParser.TEXT -> if (keepProgram) {
                    when (insideTag) {
                        "title" -> curTitle += parser.text
                        "desc" -> curDesc += parser.text
                    }
                }
                XmlPullParser.END_TAG -> when (parser.name) {
                    "title", "desc" -> insideTag = ""
                    "programme" -> {
                        if (keepProgram && curTitle.isNotBlank()) {
                            val key = curChannel.lowercase(Locale.ROOT)
                            result.getOrPut(key) { mutableListOf() }.add(
                                EpgProgram(
                                    channelId = curChannel,
                                    title = curTitle.trim(),
                                    description = curDesc.trim(),
                                    startMs = curStart,
                                    endMs = curEnd
                                )
                            )
                        }
                        keepProgram = false
                        insideTag = ""
                    }
                }
            }
            eventType = parser.next()
        }

        result.values.forEach { list -> list.sortBy { it.startMs } }
        return result
    }

    private fun parseXmltvTime(raw: String?): Long {
        if (raw.isNullOrBlank()) return 0L
        val m = xmltvTimeRegex.find(raw.trim()) ?: return 0L
        val base = m.groupValues[1]
        val tzPart = m.groupValues[2]
        val fmt = SimpleDateFormat("yyyyMMddHHmmss", Locale.US)
        fmt.timeZone = when {
            tzPart == "Z" || tzPart.isBlank() -> TimeZone.getTimeZone("UTC")
            else -> TimeZone.getTimeZone("GMT$tzPart")
        }
        return runCatching { fmt.parse(base)?.time ?: 0L }.getOrDefault(0L)
    }
}

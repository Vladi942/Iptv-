package de.meinprojekt.iptvplayer

import android.hardware.display.DisplayManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.compose.AsyncImage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                IptvApp()
            }
        }
    }
}

private fun formatClock(ms: Long): String =
    SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(ms))

private fun formatDateTime(ms: Long): String =
    if (ms <= 0L) "noch nie"
    else SimpleDateFormat("dd.MM. HH:mm", Locale.getDefault()).format(Date(ms))

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun IptvApp() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val store = remember { IptvStore(context) }

    var playlists by remember { mutableStateOf(store.loadPlaylists()) }
    var settings by remember { mutableStateOf(store.loadSettings()) }
    var favoritesOrder by remember { mutableStateOf(store.loadFavoritesOrder()) }
    var channelsByPlaylist by remember { mutableStateOf>>(emptyMap()) }
    var epgMap by remember { mutableStateOf>>(emptyMap()) }

    var selectedGroup by remember { mutableStateOf("Alle") }
    var searchQuery by remember { mutableStateOf("") }
    var sortMode by remember { mutableStateOf(false) }

    var activeChannel by remember { mutableStateOf<Channel?>(null) }
    var activeCatchUpProgram by remember { mutableStateOf<EpgProgram?>(null) }
    var epgDialogChannel by remember { mutableStateOf<Channel?>(null) }

    var isInitialLoaded by remember { mutableStateOf(false) }
    var hasAutoStarted by rememberSaveable { mutableStateOf(false) }
    var isLoading by remember { mutableStateOf(false) }
    var statusMessage by remember { mutableStateOf<String?>(null) }

    var showPlaylistsDialog by remember { mutableStateOf(false) }
    var showSettingsDialog by remember { mutableStateOf(false) }

    fun updateSettings(newSettings: AppSettings) {
        val oldInterval = settings.epgRefreshIntervalMinutes
        settings = newSettings
        store.saveSettings(newSettings)
        if (oldInterval != newSettings.epgRefreshIntervalMinutes) {
            EpgSyncWorker.schedule(context, newSettings.epgRefreshIntervalMinutes)
        }
    }

    fun applyOrder(list: List<Channel>, orderKeys: List<String>, keySelector: (Channel) -> String): List<Channel> {
        if (orderKeys.isEmpty()) return list
        val pos = orderKeys.withIndex().associate { it.value to it.index }
        return list.sortedWith(compareBy({ pos[keySelector(it)] ?: Int.MAX_VALUE }))
    }

    fun toggleFavorite(channel: Channel) {
        val key = channel.favoriteKey
        val next = if (key in favoritesOrder) {
            favoritesOrder - key
        } else {
            favoritesOrder + key
        }
        favoritesOrder = next
        store.saveFavoritesOrder(next)
    }

    fun moveFavorite(key: String, delta: Int) {
        val idx = favoritesOrder.indexOf(key)
        val target = idx + delta
        if (idx == -1 || target !in favoritesOrder.indices) return
        val mutable = favoritesOrder.toMutableList()
        val item = mutable.removeAt(idx)
        mutable.add(target, item)
        favoritesOrder = mutable
        store.saveFavoritesOrder(mutable)
    }

    fun moveChannelInPlaylist(playlistId: String, currentList: List<Channel>, url: String, delta: Int) {
        val playlistUrls = currentList.filter { it.playlistId == playlistId }.map { it.url }.toMutableList()
        val idx = playlistUrls.indexOf(url)
        val target = idx + delta
        if (idx == -1 || target !in playlistUrls.indices) return
        val item = playlistUrls.removeAt(idx)
        playlistUrls.add(target, item)
        store.saveChannelOrder(playlistId, playlistUrls)
        val reordered = applyOrder(channelsByPlaylist[playlistId].orEmpty(), playlistUrls) { it.url }
        channelsByPlaylist = channelsByPlaylist + (playlistId to reordered)
    }

    fun openLiveChannel(channel: Channel) {
        activeCatchUpProgram = null
        activeChannel = channel
        updateSettings(
            settings.copy(
                lastChannelPlaylistId = channel.playlistId,
                lastChannelUrl = channel.url
            )
        )
    }

    fun saveAndParsePlaylist(config: PlaylistConfig, raw: String) {
        scope.launch {
            isLoading = true
            try {
                val parsed = withContext(Dispatchers.Default) { M3uParser.parse(config.id, raw) }
                if (parsed.channels.isEmpty()) {
                    statusMessage = "Keine abspielbaren Sender in '${config.name}' gefunden."
                    return@launch
                }
                withContext(Dispatchers.IO) { store.playlistFile(config.id).writeText(raw) }
                val updatedConfig = config.copy(
                    autoEpgUrl = parsed.detectedEpgUrl,
                    lastUpdatedMs = System.currentTimeMillis()
                )
                val updatedPlaylists = playlists.filterNot { it.id == config.id } + updatedConfig
                playlists = updatedPlaylists
                store.savePlaylists(updatedPlaylists)

                val savedOrder = store.loadChannelOrder(config.id)
                channelsByPlaylist = channelsByPlaylist + (
                    config.id to applyOrder(parsed.channels, savedOrder) { it.url }
                )
                if (settings.activePlaylistId != AppSettings.ALL_PLAYLISTS_ID &&
                    playlists.none { it.id == settings.activePlaylistId }
                ) {
                    updateSettings(settings.copy(activePlaylistId = config.id))
                }
                statusMessage = "${parsed.channels.size} Sender aus '${config.name}' geladen."
            } catch (e: Exception) {
                statusMessage = e.localizedMessage ?: "Fehler beim Verarbeiten der Playlist."
            } finally {
                isLoading = false
            }
        }
    }

    fun refreshPlaylistUrl(config: PlaylistConfig) {
        if (config.sourceType != "url" || config.url.isBlank()) return
        scope.launch {
            isLoading = true
            try {
                val raw = NetworkClient.downloadText(config.url)
                saveAndParsePlaylist(config, raw)
            } catch (e: Exception) {
                statusMessage = e.localizedMessage ?: "Playlist-Aktualisierung fehlgeschlagen."
                isLoading = false
            }
        }
    }

    fun refreshAllEpg() {
        scope.launch {
            isLoading = true
            try {
                val synced = NetworkClient.syncAllEpg(context)
                epgMap = synced
                settings = store.loadSettings()
                statusMessage = "EPG aktualisiert (${synced.size} Sender mit Guide-Daten)."
            } catch (e: Exception) {
                statusMessage = e.localizedMessage ?: "EPG-Aktualisierung fehlgeschlagen."
            } finally {
                isLoading = false
            }
        }
    }

    fun deletePlaylist(config: PlaylistConfig) {
        val next = playlists.filterNot { it.id == config.id }
        playlists = next
        store.savePlaylists(next)
        store.playlistFile(config.id).delete()
        store.removeChannelOrder(config.id)
        channelsByPlaylist = channelsByPlaylist - config.id
        if (settings.activePlaylistId == config.id) {
            updateSettings(settings.copy(activePlaylistId = AppSettings.ALL_PLAYLISTS_ID))
        }
    }

    fun findEpgForChannel(ch: Channel): List<EpgProgram> {
        val byId = if (ch.tvgId.isNotBlank()) epgMap[ch.tvgId.lowercase(Locale.ROOT)] else null
        return byId ?: epgMap[ch.name.lowercase(Locale.ROOT)].orEmpty()
    }

    // Initiales Laden aller gespeicherten Playlists + EPG-Cache + WorkManager
    LaunchedEffect(Unit) {
        val loadedMap = withContext(Dispatchers.IO) {
            val map = mutableMapOf<String, List<Channel>>()
            store.loadPlaylists().forEach { pl ->
                val f = store.playlistFile(pl.id)
                if (f.exists()) {
                    val parsed = M3uParser.parse(pl.id, f.readText())
                    val order = store.loadChannelOrder(pl.id)
                    map[pl.id] = applyOrder(parsed.channels, order) { it.url }
                }
            }
            map
        }
        val cachedEpg = withContext(Dispatchers.IO) { store.loadEpgCache() }
        channelsByPlaylist = loadedMap
        epgMap = cachedEpg
        EpgSyncWorker.schedule(context, settings.epgRefreshIntervalMinutes)
        isInitialLoaded = true
    }

    // Sichtbare Senderliste je nach aktiver Playlist
    val baseChannels = remember(channelsByPlaylist, settings.activePlaylistId) {
        if (settings.activePlaylistId == AppSettings.ALL_PLAYLISTS_ID) {
            channelsByPlaylist.values.flatten()
        } else {
            channelsByPlaylist[settings.activePlaylistId].orEmpty()
        }
    }

    // Letztgesehenen Kanal beim App-Start automatisch aktivieren
    LaunchedEffect(isInitialLoaded) {
        if (isInitialLoaded && !hasAutoStarted && settings.autoPlayLastChannel && settings.lastChannelUrl.isNotBlank()) {
            hasAutoStarted = true
            val found = channelsByPlaylist[settings.lastChannelPlaylistId]
                ?.firstOrNull { it.url == settings.lastChannelUrl }
                ?: channelsByPlaylist.values.flatten().firstOrNull { it.url == settings.lastChannelUrl }
            if (found != null) {
                activeCatchUpProgram = null
                activeChannel = found
            }
        }
    }

    val favoriteSet = remember(favoritesOrder) { favoritesOrder.toSet() }
    val groups = remember(baseChannels) {
        listOf("Alle", "Favoriten") + baseChannels.map { it.group }.distinct().sorted()
    }

    val visibleChannels = remember(baseChannels, selectedGroup, searchQuery, favoritesOrder) {
        val filtered = baseChannels.filter { ch ->
            val groupMatch = when (selectedGroup) {
                "Alle" -> true
                "Favoriten" -> ch.favoriteKey in favoriteSet
                else -> ch.group == selectedGroup
            }
            val searchMatch = searchQuery.isBlank() ||
                ch.name.contains(searchQuery, ignoreCase = true) ||
                ch.group.contains(searchQuery, ignoreCase = true)
            groupMatch && searchMatch
        }
        if (selectedGroup == "Favoriten") {
            applyOrder(filtered, favoritesOrder) { it.favoriteKey }
        } else {
            filtered
        }
    }

    // Vollbild-Player wenn Kanal aktiv
    val playingChannel = activeChannel
    if (playingChannel != null) {
        val playlistCorr = playlists.firstOrNull { it.id == playingChannel.playlistId }
            ?.catchupCorrectionHours ?: 0
        val streamUrl = activeCatchUpProgram?.let { prog ->
            CatchUpUrlBuilder.buildUrl(playingChannel, prog, playlistCorr)
        } ?: playingChannel.url
        val nowMs = System.currentTimeMillis()
        val liveEpg = findEpgForChannel(playingChannel).firstOrNull { it.isLive(nowMs) }

        fun zap(delta: Int) {
            if (visibleChannels.isEmpty()) return
            val idx = visibleChannels.indexOfFirst { it.favoriteKey == playingChannel.favoriteKey }
            val nextIdx = if (idx == -1) 0 else (idx + delta + visibleChannels.size) % visibleChannels.size
            openLiveChannel(visibleChannels[nextIdx])
        }

        PlayerScreen(
            channel = playingChannel,
            streamUrl = streamUrl,
            catchUpProgram = activeCatchUpProgram,
            currentEpg = liveEpg,
            settings = settings,
            isFavorite = playingChannel.favoriteKey in favoriteSet,
            onToggleFavorite = { toggleFavorite(playingChannel) },
            onPrevChannel = { zap(-1) },
            onNextChannel = { zap(1) },
            onBackToLive = { activeCatchUpProgram = null },
            onBack = {
                activeCatchUpProgram = null
                activeChannel = null
            }
        )
        return
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text("IPTV Player", fontWeight = FontWeight.SemiBold)
                        val activeName = if (settings.activePlaylistId == AppSettings.ALL_PLAYLISTS_ID) {
                            "Alle Playlists (${playlists.size})"
                        } else {
                            playlists.firstOrNull { it.id == settings.activePlaylistId }?.name ?: "Playlist"
                        }
                        Text(
                            "$activeName • ${visibleChannels.size} Sender",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                },
                actions = {
                    TextButton(onClick = { showPlaylistsDialog = true }) { Text("Listen") }
                    TextButton(onClick = { sortMode = !sortMode }) {
                        Text(if (sortMode) "Fertig" else "Sortieren")
                    }
                    TextButton(onClick = { showSettingsDialog = true }) { Text("⚙") }
                }
            )
        }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
        ) {
            statusMessage?.let { msg ->
                Surface(
                    color = MaterialTheme.colorScheme.secondaryContainer,
                    shape = RoundedCornerShape(8.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 4.dp)
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(msg, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                        TextButton(onClick = { statusMessage = null }) { Text("OK") }
                    }
                }
            }

            if (isLoading) {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator()
                }
            } else if (playlists.isEmpty()) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(24.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Text("Noch keine Wiedergabelisten vorhanden", style = MaterialTheme.typography.titleMedium)
                        Button(onClick = { showPlaylistsDialog = true }) {
                            Text("Wiedergabeliste hinzufügen")
                        }
                    }
                }
            } else {
                OutlinedTextField(
                    value = searchQuery,
                    onValueChange = { searchQuery = it },
                    placeholder = { Text("Sender oder Gruppe suchen …") },
                    singleLine = true,
                    trailingIcon = {
                        if (searchQuery.isNotEmpty()) {
                            TextButton(onClick = { searchQuery = "" }) { Text("✕") }
                        }
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 4.dp)
                )

                LazyRow(
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    items(groups) { g ->
                        FilterChip(
                            selected = selectedGroup == g,
                            onClick = { selectedGroup = g },
                            label = { Text(g) }
                        )
                    }
                }

                val nowMs = System.currentTimeMillis()
                LazyColumn(modifier = Modifier.fillMaxSize()) {
                    itemsIndexed(visibleChannels, key = { _, ch -> ch.id }) { index, ch ->
                        val programs = findEpgForChannel(ch)
                        val liveProg = programs.firstOrNull { it.isLive(nowMs) }
                        val canReorder = sortMode && (
                            selectedGroup == "Favoriten" ||
                                settings.activePlaylistId != AppSettings.ALL_PLAYLISTS_ID
                            )

                        ChannelItemRow(
                            channel = ch,
                            liveProgram = liveProg,
                            isFavorite = ch.favoriteKey in favoriteSet,
                            sortMode = canReorder,
                            canMoveUp = index > 0,
                            canMoveDown = index < visibleChannels.lastIndex,
                            onClick = { openLiveChannel(ch) },
                            onToggleFavorite = { toggleFavorite(ch) },
                            onOpenEpg = { epgDialogChannel = ch },
                            onMoveUp = {
                                if (selectedGroup == "Favoriten") {
                                    moveFavorite(ch.favoriteKey, -1)
                                } else {
                                    moveChannelInPlaylist(ch.playlistId, visibleChannels, ch.url, -1)
                                }
                            },
                            onMoveDown = {
                                if (selectedGroup == "Favoriten") {
                                    moveFavorite(ch.favoriteKey, +1)
                                } else {
                                    moveChannelInPlaylist(ch.playlistId, visibleChannels, ch.url, +1)
                                }
                            }
                        )
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f))
                    }
                }

                if (sortMode && selectedGroup != "Favoriten" && settings.activePlaylistId == AppSettings.ALL_PLAYLISTS_ID) {
                    Text(
                        "Tipp: Wähle oben unter 'Listen' eine einzelne Playlist oder den Filter 'Favoriten', um Sender per ↑ / ↓ zu sortieren.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(12.dp)
                    )
                }
            }
        }
    }

    // Dialog: Mehrere Wiedergabelisten verwalten
    if (showPlaylistsDialog) {
        PlaylistsDialog(
            playlists = playlists,
            activePlaylistId = settings.activePlaylistId,
            onSelectActive = { id ->
                updateSettings(settings.copy(activePlaylistId = id))
                selectedGroup = "Alle"
                showPlaylistsDialog = false
            },
            onAddUrl = { name, url, epgUrl, corr ->
                val cfg = PlaylistConfig(
                    name = name.ifBlank { "Playlist ${playlists.size + 1}" },
                    sourceType = "url",
                    url = url.trim(),
                    epgUrl = epgUrl.trim(),
                    catchupCorrectionHours = corr
                )
                scope.launch {
                    isLoading = true
                    try {
                        val raw = NetworkClient.downloadText(url)
                        saveAndParsePlaylist(cfg, raw)
                    } catch (e: Exception) {
                        statusMessage = e.localizedMessage ?: "Download fehlgeschlagen."
                        isLoading = false
                    }
                }
            },
            onAddFile = { name, epgUrl, corr, uri ->
                scope.launch {
                    isLoading = true
                    try {
                        val raw = withContext(Dispatchers.IO) {
                            context.contentResolver.openInputStream(uri)?.bufferedReader()?.use {
                                it.readText()
                            } ?: throw IOException("Datei nicht lesbar.")
                        }
                        val cfg = PlaylistConfig(
                            name = name.ifBlank { "Lokale Liste ${playlists.size + 1}" },
                            sourceType = "file",
                            epgUrl = epgUrl.trim(),
                            catchupCorrectionHours = corr
                        )
                        saveAndParsePlaylist(cfg, raw)
                    } catch (e: Exception) {
                        statusMessage = e.localizedMessage ?: "Fehler beim Öffnen der Datei."
                        isLoading = false
                    }
                }
            },
            onRefresh = { refreshPlaylistUrl(it) },
            onDelete = { deletePlaylist(it) },
            onDismiss = { showPlaylistsDialog = false }
        )
    }

    // Dialog: EPG & Catch-Up pro Sender
    epgDialogChannel?.let { ch ->
        val programs = findEpgForChannel(ch)
        val nowMs = System.currentTimeMillis()
        val earliestCatchUpMs = nowMs - ch.catchupDays * 86_400_000L

        AlertDialog(
            onDismissRequest = { epgDialogChannel = null },
            title = { Text("${ch.name} – Programm & Catch-Up") },
            text = {
                if (programs.isEmpty()) {
                    Text("Keine EPG-Daten für diesen Sender gefunden. Hinterlege eine XMLTV-URL in den Listen und aktualisiere das EPG.")
                } else {
                    LazyColumn(modifier = Modifier.heightIn(max = 380.dp)) {
                        items(programs) { prog ->
                            val isPastCatchUp = ch.hasCatchUp &&
                                prog.isPast(nowMs) &&
                                prog.startMs >= earliestCatchUpMs
                            val isLive = prog.isLive(nowMs)
                            Column(modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text(
                                        "${formatClock(prog.startMs)}–${formatClock(prog.endMs)}",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = if (isLive) Color(0xFF4CAF50) else MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                    Spacer(Modifier.width(8.dp))
                                    Text(
                                        prog.title,
                                        fontWeight = if (isLive) FontWeight.Bold else FontWeight.Normal,
                                        modifier = Modifier.weight(1f),
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    if (isPastCatchUp) {
                                        TextButton(onClick = {
                                            epgDialogChannel = null
                                            activeCatchUpProgram = prog
                                            activeChannel = ch
                                        }) { Text("▶ Archiv") }
                                    }
                                }
                                if (prog.description.isNotBlank()) {
                                    Text(
                                        prog.description,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }
                            HorizontalDivider()
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { epgDialogChannel = null }) { Text("Schließen") }
            }
        )
    }

    // Dialog: Einstellungen
    if (showSettingsDialog) {
        SettingsDialog(
            settings = settings,
            onUpdate = { updateSettings(it) },
            onSyncEpgNow = { refreshAllEpg() },
            onDismiss = { showSettingsDialog = false }
        )
    }
}

@Composable
private fun ChannelItemRow(
    channel: Channel,
    liveProgram: EpgProgram?,
    isFavorite: Boolean,
    sortMode: Boolean,
    canMoveUp: Boolean,
    canMoveDown: Boolean,
    onClick: () -> Unit,
    onToggleFavorite: () -> Unit,
    onOpenEpg: () -> Unit,
    onMoveUp: () -> Unit,
    onMoveDown: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier
                .size(46.dp)
                .clip(RoundedCornerShape(8.dp))
                .background(MaterialTheme.colorScheme.surfaceVariant),
            contentAlignment = Alignment.Center
        ) {
            if (!channel.logo.isNullOrBlank()) {
                AsyncImage(
                    model = channel.logo,
                    contentDescription = channel.name,
                    contentScale = ContentScale.Fit,
                    modifier = Modifier.fillMaxSize().padding(4.dp)
                )
            } else {
                Text(channel.name.take(2).uppercase(), fontWeight = FontWeight.Bold)
            }
        }

        Spacer(Modifier.width(12.dp))

        Column(modifier = Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    channel.name,
                    style = MaterialTheme.typography.bodyLarge,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false)
                )
                if (channel.hasCatchUp) {
                    Spacer(Modifier.width(6.dp))
                    Text("↻", color = Color(0xFFFFC107), fontSize = 13.sp)
                }
            }
            if (liveProgram != null) {
                Text(
                    "${formatClock(liveProgram.startMs)} ${liveProgram.title}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            } else {
                Text(
                    channel.group,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1
                )
            }
        }

        if (sortMode) {
            TextButton(onClick = onMoveUp, enabled = canMoveUp) { Text("↑") }
            TextButton(onClick = onMoveDown, enabled = canMoveDown) { Text("↓") }
        } else {
            TextButton(onClick = onOpenEpg) { Text("EPG") }
            TextButton(onClick = onToggleFavorite) {
                Text(
                    if (isFavorite) "★" else "☆",
                    fontSize = 20.sp,
                    color = if (isFavorite) Color(0xFFFFC107) else MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

@Composable
private fun PlaylistsDialog(
    playlists: List<PlaylistConfig>,
    activePlaylistId: String,
    onSelectActive: (String) -> Unit,
    onAddUrl: (name: String, url: String, epgUrl: String, corrHours: Int) -> Unit,
    onAddFile: (name: String, epgUrl: String, corrHours: Int, uri: Uri) -> Unit,
    onRefresh: (PlaylistConfig) -> Unit,
    onDelete: (PlaylistConfig) -> Unit,
    onDismiss: () -> Unit
) {
    var name by remember { mutableStateOf("") }
    var url by remember { mutableStateOf("") }
    var epgUrl by remember { mutableStateOf("") }
    var corrText by remember { mutableStateOf("0") }

    val filePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            onAddFile(name, epgUrl, corrText.toIntOrNull() ?: 0, uri)
            name = ""
            epgUrl = ""
            corrText = "0"
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Wiedergabelisten verwalten") },
        text = {
            Column(
                modifier = Modifier
                    .heightIn(max = 460.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                FilterChip(
                    selected = activePlaylistId == AppSettings.ALL_PLAYLISTS_ID,
                    onClick = { onSelectActive(AppSettings.ALL_PLAYLISTS_ID) },
                    label = { Text("Alle Playlists anzeigen") }
                )

                playlists.forEach { pl ->
                    Surface(
                        tonalElevation = if (activePlaylistId == pl.id) 4.dp else 1.dp,
                        shape = RoundedCornerShape(8.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(modifier = Modifier.padding(10.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Column(
                                    modifier = Modifier
                                        .weight(1f)
                                        .clickable { onSelectActive(pl.id) }
                                ) {
                                    Text(pl.name, fontWeight = FontWeight.SemiBold)
                                    Text(
                                        "EPG: ${pl.effectiveEpgUrl.ifBlank { "keins" }}",
                                        style = MaterialTheme.typography.labelSmall,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                                if (pl.sourceType == "url") {
                                    TextButton(onClick = { onRefresh(pl) }) { Text("↻") }
                                }
                                TextButton(onClick = { onDelete(pl) }) {
                                    Text("✕", color = MaterialTheme.colorScheme.error)
                                }
                            }
                        }
                    }
                }

                HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))
                Text("Neue Playlist hinzufügen", fontWeight = FontWeight.SemiBold)
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("Name (z. B. Zuhause)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = url,
                    onValueChange = { url = it },
                    label = { Text("M3U-URL (für Datei leer lassen)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = epgUrl,
                    onValueChange = { epgUrl = it },
                    label = { Text("XMLTV-EPG-URL (optional)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = corrText,
                    onValueChange = { corrText = it },
                    label = { Text("Catch-Up-Zeitkorrektur (Stunden)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        onClick = {
                            if (url.startsWith("http://", true) || url.startsWith("https://", true)) {
                                onAddUrl(name, url, epgUrl, corrText.toIntOrNull() ?: 0)
                                name = ""
                                url = ""
                                epgUrl = ""
                                corrText = "0"
                            }
                        },
                        enabled = url.isNotBlank()
                    ) { Text("URL laden") }
                    OutlinedButton(onClick = { filePicker.launch(arrayOf("*/*")) }) {
                        Text("Datei wählen")
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Fertig") } }
    )
}

@Composable
private fun SettingsDialog(
    settings: AppSettings,
    onUpdate: (AppSettings) -> Unit,
    onSyncEpgNow: () -> Unit,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val intervals = listOf(
        0 to "Aus",
        15 to "15 Min",
        60 to "1 Std",
        360 to "6 Std",
        720 to "12 Std",
        1440 to "24 Std"
    )
    val sysAfrHint = remember {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val dm = context.getSystemService(DisplayManager::class.java)
            dm?.matchContentFrameRateUserPreference == DisplayManager.MATCH_CONTENT_FRAMERATE_ALWAYS
        } else null
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Einstellungen") },
        text = {
            Column(
                modifier = Modifier
                    .heightIn(max = 480.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("Letztgesehenen Kanal beim Start öffnen", modifier = Modifier.weight(1f))
                    Switch(
                        checked = settings.autoPlayLastChannel,
                        onCheckedChange = { onUpdate(settings.copy(autoPlayLastChannel = it)) }
                    )
                }

                HorizontalDivider()

                Text("EPG-Aktualisierungsintervall", fontWeight = FontWeight.SemiBold)
                Text(
                    "Zuletzt aktualisiert: ${formatDateTime(settings.lastEpgSyncMs)}",
                    style = MaterialTheme.typography.labelSmall
                )
                LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    items(intervals) { (mins, label) ->
                        FilterChip(
                            selected = settings.epgRefreshIntervalMinutes == mins,
                            onClick = { onUpdate(settings.copy(epgRefreshIntervalMinutes = mins)) },
                            label = { Text(label) }
                        )
                    }
                }
                OutlinedButton(onClick = onSyncEpgNow) { Text("EPG jetzt aktualisieren") }

                HorizontalDivider()

                Text(
                    "Transparenz der Bedienfelder: ${(settings.controlsOpacity * 100).roundToInt()}%",
                    fontWeight = FontWeight.SemiBold
                )
                Slider(
                    value = settings.controlsOpacity,
                    onValueChange = { onUpdate(settings.copy(controlsOpacity = it)) },
                    valueRange = 0.2f..1.0f
                )

                val timeoutLabel = if (settings.controlsTimeoutSeconds == 0) "Nie ausblenden"
                else "${settings.controlsTimeoutSeconds} Sekunden"
                Text("Ausblendzeit der Bedienfelder: $timeoutLabel", fontWeight = FontWeight.SemiBold)
                Slider(
                    value = settings.controlsTimeoutSeconds.toFloat(),
                    onValueChange = { onUpdate(settings.copy(controlsTimeoutSeconds = it.roundToInt())) },
                    valueRange = 0f..15f,
                    steps = 14
                )

                HorizontalDivider()

                Text("Automatische Bildrate (AFR)", fontWeight = FontWeight.SemiBold)
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    AfrMode.entries.forEach { mode ->
                        FilterChip(
                            selected = settings.afrMode == mode,
                            onClick = { onUpdate(settings.copy(afrMode = mode)) },
                            label = { Text(mode.label) }
                        )
                    }
                }
                if (sysAfrHint == false && settings.afrMode == AfrMode.ALWAYS) {
                    Text(
                        "Hinweis: Auf diesem Gerät steht die Systemoption 'Framerate an Inhalte anpassen' nicht auf 'Immer'. Für nahtlose Umschaltungen auf Android TV ggf. in den Geräteeinstellungen aktivieren.",
                        style = MaterialTheme.typography.labelSmall,
                        color = Color(0xFFFFC107)
                    )
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Schließen") } }
    )
}

package de.meinprojekt.iptvplayer

import android.content.Context
import android.content.ContextWrapper
import android.net.Uri
import android.os.Build
import android.view.Surface
import android.view.SurfaceView
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.annotation.OptIn
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.PlayerView
import kotlinx.coroutines.delay
import kotlin.math.abs

private tailrec fun Context.findActivity(): ComponentActivity? = when (this) {
    is ComponentActivity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}

private fun formatDurationMs(ms: Long): String {
    val totalSec = (ms / 1000L).coerceAtLeast(0L)
    val h = totalSec / 3600
    val m = (totalSec % 3600) / 60
    val s = totalSec % 60
    return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%02d:%02d".format(m, s)
}

@OptIn(UnstableApi::class)
@Composable
fun PlayerScreen(
    channel: Channel,
    streamUrl: String,
    catchUpProgram: EpgProgram?,
    currentEpg: EpgProgram?,
    settings: AppSettings,
    isFavorite: Boolean,
    onToggleFavorite: () -> Unit,
    onPrevChannel: () -> Unit,
    onNextChannel: () -> Unit,
    onBackToLive: () -> Unit,
    onBack: () -> Unit
) {
    val context = LocalContext.current
    val activity = remember(context) { context.findActivity() }
    val lifecycleOwner = LocalLifecycleOwner.current

    var isBuffering by remember(streamUrl) { mutableStateOf(true) }
    var isPlaying by remember(streamUrl) { mutableStateOf(true) }
    var errorText by remember(streamUrl) { mutableStateOf<String?>(null) }
    var controlsVisible by remember { mutableStateOf(true) }
    var interactionTick by remember { mutableIntStateOf(0) }
    var detectedFps by remember(streamUrl) { mutableFloatStateOf(0f) }

    var positionMs by remember(streamUrl) { mutableLongStateOf(0L) }
    var durationMs by remember(streamUrl) { mutableLongStateOf(0L) }
    var playerViewRef by remember { mutableStateOf<PlayerView?>(null) }

    BackHandler(onBack = onBack)

    // Systemleisten ausblenden & Display-Modus beim Verlassen zurücksetzen
    DisposableEffect(Unit) {
        val window = activity?.window
        val controller = window?.let { WindowCompat.getInsetsController(it, it.decorView) }
        controller?.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        controller?.hide(WindowInsetsCompat.Type.systemBars())

        onDispose {
            controller?.show(WindowInsetsCompat.Type.systemBars())
            window?.let { w ->
                val lp = w.attributes
                lp.preferredDisplayModeId = 0
                w.attributes = lp
            }
        }
    }

    // Automatische Zeitüberschreitung der Bedienfelder
    LaunchedEffect(controlsVisible, interactionTick, settings.controlsTimeoutSeconds) {
        if (controlsVisible && settings.controlsTimeoutSeconds > 0) {
            delay(settings.controlsTimeoutSeconds * 1000L)
            controlsVisible = false
        }
    }

    val player = remember(streamUrl, settings.afrMode) {
        val httpFactory = DefaultHttpDataSource.Factory()
            .setUserAgent("IPTV-Player/1.0")
            .setAllowCrossProtocolRedirects(true)
            .setConnectTimeoutMs(15_000)
            .setReadTimeoutMs(15_000)

        val strategy = when (settings.afrMode) {
            AfrMode.OFF -> C.VIDEO_CHANGE_FRAME_RATE_STRATEGY_OFF
            AfrMode.SEAMLESS_ONLY -> C.VIDEO_CHANGE_FRAME_RATE_STRATEGY_ONLY_IF_SEAMLESS
            AfrMode.ALWAYS -> C.VIDEO_CHANGE_FRAME_RATE_STRATEGY_OFF
        }

        ExoPlayer.Builder(context)
            .setMediaSourceFactory(
                DefaultMediaSourceFactory(DefaultDataSource.Factory(context, httpFactory))
            )
            .build().apply {
                setVideoChangeFrameRateStrategy(strategy)
                setMediaItem(MediaItem.fromUri(Uri.parse(streamUrl)))
                prepare()
                playWhenReady = true
            }
    }

    // Fortschrittsanzeige für Catch-Up / Timeshift
    LaunchedEffect(player, catchUpProgram) {
        while (true) {
            positionMs = player.currentPosition.coerceAtLeast(0L)
            durationMs = player.duration.takeIf { it > 0L && it != C.TIME_UNSET } ?: 0L
            isPlaying = player.isPlaying
            delay(500L)
        }
    }

    // AFR: ALWAYS-Modus (API 30+ Surface.setFrameRate + Display.Mode Fallback)
    LaunchedEffect(detectedFps, settings.afrMode, playerViewRef) {
        if (settings.afrMode != AfrMode.ALWAYS || detectedFps <= 1f) return@LaunchedEffect
        val surface = (playerViewRef?.videoSurfaceView as? SurfaceView)?.holder?.surface
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && surface?.isValid == true) {
            surface.setFrameRate(
                detectedFps,
                Surface.FRAME_RATE_COMPATIBILITY_FIXED_SOURCE,
                Surface.CHANGE_FRAME_RATE_ALWAYS
            )
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && surface?.isValid == true) {
            surface.setFrameRate(
                detectedFps,
                Surface.FRAME_RATE_COMPATIBILITY_FIXED_SOURCE
            )
        }

        val act = activity ?: return@LaunchedEffect
        val window = act.window ?: return@LaunchedEffect
        val display = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            act.display
        } else {
            @Suppress("DEPRECATION")
            act.windowManager.defaultDisplay
        } ?: return@LaunchedEffect

        val curMode = display.mode
        val candidates = display.supportedModes.filter {
            it.physicalWidth == curMode.physicalWidth &&
                it.physicalHeight == curMode.physicalHeight
        }
        val best = candidates.minByOrNull { mode ->
            val ratio = mode.refreshRate / detectedFps
            val rounded = ratio.toInt().coerceAtLeast(1)
            val multipleDiff = abs(mode.refreshRate - detectedFps * rounded)
            val directDiff = abs(mode.refreshRate - detectedFps)
            minOf(directDiff, multipleDiff)
        }
        if (best != null && abs(best.refreshRate - curMode.refreshRate) > 0.1f) {
            val lp = window.attributes
            lp.preferredDisplayModeId = best.modeId
            window.attributes = lp
        }
    }

    DisposableEffect(player, lifecycleOwner) {
        val listener = object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                isBuffering = playbackState == Player.STATE_BUFFERING
            }

            override fun onIsPlayingChanged(playing: Boolean) {
                isPlaying = playing
            }

            override fun onTracksChanged(tracks: Tracks) {
                for (group in tracks.groups) {
                    if (group.type == C.TRACK_TYPE_VIDEO && group.isSelected && group.length > 0) {
                        val fps = group.getTrackFormat(0).frameRate
                        if (fps > 1f) {
                            detectedFps = fps
                            break
                        }
                    }
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                isBuffering = false
                errorText = error.localizedMessage ?: "Stream konnte nicht abgespielt werden."
            }
        }
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_PAUSE -> player.pause()
                Lifecycle.Event.ON_RESUME -> if (errorText == null) player.play()
                else -> Unit
            }
        }
        player.addListener(listener)
        lifecycleOwner.lifecycle.addObserver(observer)

        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            player.removeListener(listener)
            player.release()
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null
            ) {
                controlsVisible = !controlsVisible
                if (controlsVisible) interactionTick++
            }
    ) {
        AndroidView(
            factory = { ctx ->
                PlayerView(ctx).apply {
                    this.player = player
                    useController = false
                    keepScreenOn = true
                    layoutParams = FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT
                    )
                    playerViewRef = this
                }
            },
            update = { pv ->
                pv.player = player
                if (playerViewRef !== pv) playerViewRef = pv
            },
            modifier = Modifier.fillMaxSize()
        )

        AnimatedVisibility(
            visible = controlsVisible,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier
                .fillMaxSize()
                .alpha(settings.controlsOpacity)
        ) {
            Box(modifier = Modifier.fillMaxSize()) {
                // Obere Leiste
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .align(Alignment.TopCenter)
                        .background(Color.Black.copy(alpha = 0.72f))
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    TextButton(onClick = {
                        interactionTick++
                        onBack()
                    }) { Text("← Zurück", color = Color.White) }

                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .padding(horizontal = 8.dp)
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                text = channel.name,
                                color = Color.White,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(
                                text = if (catchUpProgram != null) "CATCH-UP" else "LIVE",
                                color = if (catchUpProgram != null) Color(0xFFFFC107) else Color(0xFF4CAF50),
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Bold
                            )
                            if (detectedFps > 1f) {
                                Spacer(Modifier.width(8.dp))
                                Text(
                                    text = "%.2f fps".format(detectedFps),
                                    color = Color.LightGray,
                                    fontSize = 11.sp
                                )
                            }
                        }
                        val subTitle = catchUpProgram?.title ?: currentEpg?.title.orEmpty()
                        if (subTitle.isNotBlank()) {
                            Text(
                                text = subTitle,
                                color = Color.LightGray,
                                fontSize = 12.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }

                    if (catchUpProgram != null) {
                        TextButton(onClick = {
                            interactionTick++
                            onBackToLive()
                        }) { Text("Zum Live", color = Color(0xFF4CAF50)) }
                    }

                    TextButton(onClick = {
                        interactionTick++
                        onToggleFavorite()
                    }) {
                        Text(
                            text = if (isFavorite) "★" else "☆",
                            color = if (isFavorite) Color(0xFFFFC107) else Color.White,
                            fontSize = 22.sp
                        )
                    }
                }

                // Untere Steuerleiste
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .align(Alignment.BottomCenter)
                        .background(Color.Black.copy(alpha = 0.72f))
                        .padding(horizontal = 16.dp, vertical = 12.dp)
                ) {
                    if (catchUpProgram != null && durationMs > 0L) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(formatDurationMs(positionMs), color = Color.White, fontSize = 12.sp)
                            Slider(
                                value = (positionMs.toFloat() / durationMs.toFloat()).coerceIn(0f, 1f),
                                onValueChange = { frac ->
                                    interactionTick++
                                    player.seekTo((frac * durationMs).toLong())
                                },
                                modifier = Modifier
                                    .weight(1f)
                                    .padding(horizontal = 8.dp)
                            )
                            Text(formatDurationMs(durationMs), color = Color.White, fontSize = 12.sp)
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceEvenly,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        TextButton(onClick = {
                            interactionTick++
                            onPrevChannel()
                        }) { Text("⏮ Vorheriger", color = Color.White) }

                        if (catchUpProgram != null) {
                            TextButton(onClick = {
                                interactionTick++
                                player.seekTo((player.currentPosition - 10_000L).coerceAtLeast(0L))
                            }) { Text("-10s", color = Color.White) }
                        }

                        Button(onClick = {
                            interactionTick++
                            if (player.isPlaying) player.pause() else player.play()
                        }) { Text(if (isPlaying) "⏸ Pause" else "▶ Start") }

                        if (catchUpProgram != null) {
                            TextButton(onClick = {
                                interactionTick++
                                player.seekTo(player.currentPosition + 30_000L)
                            }) { Text("+30s", color = Color.White) }
                        }

                        TextButton(onClick = {
                            interactionTick++
                            onNextChannel()
                        }) { Text("Nächster ⏭", color = Color.White) }
                    }
                }
            }
        }

        if (isBuffering && errorText == null) {
            CircularProgressIndicator(color = Color.White, modifier = Modifier.align(Alignment.Center))
        }

        errorText?.let { err ->
            Column(
                modifier = Modifier
                    .align(Alignment.Center)
                    .clip(RoundedCornerShape(12.dp))
                    .background(Color.Black.copy(alpha = 0.85f))
                    .padding(20.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text(err, color = Color.White)
                Spacer(Modifier.height(12.dp))
                Button(onClick = {
                    errorText = null
                    isBuffering = true
                    player.prepare()
                    player.play()
                }) { Text("Erneut versuchen") }
            }
        }
    }
}

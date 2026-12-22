package app.mediartsp

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.media3.common.MediaItem
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import androidx.core.net.toUri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        StreamPrefs.applyTo(this)
        // A brand-new task (not a config-change/process-death restore) starts
        // clean: nothing from the previous session is shown in the viewer.
        if (savedInstanceState == null) {
            StreamPrefs.clearLastUri(this)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 7)
        }
        val controller = (application as MediaRtspApp).controller
        setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.background,
                    contentColor = MaterialTheme.colorScheme.onBackground,
                ) {
                    MainScreen(controller)
                }
            }
        }
    }

    override fun onDestroy() {
        if (isFinishing) {
            (application as MediaRtspApp).controller.stopNow()
            stopService(Intent(this, StreamService::class.java))
        }
        super.onDestroy()
    }
}

@Composable
private fun MainScreen(controller: app.mediartsp.rtsp.StreamController) {
    val context = LocalContext.current
    // Keyed on the process token: within this process activity recreation
    // keeps the selection, but after the process dies the saved state no
    // longer matches and the viewer starts empty.
    val processToken = (context.applicationContext as MediaRtspApp).processToken
    var uriString by rememberSaveable(processToken) {
        mutableStateOf<String?>(StreamPrefs.lastUri(context))
    }
    val uri: Uri? = uriString?.toUri()
    val state by controller.state.collectAsState()
    // Viewer height follows the screen (not a Column weight, which is
    // meaningless inside a verticalScroll and pushed the buttons off-screen).
    val viewerHeight = (LocalConfiguration.current.screenHeightDp.dp * 0.36f)
        .coerceIn(170.dp, 400.dp)

    val info by produceState<MediaInfo?>(initialValue = null, uriString) {
        value = withContext(Dispatchers.IO) {
            uri?.let { MediaInfoLoader.load(context, it) }
        }
    }
    val isImage = info?.mime?.startsWith("image/") == true || uriString?.contains("image") == true
    val bitmap by produceState<Bitmap?>(initialValue = null, uriString) {
        value = withContext(Dispatchers.IO) {
            if (info?.mime?.startsWith("image/") == true) {
                uri?.let { MediaInfoLoader.loadBitmap(context, it) }
            } else null
        }
    }

    val player = remember {
        ExoPlayer.Builder(context).build()
    }
    DisposableEffect(player) {
        onDispose { player.release() }
    }
    LaunchedEffect(uriString) {
        if (uri != null && info?.isVideo != false) {
            player.setMediaItem(MediaItem.fromUri(uri))
            player.prepare()
        } else {
            player.clearMediaItems()
        }
    }
    // While the RTSP server is actually sending frames, keep the on-phone
    // preview at the same point of the same file so it shows what viewers get.
    LaunchedEffect(state.streaming) {
        if (state.streaming) {
            player.seekTo(0)
            player.play()
        }
    }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { picked ->
        if (picked != null) {
            try {
                context.contentResolver.takePersistableUriPermission(
                    picked, Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            } catch (_: Exception) {
                // Some providers don't offer persistable grants; the fd
                // streaming path still works while the grant lasts.
            }
            if (state.running && picked != controller.currentUri) {
                controller.stopNow()
                context.stopService(Intent(context, StreamService::class.java))
            }
            uriString = picked.toString()
            StreamPrefs.saveLastUri(context, picked.toString())
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .statusBarsPadding()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                "MediaRTSP",
                style = MaterialTheme.typography.headlineMedium,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onBackground,
                modifier = Modifier.weight(1f),
            )
            Button(
                onClick = {
                    context.startActivity(Intent(context, SettingsActivity::class.java))
                },
                colors = ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.primary,
                    contentColor = MaterialTheme.colorScheme.onPrimary,
                ),
            ) {
                Text("Settings")
            }
        }

        Spacer(Modifier.height(12.dp))

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(viewerHeight)
                .clip(RoundedCornerShape(16.dp))
                .background(Color.Black),
            contentAlignment = Alignment.Center,
        ) {
            when {
                uri == null -> Text(
                    "Pick a video or image to begin.",
                    color = Color.Gray,
                    modifier = Modifier.padding(24.dp),
                )
                bitmap != null -> Image(
                    bitmap = bitmap!!.asImageBitmap(),
                    contentDescription = info?.name,
                    contentScale = ContentScale.Fit,
                    modifier = Modifier.fillMaxSize(),
                )
                else -> AndroidView(
                    factory = { ctx ->
                        PlayerView(ctx).apply {
                            this.player = player
                            useController = true
                        }
                    },
                    modifier = Modifier.fillMaxSize(),
                )
            }
        }

        Spacer(Modifier.height(10.dp))

        val currentInfo = info
        Text(
            when {
                uri == null -> "No media selected."
                currentInfo == null -> "Reading file info…"
                else -> buildString {
                    append(currentInfo.name)
                    if (currentInfo.isVideo && currentInfo.durationMs > 0) {
                        append("  •  ").append(formatDuration(currentInfo.durationMs))
                    }
                    if (currentInfo.width > 0) {
                        val (streamW, streamH) = currentInfo.streamDims(StreamPrefs.orientation(context))
                        append("  •  stream ").append(streamW)
                            .append("×").append(streamH)
                    }
                    append("  •  ").append(currentInfo.mime)
                }
            },
            style = MaterialTheme.typography.bodyMedium,
        )

        Spacer(Modifier.height(10.dp))

        val durationMs = info?.durationMs ?: 0L
        if (uri != null && durationMs > 0L) {
            var seekMs by remember(uriString) { mutableStateOf(0L) }
            Slider(
                value = seekMs.toFloat(),
                onValueChange = { seekMs = it.toLong() },
                valueRange = 0f..durationMs.toFloat(),
                onValueChangeFinished = {
                    player.seekTo(seekMs)
                    if (state.running) {
                        uri?.let { selected ->
                            controller.start(
                                selected,
                                StreamPrefs.port(context),
                                StreamPrefs.orientation(context),
                                startOffsetMs = seekMs,
                            )
                        }
                    }
                },
                modifier = Modifier.fillMaxWidth(),
            )
            Text(
                "Seek: " + formatDuration(seekMs) + " / " + formatDuration(durationMs),
                style = MaterialTheme.typography.bodySmall,
            )
        }

        Card(
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(Modifier.padding(14.dp)) {
                Text(
                    if (state.running) {
                        if (state.streaming) "● LIVE — streaming now" else "● Server running"
                    } else {
                        "○ Server stopped"
                    },
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold,
                )
                if (state.running) {
                    Text(state.url, style = MaterialTheme.typography.bodyLarge)
                    Text("Port ${state.port}  •  Clients: ${state.clients}")
                }
                Text(state.message, style = MaterialTheme.typography.bodySmall)
            }
        }

        Spacer(Modifier.height(12.dp))

        Row {
            Button(
                onClick = { picker.launch(arrayOf("video/*", "image/*")) },
                modifier = Modifier.weight(1f),
            ) {
                Text("Pick media")
            }
            Spacer(Modifier.weight(0.15f))
            if (state.running) {
                OutlinedButton(
                    onClick = {
                        controller.stopNow()
                        context.stopService(Intent(context, StreamService::class.java))
                    },
                    modifier = Modifier.weight(1f),
                ) {
                    Text("Stop")
                }
            } else {
                Button(
                    onClick = {
                        uri?.let { selected ->
                            controller.start(
                                selected,
                                StreamPrefs.port(context),
                                StreamPrefs.orientation(context),
                            )
                            val serviceIntent = Intent(context, StreamService::class.java)
                            ContextCompat.startForegroundService(context, serviceIntent)
                        }
                    },
                    enabled = uri != null,
                    modifier = Modifier.weight(1f),
                ) {
                    Text("Play")
                }
            }
        }

        if (isImage) {
            Spacer(Modifier.height(8.dp))
            Text(
                "Images play once in the viewer; RTSP streaming needs a video file (H.264/HEVC and other video are converted automatically).",
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
}

private fun formatDuration(ms: Long): String {
    val totalSeconds = ms / 1000
    val minutes = totalSeconds / 60
    val seconds = totalSeconds % 60
    return "%d:%02d".format(minutes, seconds)
}

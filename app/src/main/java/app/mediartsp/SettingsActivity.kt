package app.mediartsp

import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp

class SettingsActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        StreamPrefs.applyTo(this)
        val controller = (application as MediaRtspApp).controller
        setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.background,
                    contentColor = MaterialTheme.colorScheme.onBackground,
                ) {
                    SettingsScreen(
                        controller = controller,
                        onOrientationApplied = { StreamPrefs.applyTo(this) },
                    )
                }
            }
        }
    }
}

@Composable
private fun SettingsScreen(
    controller: app.mediartsp.rtsp.StreamController,
    onOrientationApplied: () -> Unit,
) {
    val context = LocalContext.current
    val state by controller.state.collectAsState()
    var portText by remember { mutableStateOf(StreamPrefs.port(context).toString()) }
    var orientation by remember { mutableStateOf(StreamPrefs.orientation(context)) }
    var codec by remember { mutableStateOf(StreamPrefs.videoCodec(context)) }
    var stopAfterPlayback by remember { mutableStateOf(StreamPrefs.stopAfterPlayback(context)) }
    var error by remember { mutableStateOf<String?>(null) }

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
                "Settings",
                style = MaterialTheme.typography.headlineMedium,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.weight(1f),
            )
            OutlinedButton(onClick = { (context as ComponentActivity).finish() }) {
                Text("Back")
            }
        }

        Spacer(Modifier.height(20.dp))
        Text("RTSP port", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(6.dp))
        OutlinedTextField(
            value = portText,
            onValueChange = { portText = it.filter { c -> c.isDigit() }.take(5) },
            label = { Text("Port (1024–65535)") },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        Text(
            "Default 8554. Saving a new port restarts a running stream on it.",
            style = MaterialTheme.typography.bodySmall,
        )

        Spacer(Modifier.height(20.dp))
        Text("RTSP stream orientation", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(6.dp))
        StreamPrefs.OrientationMode.entries.forEach { mode ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                RadioButton(
                    selected = orientation == mode,
                    onClick = { orientation = mode },
                )
                Text(
                    when (mode) {
                        StreamPrefs.OrientationMode.PORTRAIT ->
                            "Always Portrait — the stream presents tall"
                        StreamPrefs.OrientationMode.LANDSCAPE ->
                            "Always Landscape — the stream presents wide"
                    },
                )
            }
        }
        Text(
            "The app screen always stays Portrait. This setting applies to the " +
                "RTSP media only: the file is rotated into the chosen family " +
                "(re-encoded when the family differs from the file's). Changing " +
                "it while streaming restarts the stream on the new setting.",
            style = MaterialTheme.typography.bodySmall,
        )

        Spacer(Modifier.height(20.dp))
        Text("Stream video codec", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(6.dp))
        StreamPrefs.VideoCodecPref.entries.forEach { mode ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                RadioButton(
                    selected = codec == mode,
                    onClick = { codec = mode },
                )
                Text(
                    when (mode) {
                        StreamPrefs.VideoCodecPref.AUTO ->
                            "Auto — copy the file's own H.264/HEVC when possible"
                        StreamPrefs.VideoCodecPref.H264 ->
                            "H.264 — always stream H.264 (converting if needed)"
                        StreamPrefs.VideoCodecPref.HEVC ->
                            "HEVC (H.265) — always stream HEVC (converting if needed)"
                    },
                )
            }
        }
        Text(
            "Other video (VP9/AV1/…) is converted to the chosen codec, or " +
                "H.264 in Auto. HEVC needs a viewer that decodes H.265.",
            style = MaterialTheme.typography.bodySmall,
        )

        if (error != null) {
            Spacer(Modifier.height(12.dp))
            Text(error!!, color = MaterialTheme.colorScheme.error)
        }

        Spacer(Modifier.height(20.dp))
        Text("Playback", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(6.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Switch(
                checked = stopAfterPlayback,
                onCheckedChange = { stopAfterPlayback = it },
            )
            Spacer(Modifier.height(0.dp))
            Text("  Auto-stop after the video plays once")
        }
        Text(
            "When on, the stream and server stop after the media reaches the end " +
                "instead of looping. When off, the file loops for viewers.",
            style = MaterialTheme.typography.bodySmall,
        )

        Spacer(Modifier.height(20.dp))
        Button(
            onClick = {
                val parsed = portText.toIntOrNull()
                if (parsed == null || parsed !in 1024..65535) {
                    error = "Port must be a number between 1024 and 65535."
                } else {
                    error = null
                    val oldPort = StreamPrefs.port(context)
                    val oldMode = StreamPrefs.orientation(context)
                    val oldCodec = StreamPrefs.videoCodec(context)
                    StreamPrefs.savePort(context, parsed)
                    StreamPrefs.saveOrientation(context, orientation)
                    StreamPrefs.saveVideoCodec(context, codec)
                    StreamPrefs.saveStopAfterPlayback(context, stopAfterPlayback)
                    onOrientationApplied()
                    Toast.makeText(context, "Settings saved", Toast.LENGTH_SHORT).show()
                    if (state.running && (parsed != oldPort || orientation != oldMode || codec != oldCodec)) {
                        controller.currentUri?.let { uri ->
                            controller.start(uri, parsed, orientation)
                        }
                    }
                }
            },
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text("Save settings")
        }

        Spacer(Modifier.height(24.dp))
        Text("Stream status", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(8.dp))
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

        if (state.running) {
            Spacer(Modifier.height(12.dp))
            OutlinedButton(
                onClick = {
                    controller.stopNow()
                    context.stopService(android.content.Intent(context, StreamService::class.java))
                },
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text("Stop stream")
            }
        }
    }
}

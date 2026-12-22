package app.mediartsp.rtsp

import android.content.Context
import android.net.Uri
import app.mediartsp.StreamPrefs
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.concurrent.Executors

/**
 * Owns the [MediaEngine] + [RtspServer] pair and exposes one UI state.
 * Lives in the Application so either activity can start/stop the stream
 * and neither's recreation interrupts it.
 */
class StreamController(private val context: Context) {

    data class UiState(
        val running: Boolean = false,
        val streaming: Boolean = false,
        val port: Int = StreamPrefs.DEFAULT_PORT,
        val url: String = "",
        val clients: Int = 0,
        val message: String = "Pick a media file, then press Play.",
    )

    private val prefs = StreamPrefs
    private fun prefsPort() = prefs.port(context)

    private val _state = MutableStateFlow(UiState(port = prefsPort()))
    val state: StateFlow<UiState> = _state

    private val engine = MediaEngine(context)
    private val worker = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "stream-control").apply { isDaemon = true }
    }

    @Volatile private var server: RtspServer? = null
    @Volatile var currentUri: Uri? = null
        private set
    @Volatile var currentPort: Int = prefsPort()
        private set
    @Volatile var currentMode: StreamPrefs.OrientationMode = prefs.orientation(context)
        private set

    val isRunning: Boolean get() = server?.isRunning == true

    fun lanIp(): String {
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return "127.0.0.1"
            var fallback: String? = null
            for (network in interfaces) {
                if (!network.isUp || network.isLoopback || network.isVirtual) continue
                for (address in network.inetAddresses) {
                    if (address is Inet4Address && !address.isLoopbackAddress) {
                        val ip = address.hostAddress ?: continue
                        if (network.name.startsWith("wlan")) return ip
                        if (fallback == null) fallback = ip
                    }
                }
            }
            return fallback ?: "127.0.0.1"
        } catch (_: Exception) {
            return "127.0.0.1"
        }
    }

    @Volatile private var generation = 0

    fun start(
        uri: Uri,
        port: Int,
        mode: StreamPrefs.OrientationMode = prefs.orientation(context),
        startOffsetMs: Long = 0L,
    ) {
        val gen = ++generation
        android.util.Log.i("MediaRTSP", "start gen=$gen uri=$uri port=$port wasRunning=$isRunning")
        Thread({
            if (gen != generation) {
                android.util.Log.w("MediaRTSP", "start gen=$gen superseded")
                return@Thread
            }
            stopInternal()
            currentUri = uri
            currentPort = port
            currentMode = mode
            _state.update {
                it.copy(
                    running = false, streaming = false, port = port, url = "",
                    message = "Preparing stream...",
                )
            }
            val probe = engine.probe(uri, mode)
            if (gen != generation) return@Thread
            val format = probe.getOrElse { error ->
                android.util.Log.e("MediaRTSP", "probe failed gen=$gen: ${error.message}")
                _state.update {
                    it.copy(message = error.message ?: "Could not read this file.")
                }
                return@Thread
            }
            val ip = lanIp()
            val rtsp = RtspServer(
                port = port,
                format = format,
                engine = engine,
                uri = format.playableUri ?: uri,
                localIp = ip,
                onStreamingChanged = { streaming ->
                    _state.update { it.copy(streaming = streaming && it.running) }
                },
                onMessage = { message ->
                    _state.update {
                        it.copy(message = message, clients = server?.clientCount ?: 0)
                    }
                },
                stopAfterPlayback = StreamPrefs.stopAfterPlayback(context),
                onPlaybackFinished = {
                    stopNow()
                    try {
                        context.stopService(
                            android.content.Intent(context, app.mediartsp.StreamService::class.java)
                        )
                    } catch (_: Exception) {
                    }
                    _state.update { it.copy(message = "Playback finished. Stream stopped.") }
                },
                startOffsetUs = startOffsetMs * 1000L,
            )
            try {
                rtsp.start()
            } catch (e: Exception) {
                android.util.Log.e("MediaRTSP", "bind failed gen=$gen port=$port: ${e.message}")
                _state.update {
                    it.copy(
                        message = "Could not start the server on port $port: ${e.message}. " +
                            "Try another port in Settings.",
                    )
                }
                return@Thread
            }
            server = rtsp
            android.util.Log.i("MediaRTSP", "server up gen=$gen ${"rtsp"}://$ip:$port/stream")
            _state.update {
                UiState(
                    running = true,
                    streaming = false,
                    port = port,
                    url = "rtsp://$ip:$port/stream",
                    clients = 0,
                    message = "Live stream running. Add this URL to your XFrame RTSP scene " +
                        "(rtsp://" + ip + ":" + port + "/stream)",
                )
            }
        }, "stream-start-$gen").start()
    }
    fun stop() {
        generation++
        worker.execute { stopInternal() }
    }

    /** Immediate stop for activity teardown (runs on the caller's thread). */
    fun stopNow() {
        generation++
        stopInternal()
    }

    private fun stopInternal() {
        android.util.Log.i("MediaRTSP", "stopInternal running=" + isRunning)
        try { server?.stop() } catch (_: Exception) {}
        server = null
        _state.update {
            it.copy(running = false, streaming = false, clients = 0, url = "",
                message = "Server stopped.")
        }
    }
}

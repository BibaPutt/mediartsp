package app.mediartsp.rtsp

import android.net.Uri
import android.util.Base64
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Random
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

/**
 * Minimal RTSP server (UDP RTP) serving the picked file with packet-copy
 * H.264/HEVC (+AAC or L16 audio), transcoding to H.264/HEVC when the
 * source or stream orientation requires it. One shared playback timeline
 * ([MediaEngine]) feeds every connected session. Sync behaviour: the
 * file plays exactly once per server start (app Play button) — after it
 * finishes it stays finished and client PLAYs no longer restart it, so
 * a viewer's reconnect retries cannot replay it randomly. Only one
 * session is kept: a new SETUP closes older sessions.
 */
class RtspServer(
    private val port: Int,
    private val format: MediaEngine.StreamFormat,
    private val engine: MediaEngine,
    private val uri: Uri,
    private val localIp: String,
    private val onStreamingChanged: (streaming: Boolean) -> Unit = {},
    private val onMessage: (String) -> Unit = {},
    private val stopAfterPlayback: Boolean = false,
    private val onPlaybackFinished: () -> Unit = {},
    @Volatile var startOffsetUs: Long = 0L,
) {

    private val sessions = CopyOnWriteArrayList<Session>()
    @Volatile private var finished = false
    @Volatile private var lastPlaySession: Session? = null
    @Volatile private var serverSocket: ServerSocket? = null
    @Volatile private var acceptThread: Thread? = null
    @Volatile var isRunning: Boolean = false
        private set

    val clientCount: Int get() = sessions.size

    private val engineListener = object : MediaEngine.Listener {
        override fun onVideoFrame(frame: ByteArray, ptsUs: Long, isKeyframe: Boolean) {
            sessions.forEach { session ->
                if (session.playing) session.sendVideo(frame, ptsUs, isKeyframe)
            }
        }

        override fun onAudioFrame(frame: ByteArray, ptsUs: Long) {
            if (format.audio == null) return
            sessions.forEach { session ->
                if (session.playing) session.sendAudio(frame, ptsUs)
            }
        }

        override fun onFinished() {
            onStreamingChanged(false)
            if (stopAfterPlayback) {
                finished = true
                onMessage("Playback finished. Stream stopped.")
                onPlaybackFinished()
                return
            }
            android.util.Log.i("RtspServer", "playback EOF; looping for a live stream")
            thread(name = "rtsp-loop") {
                try { Thread.sleep(150) } catch (_: InterruptedException) { return@thread }
                if (isRunning && sessions.any { it.playing } && !engine.isPlaying) {
                    android.util.Log.i("RtspServer", "loop restart")
                    engine.play(uri, format, startOffsetUs)
                }
            }
            onMessage("Stream looped. Viewers keep a live feed.")
        }

        override fun onError(message: String) {
            onStreamingChanged(false)
            onMessage(message)
        }
    }

    /** Binds the listening socket. Throws on failure (e.g. port in use). */
    fun start() {
        check(!isRunning) { "Server already running" }
        var socket: ServerSocket? = null
        var lastError: Exception? = null
        for (attempt in 1..3) {
            try {
                val s = ServerSocket()
                s.reuseAddress = true
                s.bind(java.net.InetSocketAddress(port))
                socket = s
                break
            } catch (e: Exception) {
                lastError = e
                android.util.Log.w("RtspServer", "bind attempt $attempt failed on $port: ${e.message}")
                try { Thread.sleep(300) } catch (_: InterruptedException) {}
            }
        }
        val bound = socket ?: throw (lastError ?: IllegalStateException("bind failed"))
        serverSocket = bound
        finished = false
        isRunning = true
        engine.listener = engineListener
        android.util.Log.i("RtspServer", "listening on $localIp:$port (format=${format.video.codecMime} ${format.video.outputWidth}x${format.video.outputHeight})")
        acceptThread = thread(name = "rtsp-accept") {
            while (isRunning) {
                try {
                    val client = bound.accept()
                    android.util.Log.i("RtspServer", "client accepted from ${client.inetAddress?.hostAddress}")
                    val session = Session(client)
                    sessions.add(session)
                    session.start()
                    onMessage("Client connected (${sessions.size} watching).")
                } catch (_: Exception) {
                    if (!isRunning) break
                    android.util.Log.w("RtspServer", "accept error")
                }
            }
            android.util.Log.i("RtspServer", "accept loop ended")
        }
    }

    fun stop() {
        isRunning = false
        engine.stop()
        try { serverSocket?.close() } catch (_: Exception) {}
        serverSocket = null
        sessions.forEach { it.close() }
        sessions.clear()
        lastPlaySession = null
        acceptThread = null
    }

    private fun ensurePlaying() {
        if (!engine.isPlaying && !finished) {
            engine.play(uri, format, startOffsetUs)
        }
        if (engine.isPlaying) onStreamingChanged(true)
    }

    private fun maybeStopEngine() {
        if (sessions.none { it.playing }) {
            engine.stop()
            onStreamingChanged(false)
        }
    }

    private fun buildSdp(): String {
        val sb = StringBuilder()
        sb.append("v=0\r\n")
        sb.append("o=- 0 0 IN IP4 ").append(localIp).append("\r\n")
        sb.append("s=MediaRTSP\r\n")
        sb.append("c=IN IP4 ").append(localIp).append("\r\n")
        sb.append("t=0 0\r\n")
        sb.append("a=control:*\r\n")
        sb.append("m=video 0 RTP/AVP 96\r\n")
        val spsB64 = Base64.encodeToString(format.video.sps, Base64.NO_WRAP)
        val ppsB64 = Base64.encodeToString(format.video.pps, Base64.NO_WRAP)
        if (format.video.isHevc) {
            val vpsB64 = Base64.encodeToString(format.video.vps ?: ByteArray(0), Base64.NO_WRAP)
            sb.append("a=rtpmap:96 H265/90000\r\n")
            sb.append("a=fmtp:96 packetization-mode=1")
                .append(";sprop-vps=").append(vpsB64)
                .append(";sprop-sps=").append(spsB64)
                .append(";sprop-pps=").append(ppsB64).append("\r\n")
        } else {
            sb.append("a=rtpmap:96 H264/90000\r\n")
            sb.append("a=fmtp:96 packetization-mode=1;profile-level-id=")
                .append(format.video.profileLevelId)
                .append(";sprop-parameter-sets=").append(spsB64).append(",").append(ppsB64).append("\r\n")
        }
        sb.append("a=framesize:96 ").append(format.video.displayWidth)
            .append("-").append(format.video.displayHeight).append("\r\n")
        sb.append("a=control:trackID=0\r\n")
        val audio = format.audio
        if (audio != null) {
            sb.append("m=audio 0 RTP/AVP 97\r\n")
            if (audio.kind == MediaEngine.AudioKind.AAC) {
                sb.append("a=rtpmap:97 MPEG4-GENERIC/").append(audio.sampleRate)
                    .append("/").append(audio.channels).append("\r\n")
                val configB64 = Base64.encodeToString(audio.config, Base64.NO_WRAP)
                sb.append("a=fmtp:97 streamtype=5;profile-level-id=1;mode=AAC-hbr;config=")
                    .append(configB64)
                    .append(";sizeLength=13;indexLength=3;indexDeltaLength=3\r\n")
            } else {
                sb.append("a=rtpmap:97 L16/").append(audio.sampleRate)
                    .append("/").append(audio.channels).append("\r\n")
            }
            sb.append("a=control:trackID=1\r\n")
        }
        return sb.toString()
    }

    private inner class Session(private val socket: Socket) {
        private val remoteIp: InetAddress = socket.inetAddress
        private val random = Random()
        private val sessionId = "%08X%08X".format(random.nextInt(), random.nextInt())
        private var videoSocket: DatagramSocket? = null
        private var videoRtcpSocket: DatagramSocket? = null
        private var audioSocket: DatagramSocket? = null
        private var audioRtcpSocket: DatagramSocket? = null
        private var videoSeq = random.nextInt(65536)
        private var audioSeq = random.nextInt(65536)
        private val videoSsrc = random.nextInt()
        private val audioSsrc = random.nextInt()
        private val videoBaseTs = random.nextInt()
        private val audioBaseTs = random.nextInt()
        @Volatile var playing: Boolean = false
        @Volatile private var tcpMode = false
        @Volatile private var tcpOut: java.io.OutputStream? = null
        @Volatile private var videoChannel = 0
        @Volatile private var audioChannel = 2
        private val tcpLock = Any()

        fun start() {
            thread(name = "rtsp-session") { handleLoop() }
        }

        fun close() {
            playing = false
            listOf(videoSocket, videoRtcpSocket, audioSocket, audioRtcpSocket).forEach {
                try { it?.close() } catch (_: Exception) {}
            }
            try { socket.close() } catch (_: Exception) {}
        }

        private fun handleLoop() {
            try {
                val reader = BufferedReader(InputStreamReader(socket.getInputStream(), "UTF-8"))
                val writer = BufferedWriter(OutputStreamWriter(socket.getOutputStream(), "UTF-8"))
                tcpOut = socket.getOutputStream()
                while (!socket.isClosed) {
                    val requestLine = reader.readLine() ?: break
                    if (requestLine.isBlank()) continue
                    val headers = mutableMapOf<String, String>()
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (line.isEmpty()) break
                        val idx = line.indexOf(':')
                        if (idx > 0) {
                            headers[line.substring(0, idx).trim().lowercase()] =
                                line.substring(idx + 1).trim()
                        }
                    }
                    val parts = requestLine.split(" ")
                    val method = parts.getOrElse(0) { "" }
                    val cseq = headers["cseq"] ?: "0"
                    when (method.uppercase()) {
                        "OPTIONS" -> respond(writer, 200, "OK", cseq,
                            "Public: OPTIONS, DESCRIBE, SETUP, PLAY, PAUSE, TEARDOWN\r\n")
                        "DESCRIBE" -> {
                            val sdp = buildSdp()
                            respond(writer, 200, "OK", cseq,
                                "Content-Base: rtsp://$localIp:$port/stream/\r\n" +
                                    "Content-Type: application/sdp\r\n" +
                                    "Content-Length: ${sdp.toByteArray().size}\r\n", sdp)
                        }
                        "SETUP" -> handleSetup(writer, requestLine, headers, cseq)
                        "PLAY" -> {
                            android.util.Log.i("RtspServer", "PLAY session=$sessionId finished=$finished enginePlaying=${engine.isPlaying}")
                            // A PLAY from a new viewer session restarts the
                            // file from the beginning, so the viewer always
                            // sees it from the start — never mid-file. A
                            // repeated PLAY from the same session is ignored.
                            if (engine.isPlaying && lastPlaySession != null &&
                                lastPlaySession !== this
                            ) {
                                engine.stop()
                            }
                            // After EOF a viewer PLAY replays the file from
                            // the start instead of leaving the client blank.
                            if (finished && !engine.isPlaying) {
                                finished = false
                                lastPlaySession = null
                            }
                            playing = true
                            lastPlaySession = this
                            ensurePlaying()
                            respond(writer, 200, "OK", cseq,
                                "Session: $sessionId\r\n" +
                                    "Range: npt=0.000-\r\n")
                        }
                        "PAUSE" -> {
                            playing = false
                            maybeStopEngine()
                            respond(writer, 200, "OK", cseq, "Session: $sessionId\r\n")
                        }
                        "TEARDOWN" -> {
                            respond(writer, 200, "OK", cseq, "Session: $sessionId\r\n")
                            break
                        }
                        else -> respond(writer, 501, "Not Implemented", cseq, "")
                    }
                }
            } catch (_: Exception) {
                // Client went away mid-session; cleanup below.
            } finally {
                sessions.remove(this)
                val wasPlaying = playing
                close()
                if (wasPlaying) maybeStopEngine()
                onMessage("Client disconnected (${sessions.size} watching).")
            }
        }

        private fun respond(
            writer: BufferedWriter,
            code: Int,
            text: String,
            cseq: String,
            extraHeaders: String,
            body: String? = null,
        ) {
            synchronized(tcpLock) {
                val sb = StringBuilder()
                sb.append("RTSP/1.0 ").append(code).append(' ').append(text).append("\r\n")
                sb.append("CSeq: ").append(cseq).append("\r\n")
                sb.append(extraHeaders)
                sb.append("\r\n")
                if (body != null) sb.append(body)
                writer.write(sb.toString())
                writer.flush()
            }
        }

        private fun openUdpPair(): Pair<DatagramSocket, DatagramSocket>? {
            return try {
                val rtp = DatagramSocket()
                val rtcp = DatagramSocket(rtp.localPort + 1)
                rtp to rtcp
            } catch (_: Exception) {
                try {
                    val rtp = DatagramSocket()
                    val rtcp = DatagramSocket()
                    rtp to rtcp
                } catch (_: Exception) {
                    null
                }
            }
        }

        private fun handleSetup(
            writer: BufferedWriter,
            requestLine: String,
            headers: Map<String, String>,
            cseq: String,
        ) {
            // Single viewer: a new SETUP supersedes any older session, so
            // stale reconnects never pile up as phantom clients.
            sessions.forEach { other -> if (other !== this) other.close() }
            val transport = headers["transport"] ?: ""
            val isAudio = requestLine.contains("trackID=1")
            if (transport.contains("interleaved", ignoreCase = true) ||
                transport.contains("RTP/AVP/TCP", ignoreCase = true)) {
                val m = Regex("interleaved=([0-9]+)(?:-([0-9]+))?").find(transport)
                val baseCh = m?.groupValues?.get(1)?.toIntOrNull() ?: if (isAudio) 2 else 0
                tcpMode = true
                if (isAudio) audioChannel = baseCh else videoChannel = baseCh
                val ssrc = if (isAudio) audioSsrc else videoSsrc
                respond(writer, 200, "OK", cseq,
                    "Transport: RTP/AVP/TCP;unicast;interleaved=$baseCh-${baseCh + 1};" +
                        "ssrc=%08X\r\n".format(ssrc) +
                        "Session: $sessionId;timeout=60\r\n")
                return
            }
            val pair = openUdpPair()
            if (pair == null) {
                respond(writer, 500, "Internal Server Error", cseq, "")
                return
            }
            val (rtpSocket, rtcpSocket) = pair
            if (isAudio) {
                audioSocket = rtpSocket; audioRtcpSocket = rtcpSocket
            } else {
                videoSocket = rtpSocket; videoRtcpSocket = rtcpSocket
            }
            val clientPorts = parseClientPorts(transport)
            if (isAudio) {
                clientAudioRtpPort = clientPort(clientPorts, 0)
            } else {
                clientVideoRtpPort = clientPort(clientPorts, 0)
            }
            val ssrc = if (isAudio) audioSsrc else videoSsrc
            respond(writer, 200, "OK", cseq,
                "Transport: RTP/AVP/UDP;unicast;" +
                    "client_port=${parseClientPorts(transport)};" +
                    "server_port=${rtpSocket.localPort}-${rtcpSocket.localPort};" +
                    "ssrc=%08X\r\n".format(ssrc) +
                    "Session: $sessionId;timeout=60\r\n")
        }

        private fun parseClientPorts(transport: String): String {
            val match = Regex("client_port=([0-9]+(?:-[0-9]+)?)").find(transport)
            return match?.groupValues?.get(1) ?: "0-1"
        }

        private fun clientPort(transportPorts: String, offset: Int): Int {
            val parts = transportPorts.split("-")
            val base = parts[0].toIntOrNull() ?: 0
            return if (offset == 0) base else (parts.getOrNull(1)?.toIntOrNull() ?: base + 1)
        }

        // Client ports are parsed from the SETUP Transport header; stored here via header parse at send time.
        @Volatile private var clientVideoRtpPort: Int = -1
        @Volatile private var clientAudioRtpPort: Int = -1

        private fun rtpPacket(
            payloadType: Int,
            marker: Boolean,
            seq: Int,
            timestamp: Int,
            ssrc: Int,
            payloadOffset: Int,
            payloadLength: Int,
            payload: ByteArray,
        ): ByteArray {
            val packet = ByteArray(12 + payloadLength)
            packet[0] = 0x80.toByte()
            packet[1] = ((if (marker) 0x80 else 0x00) or payloadType).toByte()
            packet[2] = (seq shr 8).toByte()
            packet[3] = seq.toByte()
            packet[4] = (timestamp shr 24).toByte()
            packet[5] = (timestamp shr 16).toByte()
            packet[6] = (timestamp shr 8).toByte()
            packet[7] = timestamp.toByte()
            packet[8] = (ssrc shr 24).toByte()
            packet[9] = (ssrc shr 16).toByte()
            packet[10] = (ssrc shr 8).toByte()
            packet[11] = ssrc.toByte()
            System.arraycopy(payload, payloadOffset, packet, 12, payloadLength)
            return packet
        }

        private fun writeTcpFrame(channel: Int, packet: ByteArray) {
            val out = tcpOut ?: return
            synchronized(tcpLock) {
                try {
                    out.write(0x24)
                    out.write(channel)
                    out.write((packet.size shr 8) and 0xFF)
                    out.write(packet.size and 0xFF)
                    out.write(packet)
                    out.flush()
                } catch (_: Exception) {
                    // Client went away; control connection cleanup handles it.
                }
            }
        }

        fun sendUdp(socket: DatagramSocket?, destPort: Int, data: ByteArray) {
            if (tcpMode) {
                // Payload type 97 is audio in this server, 96 is video.
                val pt = if (data.size > 1) data[1].toInt() and 0x7F else 96
                writeTcpFrame(if (pt == 97) audioChannel else videoChannel, data)
                return
            }
            if (socket == null || destPort <= 0) return
            try {
                val dest = DatagramPacket(data, data.size, remoteIp, destPort)
                socket.send(dest)
            } catch (_: Exception) {
                // Client unreachable; the control connection will surface it.
            }
        }

        fun sendVideo(frame: ByteArray, ptsUs: Long, isKeyframe: Boolean) {
            val rtp = videoSocket
            if (!tcpMode && rtp == null) return
            val destPort = if (tcpMode) 1 else clientVideoRtpPort
            if (!tcpMode && destPort <= 0) return
            val timestamp = videoBaseTs + (ptsUs / 1000L * 90L).toInt()
            val isHevc = format.video.isHevc
            val nals = mutableListOf<ByteArray>()
            if (isKeyframe) {
                if (isHevc) format.video.vps?.let { nals.add(it) }
                nals.add(format.video.sps)
                nals.add(format.video.pps)
            }
            NalUtil.splitNals(frame).forEach { nal ->
                if (isHevc) {
                    // Slice NALs only (TRAIL…CRA); skip VPS/SPS/PPS (sent in
                    // SDP + prepended on keyframes), AUD and SEI.
                    if (NalUtil.hevcNalType(nal) in 0..21) nals.add(nal)
                } else {
                    val type = NalUtil.nalType(nal)
                    if (type == 5 || type == 1) nals.add(nal)
                }
            }
            val mtu = 1200
            nals.forEachIndexed { nalIndex, nal ->
                val isLastNal = nalIndex == nals.lastIndex
                if (nal.size <= mtu) {
                    val packet = rtpPacket(96, isLastNal, videoSeq, timestamp, videoSsrc, 0, nal.size, nal)
                    videoSeq = (videoSeq + 1) and 0xFFFF
                    sendUdp(rtp, destPort, packet)
                } else if (isHevc) {
                    // HEVC FU: 2-byte NAL header (type 49) + FU header octet.
                    val type = NalUtil.hevcNalType(nal)
                    var offset = 2
                    while (offset < nal.size) {
                        val chunkLen = minOf(mtu - 3, nal.size - offset)
                        val isFirst = offset == 2
                        val isLastChunk = offset + chunkLen >= nal.size
                        val fuPayload = ByteArray(3 + chunkLen)
                        fuPayload[0] = ((nal[0].toInt() and 0x80) or (49 shl 1)).toByte()
                        fuPayload[1] = nal[1]
                        var fuHeader = type
                        if (isFirst) fuHeader = fuHeader or 0x80
                        if (isLastChunk) fuHeader = fuHeader or 0x40
                        fuPayload[2] = fuHeader.toByte()
                        System.arraycopy(nal, offset, fuPayload, 3, chunkLen)
                        val packet = rtpPacket(
                            96, isLastChunk && isLastNal, videoSeq, timestamp, videoSsrc,
                            0, fuPayload.size, fuPayload
                        )
                        videoSeq = (videoSeq + 1) and 0xFFFF
                        sendUdp(rtp, destPort, packet)
                        offset += chunkLen
                    }
                } else {
                    // FU-A fragmentation
                    val type = NalUtil.nalType(nal)
                    val nri = nal[0].toInt() and 0xE0
                    var offset = 1
                    while (offset < nal.size) {
                        val chunkLen = minOf(mtu - 2, nal.size - offset)
                        val isFirst = offset == 1
                        val isLastChunk = offset + chunkLen >= nal.size
                        val fuPayload = ByteArray(2 + chunkLen)
                        fuPayload[0] = (nri or 28).toByte()
                        var fuHeader = type
                        if (isFirst) fuHeader = fuHeader or 0x80
                        if (isLastChunk) fuHeader = fuHeader or 0x40
                        fuPayload[1] = fuHeader.toByte()
                        System.arraycopy(nal, offset, fuPayload, 2, chunkLen)
                        val packet = rtpPacket(
                            96, isLastChunk && isLastNal, videoSeq, timestamp, videoSsrc,
                            0, fuPayload.size, fuPayload
                        )
                        videoSeq = (videoSeq + 1) and 0xFFFF
                        sendUdp(rtp, destPort, packet)
                        offset += chunkLen
                    }
                }
            }
        }

        fun sendAudio(frame: ByteArray, ptsUs: Long) {
            val rtp = audioSocket
            if (!tcpMode && rtp == null) return
            val destPort = if (tcpMode) 1 else clientAudioRtpPort
            if (!tcpMode && destPort <= 0) return
            val timestamp = audioBaseTs + (ptsUs * (format.audio?.sampleRate ?: 48000) / 1_000_000L).toInt()
            if (format.audio?.kind == MediaEngine.AudioKind.AAC) {
                // AAC-hre: 2-byte AU header (size includes the header) + raw AAC.
                // RFC3640 AAC-hbr: 16-bit AU-headers-size (=16 for one AU),
                // then the 16-bit AU header (13-bit size + 3-bit index), then AAC.
                val payload = ByteArray(4 + frame.size)
                payload[0] = 0
                payload[1] = 16
                val auSize = frame.size
                payload[2] = ((auSize shr 5) and 0xFF).toByte()
                payload[3] = ((auSize shl 3) and 0xFF).toByte()
                System.arraycopy(frame, 0, payload, 4, frame.size)
                val packet = rtpPacket(97, true, audioSeq, timestamp, audioSsrc, 0, payload.size, payload)
                audioSeq = (audioSeq + 1) and 0xFFFF
                sendUdp(rtp, destPort, packet)
            } else {
                // L16: raw PCM16 samples, chunked to MTU (marker on last).
                var offset = 0
                while (offset < frame.size) {
                    val chunkLen = minOf(1200, frame.size - offset)
                    val isLast = offset + chunkLen >= frame.size
                    val packet = rtpPacket(97, isLast, audioSeq, timestamp, audioSsrc, offset, chunkLen, frame)
                    audioSeq = (audioSeq + 1) and 0xFFFF
                    sendUdp(rtp, destPort, packet)
                    offset += chunkLen
                }
            }
        }
    }
}

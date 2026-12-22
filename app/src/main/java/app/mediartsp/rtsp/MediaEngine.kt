package app.mediartsp.rtsp

import android.content.Context
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.util.Log
import app.mediartsp.StreamPrefs
import com.arthenica.ffmpegkit.FFmpegKit
import com.arthenica.ffmpegkit.ReturnCode
import java.io.File
import java.nio.ByteBuffer

/** Annex-B NAL helpers shared by the engine (keyframe scan) and the server
 *  (RTP packetization). */
object NalUtil {

    /** Splits an Annex-B access unit into NAL units without start codes.
     *  Emulation-prevention bytes are kept intact, exactly as they belong
     *  in an RTP H.264 payload. */
    fun splitNals(frame: ByteArray): List<ByteArray> {
        val starts = mutableListOf<Int>() // index of first 00 of the start code
        var i = 0
        while (i + 2 < frame.size) {
            if (frame[i] == 0.toByte() && frame[i + 1] == 0.toByte() && frame[i + 2] == 1.toByte()) {
                val start = if (i > 0 && frame[i - 1] == 0.toByte()) i - 1 else i
                if (starts.isEmpty() || starts.last() != start) starts.add(start)
                i += 3
            } else {
                i++
            }
        }
        if (starts.isEmpty()) return listOf(frame)
        val headerLens = starts.map { idx ->
            if (idx + 3 < frame.size && frame[idx] == 0.toByte() && frame[idx + 1] == 0.toByte() &&
                frame[idx + 2] == 0.toByte() && frame[idx + 3] == 1.toByte()
            ) 4 else 3
        }
        return starts.indices.map { s ->
            val from = starts[s] + headerLens[s]
            val to = if (s + 1 < starts.size) starts[s + 1] else frame.size
            frame.copyOfRange(from, to).trimTrailingZeros()
        }.filter { it.isNotEmpty() }
    }

    private fun ByteArray.trimTrailingZeros(): ByteArray {
        var end = size
        while (end > 1 && this[end - 1] == 0.toByte()) end--
        return if (end == size) this else copyOf(end)
    }

    fun nalType(nal: ByteArray): Int = if (nal.isEmpty()) 0 else nal[0].toInt() and 0x1F

    fun isKeyframe(frame: ByteArray): Boolean = splitNals(frame).any { nalType(it) == 5 }

    /** HEVC NAL unit type: the 6 bits below the forbidden bit
     *  (32=VPS, 33=SPS, 34=PPS, 16–21=IRAP keyframes, 39/40=SEI). */
    fun hevcNalType(nal: ByteArray): Int =
        if (nal.isEmpty()) 0 else (nal[0].toInt() shr 1) and 0x3F

    fun isKeyframeHevc(frame: ByteArray): Boolean =
        splitNals(frame).any { hevcNalType(it) in 16..21 }

    fun looksAnnexB(data: ByteArray): Boolean =
        data.size > 3 && data[0] == 0.toByte() && data[1] == 0.toByte() &&
            data[2] == 1.toByte() ||
            data.size > 4 && data[0] == 0.toByte() && data[1] == 0.toByte() &&
                data[2] == 0.toByte() && data[3] == 1.toByte()

    /** Splits one extractor sample into bare NAL units. Annex-B samples
     *  split on start codes; AVCC/HVCC samples (the MP4/MKV norm) are
     *  length-prefixed ([lengthSize] bytes per length, 0 = Annex-B). */
    fun nalsFromSample(data: ByteArray, lengthSize: Int): List<ByteArray> {
        if (lengthSize <= 0 || looksAnnexB(data)) return splitNals(data)
        val out = mutableListOf<ByteArray>()
        var off = 0
        while (off + lengthSize <= data.size) {
            var len = 0
            for (b in 0 until lengthSize) len = (len shl 8) or (data[off + b].toInt() and 0xFF)
            off += lengthSize
            if (len <= 0 || off + len > data.size) break
            out.add(data.copyOfRange(off, off + len))
            off += len
        }
        return if (out.isNotEmpty()) out else splitNals(data)
    }

    /** Normalizes one sample to a single Annex-B access unit (4-byte
     *  start codes) — the shape the RTP packetizer consumes. */
    fun toAnnexB(data: ByteArray, lengthSize: Int): ByteArray {
        val nals = nalsFromSample(data, lengthSize)
        if (nals.size == 1 && looksAnnexB(data)) return data
        val out = java.io.ByteArrayOutputStream(data.size + 4 * nals.size)
        for (nal in nals) {
            out.write(byteArrayOf(0, 0, 0, 1))
            out.write(nal)
        }
        return out.toByteArray()
    }

    /** Strips a leading Annex-B start code (3- or 4-byte) from a csd NAL. */
    fun stripStartCode(bytes: ByteArray): ByteArray {
        return when {
            bytes.size > 4 && bytes[0] == 0.toByte() && bytes[1] == 0.toByte() &&
                bytes[2] == 0.toByte() && bytes[3] == 1.toByte() -> bytes.copyOfRange(4, bytes.size)
            bytes.size > 3 && bytes[0] == 0.toByte() && bytes[1] == 0.toByte() &&
                bytes[2] == 1.toByte() -> bytes.copyOfRange(3, bytes.size)
            else -> bytes
        }
    }
}

/**
 * Reads the picked file once through (two MediaExtractors merged by PTS)
 * and hands whole access units to [listener] at presentation speed.
 * Nothing is re-encoded: video frames go out as-is (SPS/PPS are prepended
 * by the server on keyframes), AAC frames lose only their ADTS headers.
 */
class MediaEngine(private val context: Context) {

    data class VideoFormat(
        val codedWidth: Int,
        val codedHeight: Int,
        val fileRotationDegrees: Int,
        /** Stream-presented dims after [applyRotationDegrees] — what the SDP
         *  advertises and what decoders on the far side will draw. */
        val outputWidth: Int,
        val outputHeight: Int,
        /** Clockwise degrees to turn the coded frames by so they present in
         *  the user's chosen family (0 = packet-copy as-is). */
        val applyRotationDegrees: Int,
        val frameRate: Int,
        /** Source track mime (video/avc, video/hevc, video/x-vnd.on2.vp9…). */
        val sourceMime: String,
        /** Mime the RTSP stream carries (packet-copy source, or the
         *  transcode target chosen in settings). */
        val codecMime: String,
        val sps: ByteArray,
        val pps: ByteArray,
        /** HEVC only: the VPS parameter set (null for H.264). */
        val vps: ByteArray? = null,
        /** Sample NAL length-prefix size for packet-copy sources
         *  (0 = samples are already Annex-B). */
        val nalLengthSize: Int = 4,
        /** True when frames can be packet-copied (same-codec, no rotation). */
        val packetCopy: Boolean = true,
    ) {
        val transcode: Boolean get() = !packetCopy
        val isHevc: Boolean get() = codecMime == MediaFormat.MIMETYPE_VIDEO_HEVC
        val displayWidth: Int get() = outputWidth
        val displayHeight: Int get() = outputHeight
        val profileLevelId: String
            get() = if (sps.size >= 4) "%02X%02X%02X".format(sps[1], sps[2], sps[3]) else "640028"
    }

    /** How audio reaches the wire: AAC packet-copy, raw-PCM16 packet-copy
     *  (RTP L16), or decode-to-PCM16 (RTP L16) for everything else. */
    enum class AudioKind { AAC, L16, DECODE_TO_L16 }

    data class AudioFormat(
        val sampleRate: Int,
        val channels: Int,
        /** AudioSpecificConfig bytes (csd-0), for the SDP fmtp line.
         *  Empty unless [kind] is AAC. */
        val config: ByteArray,
        val kind: AudioKind = AudioKind.AAC,
        /** Source track mime, to re-select / decode the track at playback. */
        val sourceMime: String = "audio/mp4a-latm",
    )

    data class StreamFormat(
        val video: VideoFormat,
        val audio: AudioFormat?,
        /** Set when [video]/[audio] describe an FFmpeg-converted cache
         *  file instead of the picked source; playback must open this. */
        val playableUri: Uri? = null,
    )

    interface Listener {
        fun onVideoFrame(frame: ByteArray, ptsUs: Long, isKeyframe: Boolean)
        fun onAudioFrame(frame: ByteArray, ptsUs: Long)
        fun onFinished()
        fun onError(message: String)
    }

    @Volatile var listener: Listener? = null

    @Volatile var isPlaying: Boolean = false
    @Volatile var startOffsetUs: Long = 0L
        private set

    @Volatile private var stopRequested: Boolean = false
    private var playThread: Thread? = null

    private class ExtractorHandle(
        val extractor: MediaExtractor,
        val pfd: ParcelFileDescriptor?,
        val tempFile: File?,
    ) {
        fun close() {
            try { extractor.release() } catch (_: Exception) {}
            try { pfd?.close() } catch (_: Exception) {}
            try { tempFile?.delete() } catch (_: Exception) {}
        }
    }

    /** Opens an extractor on [uri], preferring a direct fd (zero copy),
     *  then the content-uri path, then a cache-file copy as a last resort. */
    private fun openExtractor(uri: Uri): ExtractorHandle {
        val ex = MediaExtractor()
        try {
            val pfd = context.contentResolver.openFileDescriptor(uri, "r")
            if (pfd != null) {
                ex.setDataSource(pfd.fileDescriptor)
                return ExtractorHandle(ex, pfd, null)
            }
        } catch (_: Exception) {
            // fall through to the next strategy
        }
        try {
            ex.setDataSource(context, uri, null)
            return ExtractorHandle(ex, null, null)
        } catch (_: Exception) {
            // fall through to the copy strategy
        }
        val tmp = File(context.cacheDir, "stream_src_${System.currentTimeMillis()}")
        context.contentResolver.openInputStream(uri)?.use { input ->
            tmp.outputStream().use { input.copyTo(it) }
        } ?: throw IllegalArgumentException("Could not open the selected file.")
        ex.setDataSource(tmp.absolutePath)
        return ExtractorHandle(ex, null, tmp)
    }

    companion object {
        /** The rotation plan for presenting coded [codedW]×[codedH] frames
         *  (carrying file rotation [fileRotation]) in [target]'s family. */
        fun rotationPlan(codedW: Int, codedH: Int, fileRotation: Int, target: StreamPrefs.OrientationMode): Triple<Int, Int, Int> {
            val rotation = ((fileRotation % 360) + 360) % 360
            val displayW = if (rotation == 90 || rotation == 270) codedH else codedW
            val displayH = if (rotation == 90 || rotation == 270) codedW else codedH
            val wantsLandscape = target == StreamPrefs.OrientationMode.LANDSCAPE
            val displayIsLandscape = displayW >= displayH
            val apply = if (wantsLandscape == displayIsLandscape) rotation else (rotation + 90) % 360
            val swap = apply == 90 || apply == 270
            return Triple(if (swap) codedH else codedW, if (swap) codedW else codedH, apply)
        }

        fun encoderBitrate(width: Int, height: Int): Int =
            (width.toLong() * height * 4L).coerceIn(1_000_000L, 20_000_000L).toInt()
    }

    /** Reads track formats without playing. Fails with a readable message
     *  for anything the RTSP layer cannot carry (not H.264 video). */
    fun probe(uri: Uri, target: StreamPrefs.OrientationMode): Result<StreamFormat> {
        val first = probeInternal(uri, target)
        if (first.isSuccess) return first
        // MediaCodec could not handle this file (unseen codec, odd size,
        // encoder/decoder refusal…). Convert it once with FFmpeg to a
        // plain H.264/AAC MP4 and probe that instead — the converted
        // file then streams through the packet-copy path.
        val converted = ffmpegConvertToH264(uri, target) ?: return first
        val second = probeInternal(converted, target)
        return if (second.isSuccess) {
            Result.success(second.getOrThrow().copy(playableUri = converted))
        } else {
            second
        }
    }

    private fun probeInternal(uri: Uri, target: StreamPrefs.OrientationMode): Result<StreamFormat> {
        val handle = try {
            openExtractor(uri)
        } catch (e: Exception) {
            return Result.failure(IllegalArgumentException("Could not read this file: ${e.message}"))
        }
        try {
            var videoFound = false
            var codedW = 0
            var codedH = 0
            var fileRotation = 0
            var frameRate = 30
            var fileSps: ByteArray? = null
            var filePps: ByteArray? = null
            var fileVps: ByteArray? = null
            var sourceMime: String? = null
            var vTrack = -1
            var vTrackFormat: MediaFormat? = null
            var audio: AudioFormat? = null
            var decodeAudioFormat: MediaFormat? = null
            for (i in 0 until handle.extractor.trackCount) {
                val format = handle.extractor.getTrackFormat(i)
                val mime = format.getString(MediaFormat.KEY_MIME) ?: continue
                val isHevc = mime == MediaFormat.MIMETYPE_VIDEO_HEVC
                when {
                    mime.startsWith("video/") && !videoFound -> {
                        videoFound = true
                        sourceMime = mime
                        vTrack = i
                        vTrackFormat = MediaFormat(format)
                        codedW = format.getInteger(MediaFormat.KEY_WIDTH)
                        codedH = format.getInteger(MediaFormat.KEY_HEIGHT)
                        fileRotation = if (format.containsKey(MediaFormat.KEY_ROTATION)) {
                            format.getInteger(MediaFormat.KEY_ROTATION)
                        } else 0
                        frameRate = if (format.containsKey(MediaFormat.KEY_FRAME_RATE)) {
                            format.getInteger(MediaFormat.KEY_FRAME_RATE).takeIf { it > 0 } ?: 30
                        } else 30
                        val (v, s, p) = classifyCsd(format, isHevc)
                        fileVps = v
                        fileSps = s
                        filePps = p
                    }
                    mime == "audio/mp4a-latm" && audio == null -> {
                        val config = format.getByteBuffer("csd-0")?.toByteArray()
                        if (config != null && config.isNotEmpty()) {
                            audio = AudioFormat(
                                sampleRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE),
                                channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT, 2),
                                config = config,
                                kind = AudioKind.AAC,
                                sourceMime = mime,
                            )
                        }
                    }
                    mime == "audio/raw" && audio == null &&
                        format.getInteger(MediaFormat.KEY_PCM_ENCODING, -1) ==
                        android.media.AudioFormat.ENCODING_PCM_16BIT -> {
                        audio = AudioFormat(
                            sampleRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE),
                            channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT, 2),
                            config = ByteArray(0),
                            kind = AudioKind.L16,
                            sourceMime = mime,
                        )
                    }
                    mime.startsWith("audio/") && audio == null -> {
                        // MP3/Opus/Vorbis/AC-3/FLAC/… — decode to PCM16 at
                        // playback (verified available just below).
                        audio = AudioFormat(
                            sampleRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE, 48000),
                            channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT, 2),
                            config = ByteArray(0),
                            kind = AudioKind.DECODE_TO_L16,
                            sourceMime = mime,
                        )
                        decodeAudioFormat = MediaFormat(format)
                    }
                }
            }
            if (!videoFound) {
                return Result.failure(
                    IllegalArgumentException(
                        "No video track found in this file. It still plays in the viewer above."
                    )
                )
            }
            if (audio?.kind == AudioKind.DECODE_TO_L16) {
                val df = decodeAudioFormat
                if (df == null || !decoderAvailable(audio!!.sourceMime, df)) audio = null
            }
            val (outW, outH, applyRotation) = rotationPlan(codedW, codedH, fileRotation, target)
            val srcMime = sourceMime ?: MediaFormat.MIMETYPE_VIDEO_AVC
            val srcIsHevc = srcMime == MediaFormat.MIMETYPE_VIDEO_HEVC
            val srcIsAvc = srcMime == MediaFormat.MIMETYPE_VIDEO_AVC
            val pref = StreamPrefs.videoCodec(context)
            // Packet-copy only an unrotated H.264/HEVC source the user
            // accepts; everything else (rotation, VP8/VP9/AV1, a codec the
            // user didn't pick) goes through decode → re-encode.
            val packetCopy = (srcIsHevc || srcIsAvc) && applyRotation == 0 && when (pref) {
                StreamPrefs.VideoCodecPref.AUTO -> true
                StreamPrefs.VideoCodecPref.H264 -> srcIsAvc
                StreamPrefs.VideoCodecPref.HEVC -> srcIsHevc
            }
            val codecMime = when {
                packetCopy -> srcMime
                pref == StreamPrefs.VideoCodecPref.HEVC -> MediaFormat.MIMETYPE_VIDEO_HEVC
                else -> MediaFormat.MIMETYPE_VIDEO_AVC
            }
            var nalLen = 4
            val params: Triple<ByteArray?, ByteArray?, ByteArray?>
            if (packetCopy) {
                val harvest = harvestConfig(handle.extractor, vTrack, srcIsHevc)
                nalLen = harvest.nalLengthSize
                val v = fileVps ?: harvest.vps
                val s = fileSps ?: harvest.sps
                val p = filePps ?: harvest.pps
                val missing = when {
                    srcIsHevc && (v == null || s == null || p == null) -> "VPS/SPS/PPS"
                    !srcIsHevc && (s == null || p == null) -> "SPS/PPS"
                    else -> null
                }
                if (missing != null) {
                    return Result.failure(
                        IllegalArgumentException(
                            "This file carries no $missing — cannot stream it as-is."
                        )
                    )
                }
                params = Triple(v, s, p)
            } else {
                val vf0 = vTrackFormat
                if (vf0 == null || !decoderAvailable(srcMime, vf0)) {
                    return Result.failure(
                        IllegalArgumentException(
                            "This file is $srcMime and needs conversion, but no decoder " +
                                "for it exists on this device. It still plays in the viewer above."
                        )
                    )
                }
                // The SDP must carry THE ENCODER's parameter sets, so
                // configure one exactly as playback will and harvest, then
                // release it.
                params = probeEncoderParams(codecMime, outW, outH, frameRate)
                    ?: return Result.failure(
                        IllegalArgumentException(
                            "This file needs conversion to " +
                                (if (codecMime == MediaFormat.MIMETYPE_VIDEO_HEVC) "HEVC" else "H.264") +
                                ", but the encoder refused ${outW}x$outH."
                        )
                    )
            }
            val video = VideoFormat(
                codedWidth = codedW,
                codedHeight = codedH,
                fileRotationDegrees = fileRotation,
                outputWidth = outW,
                outputHeight = outH,
                applyRotationDegrees = applyRotation,
                frameRate = frameRate,
                sourceMime = srcMime,
                codecMime = codecMime,
                sps = params.second!!,
                pps = params.third!!,
                vps = params.first,
                nalLengthSize = nalLen,
                packetCopy = packetCopy,
            )
            return Result.success(StreamFormat(video, audio))
        } finally {
            handle.close()
        }
    }

    /** Converts [source] to a cache MP4 (H.264 + AAC, yuv420p, even
     *  dimensions ≤1920, orientation matched to [target]) with FFmpeg
     *  and returns its Uri, or null when conversion is not possible. */
    private fun ffmpegConvertToH264(source: Uri, target: StreamPrefs.OrientationMode): Uri? {
        return try {
            context.cacheDir.listFiles()?.filter { it.name.startsWith("ffmpeg_in_") }
                ?.forEach { it.delete() }
            val inFile = File(context.cacheDir, "ffmpeg_in_${System.currentTimeMillis()}")
            context.contentResolver.openInputStream(source)?.use { input ->
                inFile.outputStream().use { input.copyTo(it) }
            } ?: return null
            var codedW = 0
            var codedH = 0
            var fileRot = 0
            val ex = MediaExtractor()
            try {
                ex.setDataSource(inFile.absolutePath)
                for (i in 0 until ex.trackCount) {
                    val f = ex.getTrackFormat(i)
                    val m = f.getString(MediaFormat.KEY_MIME) ?: continue
                    if (m.startsWith("video/")) {
                        codedW = f.getInteger(MediaFormat.KEY_WIDTH)
                        codedH = f.getInteger(MediaFormat.KEY_HEIGHT)
                        fileRot = if (f.containsKey(MediaFormat.KEY_ROTATION)) {
                            f.getInteger(MediaFormat.KEY_ROTATION)
                        } else 0
                        break
                    }
                }
            } catch (_: Exception) {
                // Dims unknown — FFmpeg autorotate + scale still apply.
            } finally {
                ex.release()
            }
            val rot = ((fileRot % 360) + 360) % 360
            val dispW = if (rot == 90 || rot == 270) codedH else codedW
            val dispH = if (rot == 90 || rot == 270) codedW else codedH
            val wantsLandscape = target == StreamPrefs.OrientationMode.LANDSCAPE
            val mismatch = codedW > 0 && codedH > 0 && (dispW >= dispH) != wantsLandscape
            val vf = buildString {
                if (mismatch) append("transpose=1,")
                append("scale='if(gt(iw,ih),min(iw,1920),trunc(min(ih,1920)/2)*2)':")
                append("'if(gt(iw,ih),trunc(min(ih,1920)/2)*2,min(ih,1920))',setsar=1")
            }
            val outFile = File(context.cacheDir, "ffmpeg_out_${System.currentTimeMillis()}.mp4")
            val args = arrayOf(
                "-y", "-i", inFile.absolutePath,
                "-map", "0:v:0", "-map", "0:a:0?",
                "-vf", vf,
                "-c:v", "libx264", "-preset", "veryfast", "-crf", "20",
                "-pix_fmt", "yuv420p",
                "-c:a", "aac", "-b:a", "128k",
                "-movflags", "+faststart",
                outFile.absolutePath,
            )
            val session = FFmpegKit.executeWithArguments(args)
            inFile.delete()
            if (ReturnCode.isSuccess(session.returnCode) && outFile.exists() && outFile.length() > 0) {
                context.cacheDir.listFiles()
                    ?.filter { it.name.startsWith("ffmpeg_out_") && it.absolutePath != outFile.absolutePath }
                    ?.forEach { it.delete() }
                Log.i("MediaEngine", "FFmpeg converted ${source.lastPathSegment} -> ${outFile.name}")
                Uri.fromFile(outFile)
            } else {
                Log.w("MediaEngine", "FFmpeg conversion failed rc=${session.returnCode}")
                outFile.delete()
                null
            }
        } catch (t: Throwable) {
            Log.w("MediaEngine", "FFmpeg unavailable/failed: ${t.message}")
            null
        }
    }

    private data class HarvestedConfig(
        val vps: ByteArray?,
        val sps: ByteArray?,
        val pps: ByteArray?,
        val nalLengthSize: Int,
    )

    /** Pulls VPS/SPS/PPS out of a track format's csd buffers, whatever
     *  shape the extractor stored them in: separate Annex-B buffers
     *  (csd-0/1/2), or one avcC/hvcc configuration record in csd-0. */
    private fun classifyCsd(
        format: MediaFormat,
        isHevc: Boolean,
    ): Triple<ByteArray?, ByteArray?, ByteArray?> {
        var vps: ByteArray? = null
        var sps: ByteArray? = null
        var pps: ByteArray? = null
        fun consider(nal: ByteArray) {
            if (nal.isEmpty()) return
            if (isHevc) {
                when (NalUtil.hevcNalType(nal)) {
                    32 -> if (vps == null) vps = nal
                    33 -> if (sps == null) sps = nal
                    34 -> if (pps == null) pps = nal
                }
            } else {
                when (NalUtil.nalType(nal)) {
                    7 -> if (sps == null) sps = nal
                    8 -> if (pps == null) pps = nal
                }
            }
        }
        for (key in listOf("csd-0", "csd-1", "csd-2")) {
            val buf = format.getByteBuffer(key)?.toByteArray() ?: continue
            if (NalUtil.looksAnnexB(buf)) NalUtil.splitNals(buf).forEach(::consider)
            else consider(NalUtil.stripStartCode(buf))
        }
        if (vps == null && sps == null && pps == null) {
            val csd0 = format.getByteBuffer("csd-0")?.toByteArray()
            if (csd0 != null && csd0.size > 6 && csd0[0] == 1.toByte()) {
                if (isHevc) {
                    // hvcc: 23-byte header, then NAL arrays (type, count, entries).
                    if (csd0.size > 23) {
                        var off = 23
                        val arrays = csd0[22].toInt() and 0x3F
                        var a = 0
                        while (a < arrays && off + 2 < csd0.size) {
                            val type = csd0[off].toInt() and 0x3F
                            val count = ((csd0[off + 1].toInt() and 0xFF) shl 8) or
                                (csd0[off + 2].toInt() and 0xFF)
                            off += 3
                            var n = 0
                            while (n < count && off + 1 < csd0.size) {
                                val len = ((csd0[off].toInt() and 0xFF) shl 8) or
                                    (csd0[off + 1].toInt() and 0xFF)
                                off += 2
                                if (len <= 0 || off + len > csd0.size) break
                                consider(csd0.copyOfRange(off, off + len))
                                off += len
                                n++
                            }
                            a++
                        }
                    }
                } else {
                    // avcC: SPS entries after byte 5, then PPS entries.
                    var off = 6
                    val numSps = csd0[5].toInt() and 0x1F
                    var n = 0
                    while (n < numSps && off + 1 < csd0.size) {
                        val len = ((csd0[off].toInt() and 0xFF) shl 8) or
                            (csd0[off + 1].toInt() and 0xFF)
                        off += 2
                        if (len <= 0 || off + len > csd0.size) break
                        consider(csd0.copyOfRange(off, off + len))
                        off += len
                        n++
                    }
                    if (off < csd0.size) {
                        val numPps = csd0[off].toInt() and 0xFF
                        off++
                        var m = 0
                        while (m < numPps && off + 1 < csd0.size) {
                            val len = ((csd0[off].toInt() and 0xFF) shl 8) or
                                (csd0[off + 1].toInt() and 0xFF)
                            off += 2
                            if (len <= 0 || off + len > csd0.size) break
                            consider(csd0.copyOfRange(off, off + len))
                            off += len
                            m++
                        }
                    }
                }
            }
        }
        return Triple(vps, sps, pps)
    }

    /** Guesses a sample's NAL length-prefix size: Annex-B (0) is detected
     *  directly; avcC/hvcc records carry it explicitly; otherwise the
     *  first size that parses the sample exactly wins. */
    private fun detectLengthSize(sample: ByteArray, isHevc: Boolean, csd0: ByteArray?): Int {
        if (NalUtil.looksAnnexB(sample)) return 0
        if (csd0 != null && csd0.size > 6 && csd0[0] == 1.toByte()) {
            return if (isHevc) {
                if (csd0.size >= 22) (csd0[21].toInt() and 0x03) + 1 else 4
            } else {
                (csd0[4].toInt() and 0x03) + 1
            }
        }
        for (candidate in intArrayOf(4, 2, 1)) {
            var off = 0
            var ok = true
            var count = 0
            while (off < sample.size) {
                if (off + candidate > sample.size) { ok = false; break }
                var len = 0
                for (b in 0 until candidate) {
                    len = (len shl 8) or (sample[off + b].toInt() and 0xFF)
                }
                off += candidate
                if (len <= 0 || off + len > sample.size) { ok = false; break }
                count++
                off += len
            }
            if (ok && count > 0) return candidate
        }
        return 4
    }

    /** Scans the first samples for in-band parameter sets (some
     *  containers carry them there instead of csd) and learns the
     *  sample NAL-length size packet-copy normalization needs. */
    private fun harvestConfig(
        extractor: MediaExtractor,
        track: Int,
        isHevc: Boolean,
    ): HarvestedConfig {
        var vps: ByteArray? = null
        var sps: ByteArray? = null
        var pps: ByteArray? = null
        var lengthSize = 4
        var decided = false
        try {
            extractor.selectTrack(track)
            val buf = ByteBuffer.allocate(4 * 1024 * 1024)
            var read = 0
            while (read < 150) {
                buf.clear()
                val size = extractor.readSampleData(buf, 0)
                if (size < 0) break
                val data = ByteArray(size)
                buf.position(0)
                buf.limit(size)
                buf.get(data)
                if (!decided) {
                    lengthSize = detectLengthSize(data, isHevc, null)
                    decided = true
                }
                for (nal in NalUtil.nalsFromSample(data, lengthSize)) {
                    if (isHevc) {
                        when (NalUtil.hevcNalType(nal)) {
                            32 -> if (vps == null) vps = nal
                            33 -> if (sps == null) sps = nal
                            34 -> if (pps == null) pps = nal
                        }
                    } else {
                        when (NalUtil.nalType(nal)) {
                            7 -> if (sps == null) sps = nal
                            8 -> if (pps == null) pps = nal
                        }
                    }
                }
                extractor.advance()
                read++
                val complete = if (isHevc) vps != null && sps != null && pps != null
                               else sps != null && pps != null
                if (complete) break
            }
        } catch (_: Exception) {
            // csd values (already collected by the caller) remain the fallback.
        }
        return HarvestedConfig(vps, sps, pps, lengthSize)
    }

    /** True when a decoder for [mime] can be configured with [format] on
     *  this device — the gate for transcode/decode-to-PCM paths. */
    private fun decoderAvailable(mime: String, format: MediaFormat): Boolean {
        var codec: MediaCodec? = null
        return try {
            val c = MediaCodec.createDecoderByType(mime)
            codec = c
            c.configure(format, null, null, 0)
            c.start()
            true
        } catch (_: Exception) {
            false
        } finally {
            try { codec?.stop() } catch (_: Exception) {}
            try { codec?.release() } catch (_: Exception) {}
        }
    }

    private fun ByteBuffer.toByteArray(): ByteArray {
        val dup = duplicate()
        val out = ByteArray(dup.remaining())
        dup.get(out)
        return out
    }

    /** Starts (or no-ops while running) the paced playback thread. A fresh
     *  PLAY after EOF restarts from the beginning. */
    fun play(uri: Uri, streamFormat: StreamFormat, startOffsetUs: Long = 0L) {
        this.startOffsetUs = startOffsetUs
        val running = playThread
        android.util.Log.i("MediaEngine", "play isPlaying=" + isPlaying + " stopReq=" + stopRequested + " alive=" + (running?.isAlive) + " uri=" + uri)
        if (isPlaying && !stopRequested && running != null && running.isAlive) {
            android.util.Log.w("MediaEngine", "play ignored: pipeline already running")
            return
        }
        if (running != null && running.isAlive && running !== Thread.currentThread()) {
            running.interrupt()
            try { running.join(700) } catch (_: InterruptedException) {}
        }
        stopRequested = false
        isPlaying = true
        val thread = Thread({ runPlayback(uri, streamFormat) }, "media-playback")
        playThread = thread
        thread.start()
    }

    fun stop() {
        android.util.Log.i("MediaEngine", "stop isPlaying=" + isPlaying)
        stopRequested = true
        isPlaying = false
        playThread?.interrupt()
        playThread = null
    }

    private data class Pending(val data: ByteArray, val ptsUs: Long, val isKeyframe: Boolean)

    /** One-paced-source of audio samples: AAC/PCM16 straight off an
     *  extractor, or decoded-to-PCM16 for MP3/Opus/Vorbis/AC-3/FLAC. */
    private interface AudioSource {
        fun next(): Pending?
        fun close()
    }

    private inner class ExtractorAudioSource(sourceMime: String, offsetUs: Long = 0L) : AudioSource {
        private val handle: ExtractorHandle = openExtractor(currentUriForAudio)
        private val buf = ByteBuffer.allocate(1024 * 1024)

        init {
            val track = selectTrack(handle.extractor, video = false, mime = sourceMime)
            require(track >= 0) { "audio track missing" }
            handle.extractor.selectTrack(track)
            if (offsetUs > 0) handle.extractor.seekTo(offsetUs, android.media.MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
        }

        override fun next(): Pending? {
            buf.clear()
            val size = handle.extractor.readSampleData(buf, 0)
            if (size < 0) return null
            val data = ByteArray(size)
            buf.position(0)
            buf.limit(size)
            buf.get(data)
            val pts = handle.extractor.sampleTime
            handle.extractor.advance()
            return Pending(data, pts, false)
        }

        override fun close() = handle.close()
    }

    private inner class DecodingAudioSource(sourceMime: String, offsetUs: Long = 0L) : AudioSource {
        private val handle: ExtractorHandle = openExtractor(currentUriForAudio)
        private val decoder: MediaCodec
        private var inEos = false
        private var outEos = false
        private var outEncoding = android.media.AudioFormat.ENCODING_PCM_16BIT
        private val info = MediaCodec.BufferInfo()

        init {
            val track = selectTrack(handle.extractor, video = false, mime = sourceMime)
            require(track >= 0) { "audio track missing" }
            val format = handle.extractor.getTrackFormat(track)
            handle.extractor.selectTrack(track)
            if (offsetUs > 0) handle.extractor.seekTo(offsetUs, android.media.MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            val dec = MediaCodec.createDecoderByType(sourceMime)
            dec.configure(format, null, null, 0)
            dec.start()
            decoder = dec
        }

        private fun convertToPcm16(raw: ByteArray): ByteArray {
            if (outEncoding != android.media.AudioFormat.ENCODING_PCM_FLOAT) return raw
            val out = ByteArray(raw.size / 2)
            val bb = ByteBuffer.wrap(raw)
            var o = 0
            while (bb.remaining() >= 4 && o + 1 < out.size) {
                val f = bb.getFloat().coerceIn(-1f, 1f)
                val s = (f * 32767f).toInt().coerceIn(-32768, 32767)
                out[o] = (s and 0xFF).toByte()
                out[o + 1] = ((s shr 8) and 0xFF).toByte()
                o += 2
            }
            return out
        }

        override fun next(): Pending? {
            var guard = 0
            while (guard++ < 400) {
                val outIdx = decoder.dequeueOutputBuffer(info, 0)
                if (outIdx >= 0) {
                    val outBuf = decoder.getOutputBuffer(outIdx)
                    val pts = info.presentationTimeUs
                    val eos = (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                    var result: Pending? = null
                    if (outBuf != null && info.size > 0) {
                        outBuf.position(info.offset)
                        outBuf.limit(info.offset + info.size)
                        val raw = ByteArray(info.size)
                        outBuf.get(raw)
                        result = Pending(convertToPcm16(raw), pts, false)
                    }
                    decoder.releaseOutputBuffer(outIdx, false)
                    if (eos) outEos = true
                    if (result != null) return result
                    if (outEos) return null
                    continue
                }
                if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    outEncoding = decoder.outputFormat.getInteger(
                        MediaFormat.KEY_PCM_ENCODING,
                        android.media.AudioFormat.ENCODING_PCM_16BIT,
                    )
                    continue
                }
                if (outEos) return null
                if (inEos) {
                    try { Thread.sleep(2) } catch (_: InterruptedException) { return null }
                    continue
                }
                val inIdx = decoder.dequeueInputBuffer(5000)
                if (inIdx < 0) continue
                val inBuf = decoder.getInputBuffer(inIdx) ?: continue
                inBuf.clear()
                val size = handle.extractor.readSampleData(inBuf, 0)
                if (size < 0) {
                    decoder.queueInputBuffer(inIdx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                    inEos = true
                    continue
                }
                val pts = handle.extractor.sampleTime
                handle.extractor.advance()
                decoder.queueInputBuffer(inIdx, 0, size, pts, 0)
            }
            return null
        }

        override fun close() {
            try { decoder.stop() } catch (_: Exception) {}
            try { decoder.release() } catch (_: Exception) {}
            handle.close()
        }
    }

    @Volatile private var currentUriForAudio: Uri = Uri.EMPTY

    private fun makeAudioSource(audio: AudioFormat, offsetUs: Long = 0L): AudioSource? = try {
        when (audio.kind) {
            AudioKind.AAC, AudioKind.L16 -> ExtractorAudioSource(audio.sourceMime, offsetUs)
            AudioKind.DECODE_TO_L16 -> DecodingAudioSource(audio.sourceMime, offsetUs)
        }
    } catch (_: Exception) {
        null
    }

    private fun runPlayback(uri: Uri, streamFormat: StreamFormat) {
        var videoHandle: ExtractorHandle? = null
        var audioSource: AudioSource? = null
        try {
            if (streamFormat.video.transcode) {
                runPlaybackTranscode(uri, streamFormat)
                if (!stopRequested) listener?.onFinished()
                return
            }
            // Video extractor
            val vHandle = openExtractor(uri)
            videoHandle = vHandle
            val vTrack = selectTrack(vHandle.extractor, video = true, mime = streamFormat.video.sourceMime)
            if (vTrack < 0) {
                listener?.onError("No video track found in this file.")
                return
            }
            vHandle.extractor.selectTrack(vTrack)
            if (startOffsetUs > 0) vHandle.extractor.seekTo(startOffsetUs, android.media.MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            // Audio: AAC/PCM packet-copy, or decoded-to-PCM16 (MP3/Opus/etc.).
            currentUriForAudio = uri
            audioSource = streamFormat.audio?.let { makeAudioSource(it, startOffsetUs) }

            val vf = streamFormat.video
            val buffer = ByteBuffer.allocate(8 * 1024 * 1024)
            fun readNext(extractor: MediaExtractor): Pending? {
                buffer.clear()
                val size = extractor.readSampleData(buffer, 0)
                if (size < 0) return null
                val data = ByteArray(size)
                buffer.position(0)
                buffer.limit(size)
                buffer.get(data)
                val flags = extractor.sampleFlags
                val pts = extractor.sampleTime
                extractor.advance()
                // Normalize AVCC/HVCC samples to Annex-B for the packetizer.
                val annexb = NalUtil.toAnnexB(data, vf.nalLengthSize)
                // MediaCodec.BUFFER_FLAG_KEY_FRAME == 1 (MediaExtractor has no such constant).
                val key = (flags and android.media.MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0 ||
                    if (vf.isHevc) NalUtil.isKeyframeHevc(annexb) else NalUtil.isKeyframe(annexb)
                return Pending(annexb, pts, key)
            }

            var nextVideo = readNext(vHandle.extractor)
            var nextAudio = audioSource?.next()

            var baseWallNs = 0L
            var basePtsUs = 1L // != 0 so the first sample initializes the clock

            while (!stopRequested && (nextVideo != null || nextAudio != null)) {
                val takeVideo = when {
                    nextVideo == null -> false
                    nextAudio == null -> true
                    else -> nextVideo!!.ptsUs <= nextAudio!!.ptsUs
                }
                val pending = if (takeVideo) nextVideo!! else nextAudio!!
                if (basePtsUs == 1L && pending.ptsUs != 1L) {
                    basePtsUs = pending.ptsUs
                    baseWallNs = System.nanoTime()
                }
                val targetNs = baseWallNs + (pending.ptsUs - basePtsUs) * 1000L
                val sleepNs = targetNs - System.nanoTime()
                if (sleepNs > 0) {
                    try {
                        Thread.sleep(sleepNs / 1_000_000L, (sleepNs % 1_000_000L).toInt())
                    } catch (_: InterruptedException) {
                        if (stopRequested) break
                    }
                }
                if (takeVideo) {
                    listener?.onVideoFrame(pending.data, pending.ptsUs, pending.isKeyframe)
                    nextVideo = readNext(vHandle.extractor)
                } else {
                    listener?.onAudioFrame(pending.data, pending.ptsUs)
                    nextAudio = audioSource?.next()
                }
            }
            if (!stopRequested) {
                listener?.onFinished()
            }
        } catch (e: Exception) {
            if (!stopRequested) {
                listener?.onError("Playback failed: ${e.message}")
            }
        } finally {
            isPlaying = false
            try { videoHandle?.close() } catch (_: Exception) {}
            try { audioSource?.close() } catch (_: Exception) {}
        }
    }

    // ── Transcode path: decode → rotate NV12 → re-encode ──────────────────
    // Used whenever the presented-vs-coded rotation is non-zero (a rotated
    // file, or the user's stream-orientation family differs from the file's).
    // Audio still packet-copies through its own extractor.

    private fun createEncoderFormat(mime: String, width: Int, height: Int, fps: Int): MediaFormat =
        MediaFormat.createVideoFormat(mime, width, height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420SemiPlanar)
            setInteger(MediaFormat.KEY_BIT_RATE, encoderBitrate(width, height))
            setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, width * height * 3 / 2)
            if (mime == MediaFormat.MIMETYPE_VIDEO_HEVC) {
                setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.HEVCProfileMain)
            }
        }

    private fun createDecoder(mime: String, format: MediaFormat): MediaCodec {
        val f = MediaFormat(format).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420SemiPlanar)
        }
        return try {
            MediaCodec.createDecoderByType(mime).apply { configure(f, null, null, 0) }
        } catch (_: Exception) {
            MediaCodec.createDecoderByType(mime).apply { configure(MediaFormat(format), null, null, 0) }
        }
    }

    private fun createEncoder(mime: String, width: Int, height: Int, fps: Int): MediaCodec {
        return try {
            MediaCodec.createEncoderByType(mime).apply {
                configure(createEncoderFormat(mime, width, height, fps), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            }
        } catch (_: Exception) {
            MediaCodec.createEncoderByType(mime).apply {
                val basic = MediaFormat.createVideoFormat(mime, width, height).apply {
                    setInteger(MediaFormat.KEY_BIT_RATE, encoderBitrate(width, height))
                    setInteger(MediaFormat.KEY_FRAME_RATE, fps)
                    setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
                }
                configure(basic, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            }
        }
    }

    private fun probeEncoderParams(mime: String, width: Int, height: Int, fps: Int): Triple<ByteArray?, ByteArray?, ByteArray?>? {
        var encoder: MediaCodec? = null
        return try {
            val enc = createEncoder(mime, width, height, fps)
            encoder = enc
            enc.start()
            val isHevc = mime == MediaFormat.MIMETYPE_VIDEO_HEVC
            // Many hardware encoders only emit their output format (and
            // SPS/PPS) after receiving a real input frame — an empty
            // queue is ignored. Feed filled black NV12 frames until the
            // format is published.
            val lumaSize = width * height
            val black = ByteArray(lumaSize * 3 / 2) { i -> (if (i < lumaSize) 16 else 128).toByte() }
            val info = MediaCodec.BufferInfo()
            var result: Triple<ByteArray?, ByteArray?, ByteArray?>? = null
            var ptsUs = 0L
            val deadline = System.currentTimeMillis() + 6000
            while (result == null && System.currentTimeMillis() < deadline) {
                val inIdx = enc.dequeueInputBuffer(100_000)
                if (inIdx >= 0) {
                    val buf = enc.getInputBuffer(inIdx)
                    if (buf != null) {
                        buf.clear()
                        val n = minOf(black.size, buf.remaining())
                        if (n > 0) buf.put(black, 0, n)
                        enc.queueInputBuffer(inIdx, 0, n, ptsUs, 0)
                        ptsUs += 33_333L
                    }
                }
                val idx = enc.dequeueOutputBuffer(info, 100_000)
                when {
                    idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val t = classifyCsd(enc.outputFormat, isHevc)
                        val ok = if (isHevc) t.first != null && t.second != null && t.third != null
                                 else t.second != null && t.third != null
                        if (ok) result = t
                    }
                    idx >= 0 -> enc.releaseOutputBuffer(idx, false)
                }
            }
            if (result == null) {
                Log.w("MediaEngine", "encoder probe $mime ${width}x$height produced no SPS/PPS")
            }
            result
        } catch (e: Exception) {
            Log.w("MediaEngine", "encoder probe $mime ${width}x$height failed: ${e.message}")
            null
        } finally {
            try { encoder?.stop() } catch (_: Exception) {}
            try { encoder?.release() } catch (_: Exception) {}
        }
    }

    /** Rotates one tight plane clockwise. [unit] = bytes per sample
     *  (1 for luma, 2 for NV12 chroma pairs, which must move as units). */
    private fun rotatePlane(
        src: ByteArray, srcOff: Int, dst: ByteArray, dstOff: Int,
        sw: Int, sh: Int, unit: Int, rotation: Int,
    ) {
        val swap = rotation == 90 || rotation == 270
        val ow = if (swap) sh else sw
        val oh = if (swap) sw else sh
        for (oy in 0 until oh) {
            for (ox in 0 until ow) {
                val sx: Int
                val sy: Int
                when (rotation) {
                    90 -> { sx = oy; sy = sh - 1 - ox }
                    180 -> { sx = sw - 1 - ox; sy = sh - 1 - oy }
                    270 -> { sx = sw - 1 - oy; sy = ox }
                    else -> { sx = ox; sy = oy }
                }
                val sIdx = srcOff + (sy * sw + sx) * unit
                val dIdx = dstOff + (oy * ow + ox) * unit
                dst[dIdx] = src[sIdx]
                if (unit == 2) dst[dIdx + 1] = src[sIdx + 1]
            }
        }
    }

    private fun rotateNv12Tight(src: ByteArray, w: Int, h: Int, rotation: Int): ByteArray {
        val swap = rotation == 90 || rotation == 270
        val ow = if (swap) h else w
        val oh = if (swap) w else h
        val dst = ByteArray(ow * oh * 3 / 2)
        rotatePlane(src, 0, dst, 0, w, h, 1, rotation)
        rotatePlane(src, w * h, dst, ow * oh, w / 2, h / 2, 2, rotation)
        return dst
    }

    /** Decoder output → tight NV12 (handles stride/slice padding and the
     *  planar I420 layout some decoders emit despite the hint). */
    private fun decoderFrameToTightNv12(src: ByteBuffer, format: MediaFormat): ByteArray {
        val w = format.getInteger(MediaFormat.KEY_WIDTH)
        val h = format.getInteger(MediaFormat.KEY_HEIGHT)
        val stride = if (format.containsKey(MediaFormat.KEY_STRIDE)) format.getInteger(MediaFormat.KEY_STRIDE) else w
        val sliceH = if (format.containsKey(MediaFormat.KEY_SLICE_HEIGHT)) format.getInteger(MediaFormat.KEY_SLICE_HEIGHT) else h
        val color = if (format.containsKey(MediaFormat.KEY_COLOR_FORMAT)) {
            format.getInteger(MediaFormat.KEY_COLOR_FORMAT)
        } else MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420SemiPlanar
        val out = ByteArray(w * h * 3 / 2)
        val dup = src.duplicate()
        for (row in 0 until h) {
            dup.position(row * stride)
            dup.get(out, row * w, w)
        }
        val uvOff = stride * sliceH
        if (color == MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Planar) {
            val chromaW = w / 2
            val chromaH = h / 2
            val chromaStride = stride / 2
            val uRow = ByteArray(chromaStride)
            val vRow = ByteArray(chromaStride)
            val vOff = uvOff + chromaStride * (sliceH / 2)
            for (r in 0 until chromaH) {
                dup.position(uvOff + r * chromaStride); dup.get(uRow)
                dup.position(vOff + r * chromaStride); dup.get(vRow)
                val dstRow = w * h + r * w
                for (c in 0 until chromaW) {
                    out[dstRow + c * 2] = uRow[c]
                    out[dstRow + c * 2 + 1] = vRow[c]
                }
            }
        } else {
            for (r in 0 until h / 2) {
                dup.position(uvOff + r * stride)
                dup.get(out, w * h + r * w, w)
            }
        }
        return out
    }

    private fun runPlaybackTranscode(uri: Uri, streamFormat: StreamFormat) {
        val vf = streamFormat.video
        val vHandle = openExtractor(uri)
        var decoder: MediaCodec? = null
        var encoder: MediaCodec? = null
        var audioSource: AudioSource? = null
        try {
            val vTrack = selectTrack(vHandle.extractor, video = true, mime = vf.sourceMime)
            check(vTrack >= 0) { "No video track found in this file." }
            val decFormat = MediaFormat(vHandle.extractor.getTrackFormat(vTrack))
            vHandle.extractor.selectTrack(vTrack)
            if (startOffsetUs > 0) vHandle.extractor.seekTo(startOffsetUs, android.media.MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            val dec = createDecoder(vf.sourceMime, decFormat)
            decoder = dec
            dec.start()
            val enc = createEncoder(vf.codecMime, vf.outputWidth, vf.outputHeight, vf.frameRate)
            encoder = enc
            enc.start()

            currentUriForAudio = uri
            audioSource = streamFormat.audio?.let { makeAudioSource(it, startOffsetUs) }

            val sampleBuffer = ByteBuffer.allocate(8 * 1024 * 1024)
            val aBuffer = ByteBuffer.allocate(1024 * 1024)
            val encodedQueue = ArrayDeque<Pending>()
            var stashData: ByteArray? = null
            var stashPts = 0L
            var decoderInputEos = false
            var decoderOutputEos = false
            var encoderInputEosQueued = false
            var encoderDone = false
            var decOutFormat: MediaFormat = decFormat
            val decInfo = MediaCodec.BufferInfo()
            val encInfo = MediaCodec.BufferInfo()

            fun drainEncoder() {
                while (!encoderDone) {
                    val idx = enc.dequeueOutputBuffer(encInfo, 0)
                    if (idx == MediaCodec.INFO_TRY_AGAIN_LATER || idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        if (idx == MediaCodec.INFO_TRY_AGAIN_LATER) break else continue
                    }
                    if (idx < 0) break
                    val outBuf = enc.getOutputBuffer(idx)
                    if (outBuf != null && encInfo.size > 0) {
                        val bytes = ByteArray(encInfo.size)
                        outBuf.position(encInfo.offset)
                        outBuf.limit(encInfo.offset + encInfo.size)
                        outBuf.get(bytes)
                        val key = (encInfo.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0
                        encodedQueue.add(Pending(bytes, encInfo.presentationTimeUs, key))
                    }
                    enc.releaseOutputBuffer(idx, false)
                    if ((encInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                        encoderDone = true
                        break
                    }
                }
            }

            fun feedDecoderInput(): Boolean {
                if (decoderInputEos) return false
                val inIdx = dec.dequeueInputBuffer(10_000)
                if (inIdx < 0) return false
                val inBuf = dec.getInputBuffer(inIdx) ?: return false
                sampleBuffer.clear()
                val size = vHandle.extractor.readSampleData(sampleBuffer, 0)
                inBuf.clear()
                if (size < 0) {
                    dec.queueInputBuffer(inIdx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                    decoderInputEos = true
                    return true
                }
                if (size > inBuf.capacity()) return false
                sampleBuffer.position(0)
                sampleBuffer.limit(size)
                inBuf.put(sampleBuffer)
                val pts = vHandle.extractor.sampleTime
                vHandle.extractor.advance()
                dec.queueInputBuffer(inIdx, 0, size, pts, 0)
                return true
            }

            fun drainDecoderOnce(): Boolean {
                var progressed = false
                while (stashData == null && !decoderOutputEos) {
                    val idx = dec.dequeueOutputBuffer(decInfo, 0)
                    if (idx == MediaCodec.INFO_TRY_AGAIN_LATER) break
                    if (idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        decOutFormat = dec.outputFormat
                        continue
                    }
                    if (idx < 0) break
                    val outBuf = dec.getOutputBuffer(idx)
                    if ((decInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                        decoderOutputEos = true
                    }
                    if (outBuf != null && decInfo.size > 0) {
                        val cw = decOutFormat.getInteger(MediaFormat.KEY_WIDTH)
                        val ch = decOutFormat.getInteger(MediaFormat.KEY_HEIGHT)
                        val tight = decoderFrameToTightNv12(outBuf, decOutFormat)
                        dec.releaseOutputBuffer(idx, false)
                        stashData = rotateNv12Tight(tight, cw, ch, vf.applyRotationDegrees)
                        stashPts = decInfo.presentationTimeUs
                        progressed = true
                    } else {
                        dec.releaseOutputBuffer(idx, false)
                    }
                }
                return progressed
            }

            fun nextEncoded(): Pending? {
                while (encodedQueue.isEmpty() && !encoderDone && !stopRequested) {
                    var progressed = false
                    if (stashData == null && !decoderOutputEos) {
                        if (feedDecoderInput()) progressed = true
                        if (drainDecoderOnce()) progressed = true
                    }
                    val data = stashData
                    if (data != null) {
                        val ein = enc.dequeueInputBuffer(10_000)
                        if (ein >= 0) {
                            val inBuf = enc.getInputBuffer(ein)
                            if (inBuf != null) {
                                inBuf.clear()
                                val n = minOf(data.size, inBuf.capacity())
                                inBuf.put(data, 0, n)
                                enc.queueInputBuffer(ein, 0, n, stashPts, 0)
                                stashData = null
                                progressed = true
                            }
                        }
                    } else if (decoderOutputEos && !encoderInputEosQueued) {
                        val ein = enc.dequeueInputBuffer(10_000)
                        if (ein >= 0) {
                            enc.queueInputBuffer(ein, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            encoderInputEosQueued = true
                            progressed = true
                        }
                    }
                    drainEncoder()
                    if (!progressed && encodedQueue.isEmpty()) {
                        try {
                            Thread.sleep(5)
                        } catch (_: InterruptedException) {
                            break
                        }
                    }
                }
                return encodedQueue.removeFirstOrNull()
            }

            fun readNextAudio(): Pending? = audioSource?.next()

            var nextVideo = nextEncoded()
            var nextAudio = readNextAudio()
            var baseWallNs = 0L
            var basePtsUs = 1L
            while (!stopRequested && (nextVideo != null || nextAudio != null)) {
                val takeVideo = when {
                    nextVideo == null -> false
                    nextAudio == null -> true
                    else -> nextVideo!!.ptsUs <= nextAudio!!.ptsUs
                }
                val pending = if (takeVideo) nextVideo!! else nextAudio!!
                if (basePtsUs == 1L && pending.ptsUs != 1L) {
                    basePtsUs = pending.ptsUs
                    baseWallNs = System.nanoTime()
                }
                val targetNs = baseWallNs + (pending.ptsUs - basePtsUs) * 1000L
                val sleepNs = targetNs - System.nanoTime()
                if (sleepNs > 0) {
                    try {
                        Thread.sleep(sleepNs / 1_000_000L, (sleepNs % 1_000_000L).toInt())
                    } catch (_: InterruptedException) {
                        if (stopRequested) break
                    }
                }
                if (takeVideo) {
                    listener?.onVideoFrame(pending.data, pending.ptsUs, pending.isKeyframe)
                    nextVideo = nextEncoded()
                } else {
                    listener?.onAudioFrame(pending.data, pending.ptsUs)
                    nextAudio = readNextAudio()
                }
            }
        } finally {
            try { decoder?.stop() } catch (_: Exception) {}
            try { decoder?.release() } catch (_: Exception) {}
            try { encoder?.stop() } catch (_: Exception) {}
            try { encoder?.release() } catch (_: Exception) {}
            try { vHandle.close() } catch (_: Exception) {}
            try { audioSource?.close() } catch (_: Exception) {}
        }
    }

    private fun selectTrack(extractor: MediaExtractor, video: Boolean, mime: String? = null): Int {
        var firstOfKind = -1
        for (i in 0 until extractor.trackCount) {
            val m = extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME) ?: continue
            if (m.startsWith("video/") != video) continue
            if (firstOfKind < 0) firstOfKind = i
            if (mime == null || m == mime) return i
        }
        return if (mime == null) firstOfKind else -1
    }
}

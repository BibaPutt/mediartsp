package app.mediartsp

import android.app.Activity
import android.content.Context
import android.content.pm.ActivityInfo

/**
 * Persistent user settings: RTSP port and the RTSP *stream* orientation.
 *
 * The app's own screens always stay Portrait (see [applyTo]); the
 * Portrait/Landscape choice here is applied to the streamed media only —
 * the server presents every file rotated into the chosen family.
 */
object StreamPrefs {

    enum class OrientationMode(val label: String) {
        PORTRAIT("Always Portrait"),
        LANDSCAPE("Always Landscape"),
    }

    /** Which video codec the RTSP stream carries. AUTO packet-copies the
     *  file's own H.264/HEVC when possible and falls back to an H.264
     *  transcode (rotation, VP8/VP9/AV1 sources) otherwise. */
    enum class VideoCodecPref(val label: String) {
        AUTO("Auto"),
        H264("H.264"),
        HEVC("HEVC (H.265)"),
    }

    const val DEFAULT_PORT = 8554

    private fun prefs(context: Context) =
        context.getSharedPreferences("mediartsp", Context.MODE_PRIVATE)

    fun port(context: Context): Int =
        prefs(context).getInt("rtsp_port", DEFAULT_PORT)

    fun savePort(context: Context, port: Int) {
        prefs(context).edit().putInt("rtsp_port", port).apply()
    }

    fun orientation(context: Context): OrientationMode =
        try {
            OrientationMode.valueOf(
                prefs(context).getString("orientation", OrientationMode.LANDSCAPE.name)
                    ?: OrientationMode.LANDSCAPE.name
            )
        } catch (_: IllegalArgumentException) {
            OrientationMode.LANDSCAPE
        }

    fun saveOrientation(context: Context, mode: OrientationMode) {
        prefs(context).edit().putString("orientation", mode.name).apply()
    }

    fun videoCodec(context: Context): VideoCodecPref =
        try {
            VideoCodecPref.valueOf(
                prefs(context).getString("video_codec", VideoCodecPref.AUTO.name)
                    ?: VideoCodecPref.AUTO.name
            )
        } catch (_: IllegalArgumentException) {
            VideoCodecPref.AUTO
        }

    fun saveVideoCodec(context: Context, pref: VideoCodecPref) {
        prefs(context).edit().putString("video_codec", pref.name).apply()
    }

    fun stopAfterPlayback(context: Context): Boolean =
        prefs(context).getBoolean("stop_after_playback", false)

    fun saveStopAfterPlayback(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean("stop_after_playback", enabled).apply()
    }

    fun lastUri(context: Context): String? =
        prefs(context).getString("last_uri", null)

    fun saveLastUri(context: Context, uri: String) {
        prefs(context).edit().putString("last_uri", uri).apply()
    }

    fun clearLastUri(context: Context) {
        prefs(context).edit().remove("last_uri").apply()
    }

    /** The app layout is permanently Portrait; [orientation] governs only
     *  the orientation of the media sent over RTSP. */
    fun applyTo(activity: Activity) {
        activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
    }
}

package app.mediartsp

import android.app.Application
import app.mediartsp.rtsp.StreamController

/** The stream controller lives here so rotation/recreation of either
 *  activity never tears down a running server. */
class MediaRtspApp : Application() {

    /** Unique per process. Activity saved state is keyed on it so a cold
     *  start after the app was removed from memory never restores the
     *  previously playing media. */
    val processToken: Long = System.nanoTime()

    val controller: StreamController by lazy { StreamController(this) }

    override fun onCreate() {
        super.onCreate()
        // Fresh process: drop converted/temporary media and the last picked
        // URI so the viewer opens empty and the server never auto-starts.
        try {
            cacheDir.listFiles()?.forEach { it.deleteRecursively() }
        } catch (_: Exception) {
        }
        getSharedPreferences("mediartsp", MODE_PRIVATE)
            .edit()
            .remove("last_uri")
            .apply()
    }
}

package app.mediartsp

import android.content.Context
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.OpenableColumns
import android.media.ExifInterface

/** Viewer-facing facts about the picked file. Display dims already account
 *  for container rotation, so they match what the player shows and what the
 *  RTSP stream advertises/emits. */
data class MediaInfo(
    val name: String,
    val isVideo: Boolean,
    val durationMs: Long,
    val width: Int,
    val height: Int,
    val rotationDegrees: Int,
    val mime: String,
) {
    val displayWidth: Int get() = if (rotationDegrees == 90 || rotationDegrees == 270) height else width
    val displayHeight: Int get() = if (rotationDegrees == 90 || rotationDegrees == 270) width else height

    /** Dimensions the RTSP stream will carry under [mode]: the file's display
     *  dims, swapped when the mode's family differs from the file's. */
    fun streamDims(mode: StreamPrefs.OrientationMode): Pair<Int, Int> {
        val wantsLandscape = mode == StreamPrefs.OrientationMode.LANDSCAPE
        val displayIsLandscape = displayWidth >= displayHeight
        return if (wantsLandscape == displayIsLandscape) {
            displayWidth to displayHeight
        } else {
            displayHeight to displayWidth
        }
    }
}

object MediaInfoLoader {

    fun load(context: Context, uri: Uri): MediaInfo? {
        val mime = context.contentResolver.getType(uri) ?: "unknown"
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(context, uri)
            val durationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                ?.toLongOrNull() ?: 0L
            val rotation = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)
                ?.toIntOrNull() ?: exifRotation(context, uri)
            val width = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)
                ?.toIntOrNull()
                ?: retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_IMAGE_WIDTH)?.toIntOrNull()
                ?: 0
            val height = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)
                ?.toIntOrNull()
                ?: retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_IMAGE_HEIGHT)?.toIntOrNull()
                ?: 0
            return MediaInfo(
                name = displayName(context, uri),
                isVideo = mime.startsWith("video/") || durationMs > 0,
                durationMs = durationMs,
                width = width,
                height = height,
                rotationDegrees = rotation,
                mime = mime,
            )
        } catch (_: Exception) {
            return null
        } finally {
            retriever.release()
        }
    }

    fun displayName(context: Context, uri: Uri): String {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0) cursor.getString(idx)?.let { return it }
                }
            }
        return uri.lastPathSegment?.substringAfterLast('/') ?: "media"
    }

    private fun exifRotation(context: Context, uri: Uri): Int {
        return try {
            context.contentResolver.openInputStream(uri)?.use { input ->
                when (ExifInterface(input).getAttributeInt(
                    ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL
                )) {
                    ExifInterface.ORIENTATION_ROTATE_90 -> 90
                    ExifInterface.ORIENTATION_ROTATE_180 -> 180
                    ExifInterface.ORIENTATION_ROTATE_270 -> 270
                    else -> 0
                }
            } ?: 0
        } catch (_: Exception) {
            0
        }
    }

    /** Down-sampled, EXIF-rotated bitmap for the image viewer. */
    fun loadBitmap(context: Context, uri: Uri, maxDimension: Int = 1920): android.graphics.Bitmap? {
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
            var sample = 1
            while (bounds.outWidth / sample > maxDimension || bounds.outHeight / sample > maxDimension) {
                sample *= 2
            }
            val opts = BitmapFactory.Options().apply { inSampleSize = sample }
            val decoded = context.contentResolver.openInputStream(uri)?.use {
                BitmapFactory.decodeStream(it, null, opts)
            } ?: return null
            when (exifRotation(context, uri)) {
                90, 180, 270 -> {
                    val matrix = android.graphics.Matrix().apply { postRotate(exifRotation(context, uri).toFloat()) }
                    android.graphics.Bitmap.createBitmap(decoded, 0, 0, decoded.width, decoded.height, matrix, true)
                        .also { if (it !== decoded) decoded.recycle() }
                }
                else -> decoded
            }
        } catch (_: Exception) {
            null
        }
    }
}

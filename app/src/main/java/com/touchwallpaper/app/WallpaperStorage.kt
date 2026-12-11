package com.touchwallpaper.app

import android.app.WallpaperManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.drawable.BitmapDrawable
import android.media.MediaMetadataRetriever
import android.net.Uri
import java.io.File
import java.io.FileOutputStream

/**
 * Manages persisted wallpaper media files and center-crop bitmap rendering.
 */
object WallpaperStorage {
    private const val VIDEO_FILE_NAME = "wallpaper_video.mp4"
    private const val STATIC_IMAGE_FILE_NAME = "static_wallpaper.jpg"
    private const val PREFS_NAME = "touch_wallpaper_prefs"
    private const val KEY_TRIGGER_MODE = "trigger_mode"

    const val TRIGGER_TWO_FINGER = "two_finger"
    const val TRIGGER_TRIPLE_TAP = "triple_tap"
    const val TRIGGER_DOUBLE_TAP = "double_tap"

    fun getTriggerMode(context: Context): String =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_TRIGGER_MODE, TRIGGER_TWO_FINGER) ?: TRIGGER_TWO_FINGER

    fun setTriggerMode(context: Context, mode: String) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_TRIGGER_MODE, mode)
            .apply()
    }

    fun getVideoFile(context: Context): File =
        File(context.filesDir, VIDEO_FILE_NAME)

    fun getStaticImageFile(context: Context): File =
        File(context.filesDir, STATIC_IMAGE_FILE_NAME)

    fun hasVideo(context: Context): Boolean {
        val file = getVideoFile(context)
        return file.exists() && file.length() > 0L
    }

    fun hasStaticImage(context: Context): Boolean {
        val file = getStaticImageFile(context)
        return file.exists() && file.length() > 0L
    }

    /**
     * Copies the user-selected video URI into internal app storage so playback
     * survives reboots and URI permission changes. Also extracts the first frame
     * as a fallback static wallpaper if none has been chosen yet.
     */
    fun saveVideoFromUri(context: Context, uri: Uri): Boolean {
        val target = getVideoFile(context)
        val temp = File(context.filesDir, "$VIDEO_FILE_NAME.tmp")
        return try {
            context.contentResolver.openInputStream(uri)?.use { input ->
                FileOutputStream(temp).use { output ->
                    input.copyTo(output, bufferSize = 64 * 1024)
                }
            } ?: return false

            if (target.exists()) target.delete()
            if (!temp.renameTo(target)) return false

            if (!hasStaticImage(context)) {
                extractFirstFrameAsStatic(context, target)
            }
            true
        } catch (_: Exception) {
            temp.delete()
            false
        }
    }

    /**
     * Copies the user-selected static wallpaper image into internal app storage.
     */
    fun saveStaticImageFromUri(context: Context, uri: Uri): Boolean {
        val target = getStaticImageFile(context)
        val temp = File(context.filesDir, "$STATIC_IMAGE_FILE_NAME.tmp")
        return try {
            context.contentResolver.openInputStream(uri)?.use { input ->
                FileOutputStream(temp).use { output ->
                    input.copyTo(output, bufferSize = 32 * 1024)
                }
            } ?: return false

            if (target.exists()) target.delete()
            temp.renameTo(target)
        } catch (_: Exception) {
            temp.delete()
            false
        }
    }

    /**
     * Captures the phone's current static system wallpaper into internal storage
     * so it remains visible when the live wallpaper is idle.
     *
     * @throws SecurityException if storage/media read permission has not been granted.
     */
    fun captureSystemWallpaper(context: Context): Boolean {
        return try {
            val wm = WallpaperManager.getInstance(context)
            if (wm.wallpaperInfo != null) {
                // A live wallpaper is already active; do not overwrite the saved static image.
                return false
            }
            val drawable = wm.drawable ?: return false
            val bitmap = if (drawable is BitmapDrawable && drawable.bitmap != null) {
                drawable.bitmap
            } else {
                val w = drawable.intrinsicWidth.coerceAtLeast(1)
                val h = drawable.intrinsicHeight.coerceAtLeast(1)
                val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                val canvas = Canvas(bmp)
                drawable.setBounds(0, 0, w, h)
                drawable.draw(canvas)
                bmp
            }

            val target = getStaticImageFile(context)
            val temp = File(context.filesDir, "$STATIC_IMAGE_FILE_NAME.tmp")
            FileOutputStream(temp).use { out ->
                bitmap.compress(Bitmap.CompressFormat.JPEG, 95, out)
            }
            if (target.exists()) target.delete()
            temp.renameTo(target)
        } catch (se: SecurityException) {
            throw se
        } catch (_: Exception) {
            false
        }
    }

    private fun extractFirstFrameAsStatic(context: Context, videoFile: File) {
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(videoFile.absolutePath)
            val frame = retriever.getFrameAtTime(0L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                ?: return
            FileOutputStream(getStaticImageFile(context)).use { out ->
                frame.compress(Bitmap.CompressFormat.JPEG, 92, out)
            }
            frame.recycle()
        } catch (_: Exception) {
            // Non-fatal: fallback background color will be used if extraction fails.
        } finally {
            try {
                retriever.release()
            } catch (_: Exception) {
            }
        }
    }

    /**
     * Loads the static wallpaper bitmap downsampled to fit the target surface size.
     */
    fun loadStaticBitmap(context: Context, reqWidth: Int, reqHeight: Int): Bitmap? {
        val file = getStaticImageFile(context)
        if (!file.exists() || file.length() == 0L || reqWidth <= 0 || reqHeight <= 0) {
            return null
        }

        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

        val decodeOptions = BitmapFactory.Options().apply {
            inSampleSize = calculateInSampleSize(bounds.outWidth, bounds.outHeight, reqWidth, reqHeight)
        }
        return BitmapFactory.decodeFile(file.absolutePath, decodeOptions)
    }

    /**
     * Draws [bitmap] center-cropped onto [canvas] to fill the phone screen cleanly.
     */
    fun drawCenterCrop(canvas: Canvas, bitmap: Bitmap, paint: Paint) {
        val viewWidth = canvas.width.toFloat()
        val viewHeight = canvas.height.toFloat()
        val bmpWidth = bitmap.width.toFloat()
        val bmpHeight = bitmap.height.toFloat()
        if (viewWidth <= 0f || viewHeight <= 0f || bmpWidth <= 0f || bmpHeight <= 0f) return

        val scale = maxOf(viewWidth / bmpWidth, viewHeight / bmpHeight)
        val dx = (viewWidth - bmpWidth * scale) * 0.5f
        val dy = (viewHeight - bmpHeight * scale) * 0.5f

        val matrix = Matrix().apply {
            setScale(scale, scale)
            postTranslate(dx, dy)
        }
        canvas.drawBitmap(bitmap, matrix, paint)
    }

    private fun calculateInSampleSize(
        rawWidth: Int,
        rawHeight: Int,
        reqWidth: Int,
        reqHeight: Int
    ): Int {
        var inSampleSize = 1
        if (rawHeight > reqHeight || rawWidth > reqWidth) {
            val halfHeight = rawHeight / 2
            val halfWidth = rawWidth / 2
            while ((halfHeight / inSampleSize) >= reqHeight &&
                (halfWidth / inSampleSize) >= reqWidth
            ) {
                inSampleSize *= 2
            }
        }
        return inSampleSize
    }
}

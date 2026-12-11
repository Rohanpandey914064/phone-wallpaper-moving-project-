package com.touchwallpaper.app

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Paint
import android.media.MediaPlayer
import android.service.wallpaper.WallpaperService
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.SurfaceHolder

/**
 * Live wallpaper service that displays the static wallpaper by default,
 * plays the user's video on double-tap or long-press, and automatically
 * returns to the static wallpaper when playback finishes.
 */
class VideoWallpaperService : WallpaperService() {

    override fun onCreateEngine(): Engine = VideoWallpaperEngine()

    private inner class VideoWallpaperEngine : Engine() {

        private val bitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        private var mediaPlayer: MediaPlayer? = null
        private var isPlayingVideo = false
        private var surfaceWidth = 0
        private var surfaceHeight = 0
        private var staticBitmap: Bitmap? = null
        private var loadedStaticTimestamp = -1L

        private val gestureDetector = GestureDetector(
            applicationContext,
            object : GestureDetector.SimpleOnGestureListener() {
                override fun onDoubleTap(e: MotionEvent): Boolean {
                    startVideoPlayback()
                    return true
                }

                override fun onLongPress(e: MotionEvent) {
                    startVideoPlayback()
                }
            }
        )

        override fun onCreate(surfaceHolder: SurfaceHolder) {
            super.onCreate(surfaceHolder)
            setTouchEventsEnabled(true)
        }

        override fun onSurfaceCreated(holder: SurfaceHolder) {
            super.onSurfaceCreated(holder)
            val frame = holder.surfaceFrame
            surfaceWidth = frame.width()
            surfaceHeight = frame.height()
            drawStaticWallpaper()
        }

        override fun onSurfaceChanged(
            holder: SurfaceHolder,
            format: Int,
            width: Int,
            height: Int
        ) {
            super.onSurfaceChanged(holder, format, width, height)
            surfaceWidth = width
            surfaceHeight = height
            if (!isPlayingVideo) {
                reloadStaticBitmapIfNeeded(force = true)
                drawStaticWallpaper()
            }
        }

        override fun onVisibilityChanged(visible: Boolean) {
            super.onVisibilityChanged(visible)
            if (visible) {
                if (!isPlayingVideo) {
                    reloadStaticBitmapIfNeeded(force = false)
                    drawStaticWallpaper()
                }
            } else {
                // Stop video when leaving home screen or locking phone to save battery.
                stopVideoPlayback(drawStatic = false)
            }
        }

        override fun onTouchEvent(event: MotionEvent) {
            gestureDetector.onTouchEvent(event)
            super.onTouchEvent(event)
        }

        override fun onSurfaceDestroyed(holder: SurfaceHolder) {
            stopVideoPlayback(drawStatic = false)
            releaseStaticBitmap()
            super.onSurfaceDestroyed(holder)
        }

        private fun startVideoPlayback() {
            if (isPlayingVideo) return
            val videoFile = WallpaperStorage.getVideoFile(applicationContext)
            if (!videoFile.exists() || videoFile.length() == 0L) return
            val surface = surfaceHolder.surface
            if (surface == null || !surface.isValid) return

            releaseMediaPlayer()
            isPlayingVideo = true

            val player = MediaPlayer()
            mediaPlayer = player
            try {
                player.setSurface(surface)
                player.setDataSource(videoFile.absolutePath)
                player.setVideoScalingMode(MediaPlayer.VIDEO_SCALING_MODE_SCALE_TO_FIT_WITH_CROPPING)
                player.setVolume(0f, 0f)
                player.isLooping = false
                player.setOnPreparedListener { mp ->
                    if (isPlayingVideo) {
                        mp.start()
                    } else {
                        releaseMediaPlayer()
                    }
                }
                player.setOnCompletionListener {
                    stopVideoPlayback(drawStatic = true)
                }
                player.setOnErrorListener { _, _, _ ->
                    stopVideoPlayback(drawStatic = true)
                    true
                }
                player.prepareAsync()
            } catch (_: Exception) {
                stopVideoPlayback(drawStatic = true)
            }
        }

        private fun stopVideoPlayback(drawStatic: Boolean) {
            isPlayingVideo = false
            releaseMediaPlayer()
            if (drawStatic) {
                reloadStaticBitmapIfNeeded(force = false)
                drawStaticWallpaper()
            }
        }

        private fun releaseMediaPlayer() {
            val player = mediaPlayer ?: return
            mediaPlayer = null
            try {
                if (player.isPlaying) {
                    player.stop()
                }
            } catch (_: Exception) {
            }
            try {
                // Detach surface before release so lockCanvas() can reclaim the BufferQueue.
                player.setSurface(null)
                player.release()
            } catch (_: Exception) {
            }
        }

        private fun reloadStaticBitmapIfNeeded(force: Boolean) {
            if (surfaceWidth <= 0 || surfaceHeight <= 0) return
            val file = WallpaperStorage.getStaticImageFile(applicationContext)
            val timestamp = if (file.exists()) file.lastModified() else -1L
            if (!force && timestamp == loadedStaticTimestamp && staticBitmap != null) return

            releaseStaticBitmap()
            staticBitmap = WallpaperStorage.loadStaticBitmap(
                applicationContext,
                surfaceWidth,
                surfaceHeight
            )
            loadedStaticTimestamp = timestamp
        }

        private fun releaseStaticBitmap() {
            staticBitmap?.recycle()
            staticBitmap = null
            loadedStaticTimestamp = -1L
        }

        private fun drawStaticWallpaper() {
            val holder = surfaceHolder
            val surface = holder.surface
            if (surface == null || !surface.isValid) return

            reloadStaticBitmapIfNeeded(force = false)
            var canvas = null as android.graphics.Canvas?
            try {
                canvas = holder.lockCanvas()
                if (canvas != null) {
                    canvas.drawColor(Color.parseColor("#0E1117"))
                    staticBitmap?.let { bmp ->
                        if (!bmp.isRecycled) {
                            WallpaperStorage.drawCenterCrop(canvas, bmp, bitmapPaint)
                        }
                    }
                }
            } catch (_: Exception) {
            } finally {
                if (canvas != null) {
                    try {
                        holder.unlockCanvasAndPost(canvas)
                    } catch (_: Exception) {
                    }
                }
            }
        }
    }
}

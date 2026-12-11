package com.touchwallpaper.app

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Paint
import android.media.MediaPlayer
import android.os.SystemClock
import android.service.wallpaper.WallpaperService
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.ViewConfiguration
import kotlin.math.hypot

/**
 * Live wallpaper service that displays the static wallpaper by default,
 * plays the user's video on a two-finger tap, and automatically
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

        private val touchSlop by lazy {
            ViewConfiguration.get(applicationContext).scaledTouchSlop.toFloat()
        }
        private var twoFingerCandidate = false
        private var twoFingerDownTime = 0L
        private var pointer0Id = MotionEvent.INVALID_POINTER_ID
        private var pointer1Id = MotionEvent.INVALID_POINTER_ID
        private var pointer0StartX = 0f
        private var pointer0StartY = 0f
        private var pointer1StartX = 0f
        private var pointer1StartY = 0f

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
            handleTwoFingerTap(event)
            super.onTouchEvent(event)
        }

        private fun handleTwoFingerTap(event: MotionEvent) {
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    twoFingerCandidate = false
                    pointer0Id = event.getPointerId(0)
                    pointer0StartX = event.getX(0)
                    pointer0StartY = event.getY(0)
                    pointer1Id = MotionEvent.INVALID_POINTER_ID
                }

                MotionEvent.ACTION_POINTER_DOWN -> {
                    if (event.pointerCount == 2) {
                        val idx = event.actionIndex
                        pointer1Id = event.getPointerId(idx)
                        pointer1StartX = event.getX(idx)
                        pointer1StartY = event.getY(idx)
                        twoFingerCandidate = true
                        twoFingerDownTime = SystemClock.uptimeMillis()
                    } else {
                        twoFingerCandidate = false
                    }
                }

                MotionEvent.ACTION_MOVE -> {
                    if (twoFingerCandidate) {
                        if (movedBeyondSlop(event, pointer0Id, pointer0StartX, pointer0StartY) ||
                            movedBeyondSlop(event, pointer1Id, pointer1StartX, pointer1StartY)
                        ) {
                            twoFingerCandidate = false
                        }
                    }
                }

                MotionEvent.ACTION_POINTER_UP -> {
                    if (twoFingerCandidate &&
                        event.pointerCount == 2 &&
                        SystemClock.uptimeMillis() - twoFingerDownTime <= TWO_FINGER_TAP_TIMEOUT_MS
                    ) {
                        twoFingerCandidate = false
                        startVideoPlayback()
                    }
                }

                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    twoFingerCandidate = false
                    pointer0Id = MotionEvent.INVALID_POINTER_ID
                    pointer1Id = MotionEvent.INVALID_POINTER_ID
                }
            }
        }

        private fun movedBeyondSlop(
            event: MotionEvent,
            pointerId: Int,
            startX: Float,
            startY: Float
        ): Boolean {
            if (pointerId == MotionEvent.INVALID_POINTER_ID) return false
            val idx = event.findPointerIndex(pointerId)
            if (idx < 0) return false
            return hypot(event.getX(idx) - startX, event.getY(idx) - startY) > touchSlop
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

    companion object {
        private const val TWO_FINGER_TAP_TIMEOUT_MS = 400L
    }
}

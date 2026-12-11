package com.touchwallpaper.app

import android.app.WallpaperManager
import android.media.MediaPlayer
import android.os.Bundle
import android.os.SystemClock
import android.service.wallpaper.WallpaperService
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.ViewConfiguration
import java.io.FileInputStream
import kotlin.math.hypot

/**
 * Live wallpaper service backed by [WallpaperGLRenderer].
 * Displays the static wallpaper by default, plays the user's video when triggered,
 * and automatically returns to the static wallpaper once playback completes.
 */
class VideoWallpaperService : WallpaperService() {

    override fun onCreateEngine(): Engine = VideoWallpaperEngine()

    private inner class VideoWallpaperEngine : Engine() {

        private var renderer: WallpaperGLRenderer? = null
        private var mediaPlayer: MediaPlayer? = null
        @Volatile private var isPlayingVideo = false

        private val touchSlop by lazy {
            ViewConfiguration.get(applicationContext).scaledTouchSlop.toFloat()
        }

        // Two-finger tap tracking
        private var twoFingerCandidate = false
        private var twoFingerDownTime = 0L
        private var pointer0Id = MotionEvent.INVALID_POINTER_ID
        private var pointer1Id = MotionEvent.INVALID_POINTER_ID
        private var pointer0StartX = 0f
        private var pointer0StartY = 0f
        private var pointer1StartX = 0f
        private var pointer1StartY = 0f

        // Single-finger multi-tap tracking (for Double-Tap / Triple-Tap modes)
        private var singleTapMoved = false
        private var tapCount = 0
        private var lastTapUpTime = 0L
        private var lastRecordedTapTime = 0L

        override fun onCreate(surfaceHolder: SurfaceHolder) {
            super.onCreate(surfaceHolder)
            setTouchEventsEnabled(true)
        }

        override fun onSurfaceCreated(holder: SurfaceHolder) {
            super.onSurfaceCreated(holder)
            val frame = holder.surfaceFrame
            val w = frame.width().coerceAtLeast(1)
            val h = frame.height().coerceAtLeast(1)
            renderer?.stop()
            renderer = WallpaperGLRenderer(applicationContext, holder).also { gl ->
                gl.start(w, h) {
                    // SurfaceTexture is ready; nothing to play until user triggers.
                }
            }
        }

        override fun onSurfaceChanged(
            holder: SurfaceHolder,
            format: Int,
            width: Int,
            height: Int
        ) {
            super.onSurfaceChanged(holder, format, width, height)
            renderer?.resize(width, height)
        }

        override fun onVisibilityChanged(visible: Boolean) {
            super.onVisibilityChanged(visible)
            if (visible) {
                if (!isPlayingVideo) {
                    renderer?.requestStaticRefresh()
                }
            } else {
                stopVideoPlayback()
            }
        }

        override fun onTouchEvent(event: MotionEvent) {
            when (WallpaperStorage.getTriggerMode(applicationContext)) {
                WallpaperStorage.TRIGGER_TWO_FINGER -> handleTwoFingerTap(event)
                WallpaperStorage.TRIGGER_TRIPLE_TAP -> handleMultiTapMotion(event, requiredTaps = 3)
                WallpaperStorage.TRIGGER_DOUBLE_TAP -> handleMultiTapMotion(event, requiredTaps = 2)
            }
            super.onTouchEvent(event)
        }

        override fun onCommand(
            action: String?,
            x: Int,
            y: Int,
            z: Int,
            extras: Bundle?,
            resultRequested: Boolean
        ): Bundle? {
            if (action == WallpaperManager.COMMAND_TAP) {
                when (WallpaperStorage.getTriggerMode(applicationContext)) {
                    WallpaperStorage.TRIGGER_TRIPLE_TAP -> registerSingleTap(requiredTaps = 3)
                    WallpaperStorage.TRIGGER_DOUBLE_TAP -> registerSingleTap(requiredTaps = 2)
                }
            }
            return super.onCommand(action, x, y, z, extras, resultRequested)
        }

        override fun onSurfaceDestroyed(holder: SurfaceHolder) {
            stopVideoPlayback()
            renderer?.stop()
            renderer = null
            super.onSurfaceDestroyed(holder)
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

        private fun handleMultiTapMotion(event: MotionEvent, requiredTaps: Int) {
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    singleTapMoved = false
                    pointer0Id = event.getPointerId(0)
                    pointer0StartX = event.getX(0)
                    pointer0StartY = event.getY(0)
                }

                MotionEvent.ACTION_MOVE -> {
                    if (movedBeyondSlop(event, pointer0Id, pointer0StartX, pointer0StartY)) {
                        singleTapMoved = true
                    }
                }

                MotionEvent.ACTION_UP -> {
                    if (!singleTapMoved) {
                        registerSingleTap(requiredTaps)
                    }
                }
            }
        }

        private fun registerSingleTap(requiredTaps: Int) {
            val now = SystemClock.uptimeMillis()
            // Deduplicate if launcher sends both onTouchEvent and COMMAND_TAP for the same tap.
            if (now - lastRecordedTapTime < TAP_DEDUPE_MS) return
            lastRecordedTapTime = now

            tapCount = if (now - lastTapUpTime <= MULTI_TAP_TIMEOUT_MS) tapCount + 1 else 1
            lastTapUpTime = now

            if (tapCount >= requiredTaps) {
                tapCount = 0
                startVideoPlayback()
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

        private fun startVideoPlayback() {
            if (isPlayingVideo) return
            val gl = renderer ?: return
            val videoSurface = gl.getVideoSurface() ?: return
            if (!videoSurface.isValid) return

            val videoFile = WallpaperStorage.getVideoFile(applicationContext)
            if (!videoFile.exists() || videoFile.length() == 0L) return

            releaseMediaPlayer()
            isPlayingVideo = true

            val player = MediaPlayer()
            mediaPlayer = player
            try {
                player.setSurface(videoSurface)
                FileInputStream(videoFile).use { fis ->
                    player.setDataSource(fis.fd)
                }
                player.setVolume(0f, 0f)
                player.isLooping = false
                player.setOnVideoSizeChangedListener { _, width, height ->
                    gl.setVideoSize(width, height)
                }
                player.setOnPreparedListener { mp ->
                    if (isPlayingVideo) {
                        gl.setVideoMode(true)
                        mp.start()
                    } else {
                        releaseMediaPlayer()
                    }
                }
                player.setOnCompletionListener {
                    stopVideoPlayback()
                }
                player.setOnErrorListener { _, _, _ ->
                    stopVideoPlayback()
                    true
                }
                player.prepareAsync()
            } catch (_: Exception) {
                stopVideoPlayback()
            }
        }

        private fun stopVideoPlayback() {
            isPlayingVideo = false
            renderer?.setVideoMode(false)
            releaseMediaPlayer()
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
                player.setSurface(null)
                player.release()
            } catch (_: Exception) {
            }
        }
    }

    companion object {
        private const val TWO_FINGER_TAP_TIMEOUT_MS = 450L
        private const val MULTI_TAP_TIMEOUT_MS = 450L
        private const val TAP_DEDUPE_MS = 70L
    }
}

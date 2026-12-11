package com.touchwallpaper.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.SurfaceTexture
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.GLUtils
import android.opengl.Matrix
import android.view.Surface
import android.view.SurfaceHolder
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.locks.ReentrantLock
import javax.microedition.khronos.egl.EGL10
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.egl.EGLContext
import javax.microedition.khronos.egl.EGLDisplay
import javax.microedition.khronos.egl.EGLSurface
import kotlin.concurrent.withLock

/**
 * On-demand OpenGL ES 2.0 renderer for [VideoWallpaperService].
 * Renders the static wallpaper texture when idle and switches seamlessly to
 * the [SurfaceTexture] video stream without BufferQueue producer conflicts.
 */
class WallpaperGLRenderer(
    private val context: Context,
    private val surfaceHolder: SurfaceHolder
) {
    private val lock = ReentrantLock()
    private val wakeCondition = lock.newCondition()
    private var renderThread: Thread? = null
    @Volatile private var running = false
    @Volatile private var renderRequested = false
    @Volatile private var frameAvailable = false
    @Volatile private var reloadStaticRequested = false
    @Volatile private var isVideoMode = false

    @Volatile private var surfaceWidth = 1
    @Volatile private var surfaceHeight = 1
    @Volatile private var staticWidth = 0
    @Volatile private var staticHeight = 0
    @Volatile private var videoWidth = 0
    @Volatile private var videoHeight = 0

    private var egl: EGL10? = null
    private var eglDisplay: EGLDisplay = EGL10.EGL_NO_DISPLAY
    private var eglContext: EGLContext = EGL10.EGL_NO_CONTEXT
    private var eglSurface: EGLSurface = EGL10.EGL_NO_SURFACE

    private var staticProgram = 0
    private var videoProgram = 0
    private var staticTextureId = 0
    private var videoTextureId = 0

    private var videoSurfaceTexture: SurfaceTexture? = null
    private var videoSurface: Surface? = null

    private var loadedStaticTimestamp = -1L
    private var onVideoSurfaceReady: ((Surface) -> Unit)? = null

    private val texMatrix = FloatArray(16)
    private val mvpMatrix = FloatArray(16)

    private val quadVertices: FloatBuffer = ByteBuffer
        .allocateDirect(QUAD_DATA.size * 4)
        .order(ByteOrder.nativeOrder())
        .asFloatBuffer()
        .apply {
            put(QUAD_DATA)
            position(0)
        }

    fun start(width: Int, height: Int, onSurfaceReady: (Surface) -> Unit) {
        lock.withLock {
            if (running) return
            surfaceWidth = width.coerceAtLeast(1)
            surfaceHeight = height.coerceAtLeast(1)
            onVideoSurfaceReady = onSurfaceReady
            running = true
            renderRequested = true
            reloadStaticRequested = true
        }
        renderThread = Thread(::runLoop, "WallpaperGLThread").also { it.start() }
    }

    fun resize(width: Int, height: Int) {
        lock.withLock {
            surfaceWidth = width.coerceAtLeast(1)
            surfaceHeight = height.coerceAtLeast(1)
            renderRequested = true
            wakeCondition.signalAll()
        }
    }

    fun setVideoSize(width: Int, height: Int) {
        lock.withLock {
            videoWidth = width.coerceAtLeast(0)
            videoHeight = height.coerceAtLeast(0)
            renderRequested = true
            wakeCondition.signalAll()
        }
    }

    fun setVideoMode(enabled: Boolean) {
        lock.withLock {
            isVideoMode = enabled
            if (!enabled) {
                frameAvailable = false
                reloadStaticRequested = true
            }
            renderRequested = true
            wakeCondition.signalAll()
        }
    }

    fun requestStaticRefresh() {
        lock.withLock {
            reloadStaticRequested = true
            renderRequested = true
            wakeCondition.signalAll()
        }
    }

    fun getVideoSurface(): Surface? = videoSurface

    fun stop() {
        lock.withLock {
            running = false
            wakeCondition.signalAll()
        }
        try {
            renderThread?.join(1500)
        } catch (_: InterruptedException) {
        }
        renderThread = null
    }

    private fun runLoop() {
        if (!initEgl()) {
            running = false
            return
        }
        initGlResources()

        videoSurface?.let { surface ->
            onVideoSurfaceReady?.invoke(surface)
        }

        while (true) {
            var doDraw = false
            var doReloadStatic = false
            var updateVideoTex = false

            lock.withLock {
                while (running && !renderRequested && !frameAvailable && !reloadStaticRequested) {
                    try {
                        wakeCondition.await()
                    } catch (_: InterruptedException) {
                        break
                    }
                }
                if (!running) return@withLock

                doReloadStatic = reloadStaticRequested
                reloadStaticRequested = false

                if (frameAvailable) {
                    frameAvailable = false
                    updateVideoTex = true
                    doDraw = true
                }
                if (renderRequested) {
                    renderRequested = false
                    doDraw = true
                }
            }
            if (!running) break

            if (doReloadStatic) {
                loadStaticTextureIfNeeded()
            }
            if (updateVideoTex) {
                try {
                    videoSurfaceTexture?.updateTexImage()
                    videoSurfaceTexture?.getTransformMatrix(texMatrix)
                } catch (_: Exception) {
                }
            }
            if (doDraw) {
                drawFrame()
                egl?.eglSwapBuffers(eglDisplay, eglSurface)
            }
        }

        releaseGlResources()
        releaseEgl()
    }

    private fun initEgl(): Boolean {
        val eglInstance = EGLContext.getEGL() as EGL10
        egl = eglInstance

        eglDisplay = eglInstance.eglGetDisplay(EGL10.EGL_DEFAULT_DISPLAY)
        if (eglDisplay === EGL10.EGL_NO_DISPLAY) return false

        val version = IntArray(2)
        if (!eglInstance.eglInitialize(eglDisplay, version)) return false

        val configSpec = intArrayOf(
            EGL10.EGL_RENDERABLE_TYPE, EGL_OPENGL_ES2_BIT,
            EGL10.EGL_RED_SIZE, 8,
            EGL10.EGL_GREEN_SIZE, 8,
            EGL10.EGL_BLUE_SIZE, 8,
            EGL10.EGL_ALPHA_SIZE, 8,
            EGL10.EGL_NONE
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val numConfigs = IntArray(1)
        if (!eglInstance.eglChooseConfig(eglDisplay, configSpec, configs, 1, numConfigs) ||
            numConfigs[0] <= 0
        ) {
            return false
        }
        val config = configs[0] ?: return false

        val contextAttrs = intArrayOf(EGL_CONTEXT_CLIENT_VERSION, 2, EGL10.EGL_NONE)
        eglContext = eglInstance.eglCreateContext(eglDisplay, config, EGL10.EGL_NO_CONTEXT, contextAttrs)
        if (eglContext === EGL10.EGL_NO_CONTEXT) return false

        eglSurface = eglInstance.eglCreateWindowSurface(eglDisplay, config, surfaceHolder, null)
        if (eglSurface === EGL10.EGL_NO_SURFACE) return false

        return eglInstance.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)
    }

    private fun initGlResources() {
        staticProgram = createProgram(VERTEX_SHADER, STATIC_FRAGMENT_SHADER)
        videoProgram = createProgram(VERTEX_SHADER, VIDEO_FRAGMENT_SHADER)

        val textures = IntArray(2)
        GLES20.glGenTextures(2, textures, 0)
        staticTextureId = textures[0]
        videoTextureId = textures[1]

        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, staticTextureId)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)

        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, videoTextureId)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)

        Matrix.setIdentityM(texMatrix, 0)
        val st = SurfaceTexture(videoTextureId)
        st.setOnFrameAvailableListener {
            lock.withLock {
                if (isVideoMode) {
                    frameAvailable = true
                    wakeCondition.signalAll()
                }
            }
        }
        videoSurfaceTexture = st
        videoSurface = Surface(st)
    }

    private fun loadStaticTextureIfNeeded() {
        val file = WallpaperStorage.getStaticImageFile(context)
        val timestamp = if (file.exists()) file.lastModified() else -1L
        if (timestamp == loadedStaticTimestamp && staticWidth > 0) return

        val bmp: Bitmap? = WallpaperStorage.loadStaticBitmap(context, surfaceWidth, surfaceHeight)
        if (bmp != null) {
            staticWidth = bmp.width
            staticHeight = bmp.height
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, staticTextureId)
            GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, bmp, 0)
            bmp.recycle()
            loadedStaticTimestamp = timestamp
        } else {
            staticWidth = 0
            staticHeight = 0
            loadedStaticTimestamp = -1L
        }
    }

    private fun drawFrame() {
        GLES20.glViewport(0, 0, surfaceWidth, surfaceHeight)
        GLES20.glClearColor(0.055f, 0.067f, 0.090f, 1.0f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)

        if (isVideoMode && videoWidth > 0 && videoHeight > 0) {
            computeCenterCropMvp(videoWidth, videoHeight)
            drawQuad(
                program = videoProgram,
                textureTarget = GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
                textureId = videoTextureId,
                uTexMat = texMatrix
            )
        } else if (staticWidth > 0 && staticHeight > 0) {
            computeCenterCropMvp(staticWidth, staticHeight)
            Matrix.setIdentityM(texMatrix, 0)
            drawQuad(
                program = staticProgram,
                textureTarget = GLES20.GL_TEXTURE_2D,
                textureId = staticTextureId,
                uTexMat = texMatrix
            )
        }
    }

    private fun computeCenterCropMvp(contentW: Int, contentH: Int) {
        Matrix.setIdentityM(mvpMatrix, 0)
        val viewAspect = surfaceWidth.toFloat() / surfaceHeight.toFloat()
        val contentAspect = contentW.toFloat() / contentH.toFloat()
        if (contentAspect > viewAspect) {
            Matrix.scaleM(mvpMatrix, 0, contentAspect / viewAspect, 1f, 1f)
        } else {
            Matrix.scaleM(mvpMatrix, 0, 1f, viewAspect / contentAspect, 1f)
        }
    }

    private fun drawQuad(
        program: Int,
        textureTarget: Int,
        textureId: Int,
        uTexMat: FloatArray
    ) {
        if (program == 0) return
        GLES20.glUseProgram(program)

        val aPos = GLES20.glGetAttribLocation(program, "aPosition")
        val aTex = GLES20.glGetAttribLocation(program, "aTexCoord")
        val uMvp = GLES20.glGetUniformLocation(program, "uMvpMatrix")
        val uTex = GLES20.glGetUniformLocation(program, "uTexMatrix")
        val uSampler = GLES20.glGetUniformLocation(program, "uTexture")

        quadVertices.position(0)
        GLES20.glEnableVertexAttribArray(aPos)
        GLES20.glVertexAttribPointer(aPos, 2, GLES20.GL_FLOAT, false, 16, quadVertices)

        quadVertices.position(2)
        GLES20.glEnableVertexAttribArray(aTex)
        GLES20.glVertexAttribPointer(aTex, 2, GLES20.GL_FLOAT, false, 16, quadVertices)

        GLES20.glUniformMatrix4fv(uMvp, 1, false, mvpMatrix, 0)
        GLES20.glUniformMatrix4fv(uTex, 1, false, uTexMat, 0)

        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(textureTarget, textureId)
        GLES20.glUniform1i(uSampler, 0)

        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

        GLES20.glDisableVertexAttribArray(aPos)
        GLES20.glDisableVertexAttribArray(aTex)
    }

    private fun createProgram(vsSource: String, fsSource: String): Int {
        val vs = compileShader(GLES20.GL_VERTEX_SHADER, vsSource)
        val fs = compileShader(GLES20.GL_FRAGMENT_SHADER, fsSource)
        if (vs == 0 || fs == 0) return 0
        val program = GLES20.glCreateProgram()
        GLES20.glAttachShader(program, vs)
        GLES20.glAttachShader(program, fs)
        GLES20.glLinkProgram(program)
        GLES20.glDeleteShader(vs)
        GLES20.glDeleteShader(fs)
        return program
    }

    private fun compileShader(type: Int, source: String): Int {
        val shader = GLES20.glCreateShader(type)
        GLES20.glShaderSource(shader, source)
        GLES20.glCompileShader(shader)
        return shader
    }

    private fun releaseGlResources() {
        videoSurface?.release()
        videoSurface = null
        videoSurfaceTexture?.release()
        videoSurfaceTexture = null

        val textures = intArrayOf(staticTextureId, videoTextureId)
        GLES20.glDeleteTextures(2, textures, 0)
        staticTextureId = 0
        videoTextureId = 0

        if (staticProgram != 0) GLES20.glDeleteProgram(staticProgram)
        if (videoProgram != 0) GLES20.glDeleteProgram(videoProgram)
        staticProgram = 0
        videoProgram = 0
    }

    private fun releaseEgl() {
        val eglInstance = egl ?: return
        if (eglDisplay !== EGL10.EGL_NO_DISPLAY) {
            eglInstance.eglMakeCurrent(
                eglDisplay,
                EGL10.EGL_NO_SURFACE,
                EGL10.EGL_NO_SURFACE,
                EGL10.EGL_NO_CONTEXT
            )
            if (eglSurface !== EGL10.EGL_NO_SURFACE) {
                eglInstance.eglDestroySurface(eglDisplay, eglSurface)
            }
            if (eglContext !== EGL10.EGL_NO_CONTEXT) {
                eglInstance.eglDestroyContext(eglDisplay, eglContext)
            }
            eglInstance.eglTerminate(eglDisplay)
        }
        eglDisplay = EGL10.EGL_NO_DISPLAY
        eglContext = EGL10.EGL_NO_CONTEXT
        eglSurface = EGL10.EGL_NO_SURFACE
        egl = null
    }

    companion object {
        private const val EGL_OPENGL_ES2_BIT = 4
        private const val EGL_CONTEXT_CLIENT_VERSION = 0x3098

        // x, y, u, v (triangle strip)
        private val QUAD_DATA = floatArrayOf(
            -1f, -1f, 0f, 1f,
             1f, -1f, 1f, 1f,
            -1f,  1f, 0f, 0f,
             1f,  1f, 1f, 0f
        )

        private const val VERTEX_SHADER = """
            attribute vec2 aPosition;
            attribute vec2 aTexCoord;
            uniform mat4 uMvpMatrix;
            uniform mat4 uTexMatrix;
            varying vec2 vTexCoord;
            void main() {
                gl_Position = uMvpMatrix * vec4(aPosition, 0.0, 1.0);
                vTexCoord = (uTexMatrix * vec4(aTexCoord, 0.0, 1.0)).xy;
            }
        """

        private const val STATIC_FRAGMENT_SHADER = """
            precision mediump float;
            varying vec2 vTexCoord;
            uniform sampler2D uTexture;
            void main() {
                gl_FragColor = texture2D(uTexture, vTexCoord);
            }
        """

        private const val VIDEO_FRAGMENT_SHADER = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            varying vec2 vTexCoord;
            uniform samplerExternalOES uTexture;
            void main() {
                gl_FragColor = texture2D(uTexture, vTexCoord);
            }
        """
    }
}

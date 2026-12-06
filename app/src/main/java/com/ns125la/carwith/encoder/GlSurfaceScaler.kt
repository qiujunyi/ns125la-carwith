package com.ns125la.carwith.encoder

import android.graphics.Bitmap
import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.GLUtils
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.view.Surface
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Pure-GPU SurfaceTexture -> EGLSurface fan-out & supersampling scaler.
 *
 * Allows VirtualDisplay to stay at native phone-grade high DPI (e.g. 400dpi, 960x1840 portrait /
 * 1600x960 landscape) while:
 * 1) Rendering directly onto MainActivity's preview SurfaceView with zero H.264 compression loss.
 * 2) Hardware-downsampling (2x SSAA bilinear) to 800x480 for MediaCodec H.264 dashboard casting.
 */
class GlSurfaceScaler(initialWidth: Int, initialHeight: Int) {

    private val released = AtomicBoolean(false)
    private val glThread = HandlerThread("GlSurfaceScaler").apply { start() }
    private val glHandler = Handler(glThread.looper)

    private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglConfig: EGLConfig? = null
    private var pbufferSurface: EGLSurface = EGL14.EGL_NO_SURFACE

    private var previewEglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var encoderEglSurface: EGLSurface = EGL14.EGL_NO_SURFACE

    private var program = 0
    private var oesTexId = 0
    private var aPositionLoc = -1
    private var aTexCoordLoc = -1
    private var uTexMatrixLoc = -1
    private val stMatrix = FloatArray(16)
    private var hasFrame = false
    @Volatile var portraitPreview = true
    @Volatile var previewCropFraction = 1f
        private set
    var onPreviewCropChanged: ((Float) -> Unit)? = null
    private var inputWidth = initialWidth
    private var inputHeight = initialHeight
    private var lastPreviewProbe = 0L
    private var probeHits = 0
    private var probeMisses = 0
    private fun setPreviewCrop(value: Float) {
        if (kotlin.math.abs(previewCropFraction - value) < 0.01f) return
        previewCropFraction = value
        onPreviewCropChanged?.invoke(value)
    }

    // 2D overlay shader & texture for heads-up notification banners (WeChat / incoming call)
    private var overlayProgram = 0
    private var overlayTexId = 0
    private var overlayPosLoc = -1
    private var overlayTexLoc = -1
    private var overlayActive = false
    private var overlayAspect = 112f / 640f
    private var standbyTexId = 0
    private var standbyActive = false
    private val overlayVertexBuffer: FloatBuffer = createFloatBuffer(FloatArray(8))
    private val overlayTexCoordBuffer: FloatBuffer = createFloatBuffer(
        floatArrayOf(
            0f, 1f,
            1f, 1f,
            0f, 0f,
            1f, 0f
        )
    )
    private val dismissOverlayRunnable = Runnable {
        if (released.get()) return@Runnable
        overlayActive = false
        redrawBothSurfaces()
    }

    /**
     * Low-frequency keepalive redraw (~2fps) when the virtual display image is static
     * (e.g. phone screen locked on a straight road), preventing the dashboard from timing out
     * and reverting to its initial connection screen.
     */
    private val encoderKeepAliveRunnable: Runnable = object : Runnable {
        override fun run() {
            if (released.get() || encoderEglSurface == EGL14.EGL_NO_SURFACE) return
            val nowNs = System.nanoTime()
            val idleNs = nowNs - lastEncoderDrawNs
            val underBackpressure = encoderBackpressureCheck?.invoke() == true
            val canDraw = standbyActive || hasFrame
            if (canDraw && !underBackpressure && idleNs >= KEEPALIVE_IDLE_THRESHOLD_NS) {
                val ptsNs = maxOf(nowNs, lastEncoderPtsNs + 1_000_000L)
                if (drawToEncoderSurface(ptsNs)) {
                    lastEncoderDrawNs = nowNs
                    lastEncoderPtsNs = ptsNs
                } else {
                    destroySurface(encoderEglSurface)
                    encoderEglSurface = EGL14.EGL_NO_SURFACE
                    return
                }
                makePbufferCurrent()
            }
            if (!released.get() && encoderEglSurface != EGL14.EGL_NO_SURFACE) {
                glHandler.postDelayed(this, KEEPALIVE_INTERVAL_MS)
            }
        }
    }

    @Volatile
    private var minEncoderFrameIntervalNs: Long = 1_000_000_000L / 30L
    @Volatile
    private var encoderBottomInsetPx: Int = 0
    private var lastEncoderDrawNs: Long = 0L
    private var lastEncoderPtsNs: Long = 0L

    /**
     * Optional backpressure predicate evaluated before drawing to the H.264 encoder surface.
     * Returning true skips feeding the encoder (without breaking H.264 reference frames or
     * triggering IDR storms) while still refreshing the local phone preview.
     */
    @Volatile
    var encoderBackpressureCheck: (() -> Boolean)? = null

    private var surfaceTexture: SurfaceTexture? = null
    var inputSurface: Surface? = null
        private set

    private val vertexBuffer: FloatBuffer = createFloatBuffer(
        floatArrayOf(
            -1f, -1f,
             1f, -1f,
            -1f,  1f,
             1f,  1f
        )
    )
    private val texCoordBuffer: FloatBuffer = createFloatBuffer(
        floatArrayOf(
            0f, 0f,
            1f, 0f,
            0f, 1f,
            1f, 1f
        )
    )

    init {
        runSyncOnGlThread {
            initEglAndProgram(initialWidth, initialHeight)
        }
    }

    fun updateInputSize(width: Int, height: Int) {
        if (released.get()) return
        runSyncOnGlThread {
            inputWidth = width
            inputHeight = height
            probeHits = 0
            probeMisses = 0
            setPreviewCrop(1f)
            surfaceTexture?.setDefaultBufferSize(width, height)
        }
    }

    fun setTargetEncoderFps(fps: Int) {
        val clamped = fps.coerceIn(10, 60)
        minEncoderFrameIntervalNs = 1_000_000_000L / clamped
    }

    /**
     * Reserves a solid black band at the bottom of the encoded dashboard frame (in encoder pixels)
     * and shifts the mirrored content upward, preventing dashboard bottom overlays (e.g. NWG150
     * speedometer pill) from covering Amap's bottom navigation bar. Preview surface is unaffected.
     */
    fun setEncoderBottomInsetPx(insetPx: Int) {
        val clamped = insetPx.coerceAtLeast(0)
        if (encoderBottomInsetPx == clamped) return
        encoderBottomInsetPx = clamped
        requestRedrawToEncoder()
    }

    /**
     * Immediately redraws the latest frame to the encoder EGLSurface so a newly
     * requested sync/IDR frame is emitted without waiting for UI motion.
     */
    fun requestRedrawToEncoder() {
        if (released.get()) return
        glHandler.post {
            val canDraw = standbyActive || hasFrame
            if (released.get() || !canDraw || encoderEglSurface == EGL14.EGL_NO_SURFACE) return@post
            val nowNs = System.nanoTime()
            val ptsNs = maxOf(nowNs, lastEncoderPtsNs + 1_000_000L)
            if (drawToEncoderSurface(ptsNs)) {
                lastEncoderDrawNs = nowNs
                lastEncoderPtsNs = ptsNs
            } else {
                destroySurface(encoderEglSurface)
                encoderEglSurface = EGL14.EGL_NO_SURFACE
            }
            makePbufferCurrent()
        }
    }

    /**
     * Switches the H.264 encoder output to a static standby bitmap (e.g. after BLE auto-connect
     * before the user taps "Start Cast"), while keeping the local phone preview displaying the
     * live VirtualDisplay untouched. Pass null to immediately resume streaming the VirtualDisplay.
     */
    fun setEncoderStandbyBitmap(bitmap: Bitmap?) {
        if (released.get()) {
            bitmap?.recycle()
            return
        }
        glHandler.post {
            try {
                if (released.get() || eglDisplay == EGL14.EGL_NO_DISPLAY) return@post
                makePbufferCurrent()
                if (bitmap != null) {
                    if (standbyTexId == 0) {
                        val ids = IntArray(1)
                        GLES20.glGenTextures(1, ids, 0)
                        standbyTexId = ids[0]
                    }
                    GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, standbyTexId)
                    GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
                    GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
                    GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
                    GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
                    GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, bitmap, 0)
                    standbyActive = true
                } else {
                    standbyActive = false
                }
                if (encoderEglSurface != EGL14.EGL_NO_SURFACE && (standbyActive || hasFrame)) {
                    val nowNs = System.nanoTime()
                    val ptsNs = maxOf(nowNs, lastEncoderPtsNs + 1_000_000L)
                    if (drawToEncoderSurface(ptsNs)) {
                        lastEncoderDrawNs = nowNs
                        lastEncoderPtsNs = ptsNs
                    } else {
                        destroySurface(encoderEglSurface)
                        encoderEglSurface = EGL14.EGL_NO_SURFACE
                    }
                    makePbufferCurrent()
                }
            } finally {
                runCatching { bitmap?.recycle() }
            }
        }
    }

    /**
     * Displays a crisp notification banner (WeChat / incoming call) at the top of both
     * the dashboard video stream and the local phone preview for [durationMs] milliseconds.
     */
    fun showNotificationBanner(bitmap: Bitmap, durationMs: Long = 5_000L) {
        if (released.get()) {
            bitmap.recycle()
            return
        }
        glHandler.post {
            try {
                if (released.get() || eglDisplay == EGL14.EGL_NO_DISPLAY) return@post
                makePbufferCurrent()
                if (overlayTexId == 0) {
                    val ids = IntArray(1)
                    GLES20.glGenTextures(1, ids, 0)
                    overlayTexId = ids[0]
                }
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, overlayTexId)
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
                GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, bitmap, 0)
                overlayAspect = bitmap.height.toFloat() / bitmap.width.coerceAtLeast(1).toFloat()
                overlayActive = true
                glHandler.removeCallbacks(dismissOverlayRunnable)
                glHandler.postDelayed(dismissOverlayRunnable, durationMs.coerceIn(1_500L, 15_000L))
                redrawBothSurfaces()
            } finally {
                runCatching { bitmap.recycle() }
            }
        }
    }

    private fun redrawBothSurfaces() {
        if (!hasFrame) return
        if (previewEglSurface != EGL14.EGL_NO_SURFACE) {
            if (!drawToSurface(previewEglSurface, presentationTimeNs = -1L)) {
                destroySurface(previewEglSurface)
                previewEglSurface = EGL14.EGL_NO_SURFACE
            }
        }
        if (encoderEglSurface != EGL14.EGL_NO_SURFACE && (standbyActive || hasFrame)) {
            val nowNs = System.nanoTime()
            val ptsNs = maxOf(nowNs, lastEncoderPtsNs + 1_000_000L)
            if (drawToEncoderSurface(ptsNs)) {
                lastEncoderDrawNs = nowNs
                lastEncoderPtsNs = ptsNs
            } else {
                destroySurface(encoderEglSurface)
                encoderEglSurface = EGL14.EGL_NO_SURFACE
            }
        }
        makePbufferCurrent()
    }

    fun setPreviewSurface(surface: Surface?) {
        if (released.get()) return
        runSyncOnGlThread {
            destroySurface(previewEglSurface)
            previewEglSurface = EGL14.EGL_NO_SURFACE
            if (surface != null && surface.isValid) {
                previewEglSurface = createWindowSurface(surface)
                if (hasFrame && previewEglSurface != EGL14.EGL_NO_SURFACE) {
                    drawToSurface(previewEglSurface, presentationTimeNs = -1L)
                    makePbufferCurrent()
                }
            }
        }
    }

    fun setEncoderSurface(surface: Surface?) {
        if (released.get()) return
        runSyncOnGlThread {
            glHandler.removeCallbacks(encoderKeepAliveRunnable)
            destroySurface(encoderEglSurface)
            encoderEglSurface = EGL14.EGL_NO_SURFACE
            if (surface != null && surface.isValid) {
                encoderEglSurface = createWindowSurface(surface)
                if ((standbyActive || hasFrame) && encoderEglSurface != EGL14.EGL_NO_SURFACE) {
                    val nowNs = System.nanoTime()
                    val ts = surfaceTexture?.timestamp ?: nowNs
                    val ptsNs = maxOf(if (!standbyActive && ts > 0L) ts else nowNs, lastEncoderPtsNs + 1_000_000L)
                    if (drawToEncoderSurface(ptsNs)) {
                        lastEncoderDrawNs = nowNs
                        lastEncoderPtsNs = ptsNs
                    }
                    makePbufferCurrent()
                }
                if (encoderEglSurface != EGL14.EGL_NO_SURFACE) {
                    glHandler.postDelayed(encoderKeepAliveRunnable, KEEPALIVE_INTERVAL_MS)
                }
            }
        }
    }

    fun release() {
        if (!released.compareAndSet(false, true)) return
        runSyncOnGlThread {
            runCatching { surfaceTexture?.setOnFrameAvailableListener(null) }
            runCatching { inputSurface?.release() }
            inputSurface = null
            runCatching { surfaceTexture?.release() }
            surfaceTexture = null

            destroySurface(previewEglSurface)
            previewEglSurface = EGL14.EGL_NO_SURFACE
            destroySurface(encoderEglSurface)
            encoderEglSurface = EGL14.EGL_NO_SURFACE

            if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
                glHandler.removeCallbacks(dismissOverlayRunnable)
                glHandler.removeCallbacks(encoderKeepAliveRunnable)
                overlayActive = false
                makePbufferCurrent()
                if (oesTexId != 0) {
                    GLES20.glDeleteTextures(1, intArrayOf(oesTexId), 0)
                    oesTexId = 0
                }
                if (overlayTexId != 0) {
                    GLES20.glDeleteTextures(1, intArrayOf(overlayTexId), 0)
                    overlayTexId = 0
                }
                if (standbyTexId != 0) {
                    GLES20.glDeleteTextures(1, intArrayOf(standbyTexId), 0)
                    standbyTexId = 0
                }
                standbyActive = false
                if (program != 0) {
                    GLES20.glDeleteProgram(program)
                    program = 0
                }
                if (overlayProgram != 0) {
                    GLES20.glDeleteProgram(overlayProgram)
                    overlayProgram = 0
                }
                EGL14.eglMakeCurrent(
                    eglDisplay,
                    EGL14.EGL_NO_SURFACE,
                    EGL14.EGL_NO_SURFACE,
                    EGL14.EGL_NO_CONTEXT
                )
                destroySurface(pbufferSurface)
                pbufferSurface = EGL14.EGL_NO_SURFACE
                if (eglContext != EGL14.EGL_NO_CONTEXT) {
                    EGL14.eglDestroyContext(eglDisplay, eglContext)
                    eglContext = EGL14.EGL_NO_CONTEXT
                }
                EGL14.eglTerminate(eglDisplay)
                eglDisplay = EGL14.EGL_NO_DISPLAY
            }
        }
        glThread.quitSafely()
    }

    private fun initEglAndProgram(width: Int, height: Int) {
        eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        val version = IntArray(2)
        if (!EGL14.eglInitialize(eglDisplay, version, 0, version, 1)) {
            Log.e(TAG, "eglInitialize failed")
            return
        }

        eglConfig = chooseConfig(withRecordable = true) ?: chooseConfig(withRecordable = false)
        val cfg = eglConfig ?: run {
            Log.e(TAG, "eglChooseConfig failed")
            return
        }

        val ctxAttribs = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE)
        eglContext = EGL14.eglCreateContext(eglDisplay, cfg, EGL14.EGL_NO_CONTEXT, ctxAttribs, 0)

        val pbufAttribs = intArrayOf(
            EGL14.EGL_WIDTH, 1,
            EGL14.EGL_HEIGHT, 1,
            EGL14.EGL_NONE
        )
        pbufferSurface = EGL14.eglCreatePbufferSurface(eglDisplay, cfg, pbufAttribs, 0)
        makePbufferCurrent()

        program = buildProgram(VERTEX_SHADER, FRAGMENT_SHADER)
        aPositionLoc = GLES20.glGetAttribLocation(program, "aPosition")
        aTexCoordLoc = GLES20.glGetAttribLocation(program, "aTexCoord")
        uTexMatrixLoc = GLES20.glGetUniformLocation(program, "uTexMatrix")

        overlayProgram = buildProgram(OVERLAY_VERTEX_SHADER, OVERLAY_FRAGMENT_SHADER)
        overlayPosLoc = GLES20.glGetAttribLocation(overlayProgram, "aPosition")
        overlayTexLoc = GLES20.glGetAttribLocation(overlayProgram, "aTexCoord")

        val texIds = IntArray(1)
        GLES20.glGenTextures(1, texIds, 0)
        oesTexId = texIds[0]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTexId)
        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            GLES20.GL_TEXTURE_MIN_FILTER,
            GLES20.GL_LINEAR
        )
        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            GLES20.GL_TEXTURE_MAG_FILTER,
            GLES20.GL_LINEAR
        )
        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            GLES20.GL_TEXTURE_WRAP_S,
            GLES20.GL_CLAMP_TO_EDGE
        )
        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            GLES20.GL_TEXTURE_WRAP_T,
            GLES20.GL_CLAMP_TO_EDGE
        )

        val st = SurfaceTexture(oesTexId).apply {
            setDefaultBufferSize(width, height)
            setOnFrameAvailableListener({ onFrameAvailable() }, glHandler)
        }
        surfaceTexture = st
        inputSurface = Surface(st)
    }

    private fun onFrameAvailable() {
        if (released.get()) return
        val st = surfaceTexture ?: return
        makePbufferCurrent()
        try {
            st.updateTexImage()
            st.getTransformMatrix(stMatrix)
            hasFrame = true
        } catch (t: Throwable) {
            Log.w(TAG, "updateTexImage failed", t)
            return
        }

        val ts = st.timestamp
        if (previewEglSurface != EGL14.EGL_NO_SURFACE) {
            if (!drawToSurface(previewEglSurface, presentationTimeNs = -1L)) {
                destroySurface(previewEglSurface)
                previewEglSurface = EGL14.EGL_NO_SURFACE
            }
        }
        if (!standbyActive && encoderEglSurface != EGL14.EGL_NO_SURFACE) {
            val nowNs = System.nanoTime()
            val elapsedNs = nowNs - lastEncoderDrawNs
            val underBackpressure = encoderBackpressureCheck?.invoke() == true
            // Allow 2ms jitter tolerance so target-fps content isn't accidentally skipped;
            // skip pre-encode when dashboard pull queue is backed up to avoid H.264 IDR storms.
            if (!underBackpressure && (lastEncoderDrawNs == 0L || elapsedNs >= minEncoderFrameIntervalNs - 2_000_000L)) {
                val ptsNs = maxOf(if (ts > 0L) ts else nowNs, lastEncoderPtsNs + 1_000_000L)
                if (drawToSurface(encoderEglSurface, presentationTimeNs = ptsNs)) {
                    lastEncoderDrawNs = nowNs
                    lastEncoderPtsNs = ptsNs
                } else {
                    destroySurface(encoderEglSurface)
                    encoderEglSurface = EGL14.EGL_NO_SURFACE
                }
            }
        }
        makePbufferCurrent()
    }

    private fun drawToEncoderSurface(presentationTimeNs: Long): Boolean {
        return if (standbyActive && standbyTexId != 0 && overlayProgram != 0) {
            drawStandbyToSurface(encoderEglSurface, presentationTimeNs)
        } else {
            drawToSurface(encoderEglSurface, presentationTimeNs)
        }
    }

    private fun drawStandbyToSurface(target: EGLSurface, presentationTimeNs: Long): Boolean {
        if (!EGL14.eglMakeCurrent(eglDisplay, target, target, eglContext)) {
            return false
        }
        val dims = IntArray(2)
        EGL14.eglQuerySurface(eglDisplay, target, EGL14.EGL_WIDTH, dims, 0)
        EGL14.eglQuerySurface(eglDisplay, target, EGL14.EGL_HEIGHT, dims, 1)
        val w = dims[0]
        val h = dims[1]
        if (w <= 0 || h <= 0) return true

        GLES20.glViewport(0, 0, w, h)
        GLES20.glUseProgram(overlayProgram)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, standbyTexId)

        GLES20.glEnableVertexAttribArray(overlayPosLoc)
        GLES20.glVertexAttribPointer(overlayPosLoc, 2, GLES20.GL_FLOAT, false, 0, vertexBuffer)

        GLES20.glEnableVertexAttribArray(overlayTexLoc)
        GLES20.glVertexAttribPointer(overlayTexLoc, 2, GLES20.GL_FLOAT, false, 0, overlayTexCoordBuffer)

        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

        GLES20.glDisableVertexAttribArray(overlayPosLoc)
        GLES20.glDisableVertexAttribArray(overlayTexLoc)

        if (overlayActive && overlayTexId != 0 && overlayProgram != 0) {
            drawOverlayBanner(w, h)
        }

        if (presentationTimeNs > 0L) {
            EGLExt.eglPresentationTimeANDROID(eglDisplay, target, presentationTimeNs)
        }
        return EGL14.eglSwapBuffers(eglDisplay, target)
    }

    private fun drawToSurface(target: EGLSurface, presentationTimeNs: Long): Boolean {
        if (!EGL14.eglMakeCurrent(eglDisplay, target, target, eglContext)) {
            return false
        }
        val dims = IntArray(2)
        EGL14.eglQuerySurface(eglDisplay, target, EGL14.EGL_WIDTH, dims, 0)
        EGL14.eglQuerySurface(eglDisplay, target, EGL14.EGL_HEIGHT, dims, 1)
        val w = dims[0]
        val h = dims[1]
        if (w <= 0 || h <= 0) return true

        val bottomInset = if (target === encoderEglSurface) {
            encoderBottomInsetPx.coerceIn(0, h / 2)
        } else {
            0
        }
        val contentH = (h - bottomInset).coerceAtLeast(1)

        if (bottomInset > 0) {
            GLES20.glViewport(0, 0, w, h)
            GLES20.glClearColor(0f, 0f, 0f, 1f)
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        }

        // OpenGL origin is bottom-left: y = bottomInset shifts content upward above the black band.
        val isPreview = target === previewEglSurface
        val canCrop = isPreview && portraitPreview && inputWidth > inputHeight
        val now = android.os.SystemClock.elapsedRealtime()
        val probe = canCrop && now - lastPreviewProbe >= 1000L
        if (isPreview && !canCrop) setPreviewCrop(1f)
        fun previewViewport() {
            val expanded = (w / previewCropFraction).toInt().coerceAtLeast(w)
            GLES20.glViewport((w - expanded) / 2, 0, expanded, h)
        }
        if (canCrop && !probe) previewViewport()
        else GLES20.glViewport(0, bottomInset, w, contentH)
        GLES20.glUseProgram(program)

        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTexId)
        GLES20.glUniformMatrix4fv(uTexMatrixLoc, 1, false, stMatrix, 0)

        GLES20.glEnableVertexAttribArray(aPositionLoc)
        GLES20.glVertexAttribPointer(aPositionLoc, 2, GLES20.GL_FLOAT, false, 0, vertexBuffer)

        GLES20.glEnableVertexAttribArray(aTexCoordLoc)
        GLES20.glVertexAttribPointer(aTexCoordLoc, 2, GLES20.GL_FLOAT, false, 0, texCoordBuffer)

        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        if (probe) {
            lastPreviewProbe = now
            // Detect the portrait compatibility bars from the full, unscaled frame.
            // Probe before swapping, so the temporary full-frame draw is never visible.
            val row = ByteBuffer.allocateDirect(w * 4)
            var darkSides = true
            var litCenter = false
            for (y in intArrayOf(h / 4, h / 2, h * 3 / 4)) {
                row.clear()
                GLES20.glReadPixels(0, y.coerceIn(0, h - 1), w, 1, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, row)
                fun dark(x: Float): Boolean {
                    val i = ((w - 1) * x).toInt() * 4
                    return (0..2).all { (row.get(i + it).toInt() and 255) < 12 }
                }
                darkSides = darkSides && listOf(0.10f, 0.25f, 0.35f, 0.65f, 0.75f, 0.90f).all { dark(it) }
                litCenter = litCenter || !dark(0.5f) || !dark(0.45f) || !dark(0.55f)
            }
            if (darkSides && litCenter) {
                probeHits++
                probeMisses = 0
                if (probeHits >= 2) setPreviewCrop((inputHeight * 0.5f / inputWidth).coerceIn(0.2f, 0.6f))
            } else {
                probeHits = 0
                probeMisses++
                if (probeMisses >= 2) setPreviewCrop(1f)
            }
            if (previewCropFraction < 1f) {
                previewViewport()
                GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
            }
        }

        GLES20.glDisableVertexAttribArray(aPositionLoc)
        GLES20.glDisableVertexAttribArray(aTexCoordLoc)

        if (overlayActive && overlayTexId != 0 && overlayProgram != 0) {
            drawOverlayBanner(w, contentH)
        }

        if (presentationTimeNs > 0L) {
            EGLExt.eglPresentationTimeANDROID(eglDisplay, target, presentationTimeNs)
        }
        return EGL14.eglSwapBuffers(eglDisplay, target)
    }

    private fun drawOverlayBanner(surfaceW: Int, surfaceH: Int) {
        // Width = 80% of screen width (or 90% in portrait), aspect-locked, centered near top
        val widthFrac = if (surfaceW >= surfaceH) 0.78f else 0.90f
        val bannerPxW = surfaceW * widthFrac
        val bannerPxH = (bannerPxW * overlayAspect).coerceAtMost(surfaceH * 0.28f)

        val ndcHalfW = bannerPxW / surfaceW.toFloat()
        val topMarginNdc = 0.06f
        val topY = 1.0f - topMarginNdc
        val bottomY = topY - (2.0f * bannerPxH / surfaceH.toFloat())

        overlayVertexBuffer.position(0)
        overlayVertexBuffer.put(-ndcHalfW)
        overlayVertexBuffer.put(bottomY)
        overlayVertexBuffer.put(ndcHalfW)
        overlayVertexBuffer.put(bottomY)
        overlayVertexBuffer.put(-ndcHalfW)
        overlayVertexBuffer.put(topY)
        overlayVertexBuffer.put(ndcHalfW)
        overlayVertexBuffer.put(topY)
        overlayVertexBuffer.position(0)

        GLES20.glEnable(GLES20.GL_BLEND)
        GLES20.glBlendFunc(GLES20.GL_SRC_ALPHA, GLES20.GL_ONE_MINUS_SRC_ALPHA)

        GLES20.glUseProgram(overlayProgram)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, overlayTexId)

        GLES20.glEnableVertexAttribArray(overlayPosLoc)
        GLES20.glVertexAttribPointer(overlayPosLoc, 2, GLES20.GL_FLOAT, false, 0, overlayVertexBuffer)

        GLES20.glEnableVertexAttribArray(overlayTexLoc)
        GLES20.glVertexAttribPointer(overlayTexLoc, 2, GLES20.GL_FLOAT, false, 0, overlayTexCoordBuffer)

        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

        GLES20.glDisableVertexAttribArray(overlayPosLoc)
        GLES20.glDisableVertexAttribArray(overlayTexLoc)
        GLES20.glDisable(GLES20.GL_BLEND)
    }

    private fun chooseConfig(withRecordable: Boolean): EGLConfig? {
        val attribs = if (withRecordable) {
            intArrayOf(
                EGL14.EGL_RED_SIZE, 8,
                EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                EGL_RECORDABLE_ANDROID, 1,
                EGL14.EGL_NONE
            )
        } else {
            intArrayOf(
                EGL14.EGL_RED_SIZE, 8,
                EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                EGL14.EGL_NONE
            )
        }
        val configs = arrayOfNulls<EGLConfig>(1)
        val numConfigs = IntArray(1)
        if (!EGL14.eglChooseConfig(eglDisplay, attribs, 0, configs, 0, 1, numConfigs, 0) ||
            numConfigs[0] <= 0
        ) {
            return null
        }
        return configs[0]
    }

    private fun createWindowSurface(surface: Surface): EGLSurface {
        val cfg = eglConfig ?: return EGL14.EGL_NO_SURFACE
        if (eglDisplay == EGL14.EGL_NO_DISPLAY) return EGL14.EGL_NO_SURFACE
        return try {
            val attribs = intArrayOf(EGL14.EGL_NONE)
            EGL14.eglCreateWindowSurface(eglDisplay, cfg, surface, attribs, 0)
        } catch (t: Throwable) {
            Log.w(TAG, "eglCreateWindowSurface failed", t)
            EGL14.EGL_NO_SURFACE
        }
    }

    private fun destroySurface(surface: EGLSurface) {
        if (surface != EGL14.EGL_NO_SURFACE && eglDisplay != EGL14.EGL_NO_DISPLAY) {
            makePbufferCurrent()
            EGL14.eglDestroySurface(eglDisplay, surface)
        }
    }

    private fun makePbufferCurrent() {
        if (eglDisplay != EGL14.EGL_NO_DISPLAY &&
            pbufferSurface != EGL14.EGL_NO_SURFACE &&
            eglContext != EGL14.EGL_NO_CONTEXT
        ) {
            EGL14.eglMakeCurrent(eglDisplay, pbufferSurface, pbufferSurface, eglContext)
        }
    }

    private fun runSyncOnGlThread(block: () -> Unit) {
        if (Thread.currentThread() === glThread) {
            block()
            return
        }
        val latch = CountDownLatch(1)
        val posted = glHandler.post {
            try {
                block()
            } catch (t: Throwable) {
                Log.e(TAG, "GL thread task error", t)
            } finally {
                latch.countDown()
            }
        }
        if (posted) {
            runCatching { latch.await(2, TimeUnit.SECONDS) }
        }
    }

    private fun buildProgram(vsSrc: String, fsSrc: String): Int {
        val vs = compileShader(GLES20.GL_VERTEX_SHADER, vsSrc)
        val fs = compileShader(GLES20.GL_FRAGMENT_SHADER, fsSrc)
        val prog = GLES20.glCreateProgram()
        GLES20.glAttachShader(prog, vs)
        GLES20.glAttachShader(prog, fs)
        GLES20.glLinkProgram(prog)
        GLES20.glDeleteShader(vs)
        GLES20.glDeleteShader(fs)
        return prog
    }

    private fun compileShader(type: Int, src: String): Int {
        val shader = GLES20.glCreateShader(type)
        GLES20.glShaderSource(shader, src)
        GLES20.glCompileShader(shader)
        return shader
    }

    private fun createFloatBuffer(data: FloatArray): FloatBuffer {
        return ByteBuffer.allocateDirect(data.size * 4)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()
            .apply {
                put(data)
                position(0)
            }
    }

    companion object {
        private const val TAG = "GlSurfaceScaler"
        private const val EGL_RECORDABLE_ANDROID = 0x3142
        private const val KEEPALIVE_INTERVAL_MS = 500L
        private const val KEEPALIVE_IDLE_THRESHOLD_NS = 450_000_000L

        private const val VERTEX_SHADER = """
            attribute vec4 aPosition;
            attribute vec4 aTexCoord;
            uniform mat4 uTexMatrix;
            varying vec2 vTexCoord;
            void main() {
                gl_Position = aPosition;
                vTexCoord = (uTexMatrix * aTexCoord).xy;
            }
        """

        private const val FRAGMENT_SHADER = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            varying vec2 vTexCoord;
            uniform samplerExternalOES sTexture;
            void main() {
                gl_FragColor = texture2D(sTexture, vTexCoord);
            }
        """

        private const val OVERLAY_VERTEX_SHADER = """
            attribute vec4 aPosition;
            attribute vec2 aTexCoord;
            varying vec2 vTexCoord;
            void main() {
                gl_Position = aPosition;
                vTexCoord = aTexCoord;
            }
        """

        private const val OVERLAY_FRAGMENT_SHADER = """
            precision mediump float;
            varying vec2 vTexCoord;
            uniform sampler2D sTexture;
            void main() {
                gl_FragColor = texture2D(sTexture, vTexCoord);
            }
        """
    }
}

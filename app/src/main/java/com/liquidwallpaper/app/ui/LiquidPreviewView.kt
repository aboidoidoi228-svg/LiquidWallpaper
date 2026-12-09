package com.liquidwallpaper.app.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.PixelFormat
import android.opengl.GLSurfaceView
import android.os.Handler
import android.os.HandlerThread
import android.util.AttributeSet
import android.view.MotionEvent
import com.liquidwallpaper.app.data.LiquidParams
import com.liquidwallpaper.app.data.LiquidStorage
import com.liquidwallpaper.app.engine.LiquidGlRenderer
import com.liquidwallpaper.app.engine.LiquidPhysicsEngine
import com.liquidwallpaper.app.engine.LiquidSensorController
import java.util.concurrent.Executors
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10

/**
 * Interactive studio preview: GLES 3.0 renderer + physics + mask painting.
 */
class LiquidPreviewView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : GLSurfaceView(context, attrs) {

    enum class Mode { PREVIEW, MASK_EDIT }

    interface Listener {
        fun onMaskEdited()
        fun onHistoryChanged(canUndo: Boolean, canRedo: Boolean)
        fun onBrushCursor(x: Float, y: Float, radiusPx: Float, visible: Boolean, erase: Boolean)
        fun onRegionsUpdated(regions: List<LiquidPhysicsEngine.RegionInfo>)
    }

    private val storage = LiquidStorage(context.applicationContext)
    private val physics = LiquidPhysicsEngine()
    private val renderer = LiquidGlRenderer()
    private val maskController = MaskBrushController(
        Bitmap.createBitmap(
            LiquidStorage.MASK_RESOLUTION,
            LiquidStorage.MASK_RESOLUTION,
            Bitmap.Config.ARGB_8888
        ).apply { eraseColor(Color.WHITE) }
    )
    private val publishBitmap = Bitmap.createBitmap(
        LiquidStorage.MASK_RESOLUTION,
        LiquidStorage.MASK_RESOLUTION,
        Bitmap.Config.ARGB_8888
    )
    private val publishCanvas = Canvas(publishBitmap)
    private val loader = Executors.newSingleThreadExecutor()
    private val sensorLock = Any()
    private val sensorThread = HandlerThread("PreviewSensorThread").apply { start() }
    private val sensorHandler = Handler(sensorThread.looper)

    private val sensorController = LiquidSensorController(
        context.applicationContext,
        sensorHandler,
        { ax, ay, tiltX, tiltY ->
            synchronized(sensorLock) {
                sensorAx = ax
                sensorAy = ay
                sensorTiltX = tiltX
                sensorTiltY = tiltY
                sensorDirty = true
            }
        },
        { requestWake() }
    )

    @Volatile
    private var params: LiquidParams = storage.loadParams()

    @Volatile
    private var mode = Mode.PREVIEW
    private var erasing = false
    private var brushSizeNorm = 0.055f
    private var feather = 0.6f
    @Volatile
    private var overlayVisible = true
    @Volatile
    private var renderingResumed = true
    @Volatile
    private var isSleeping = false
    private var sensorsStarted = false
    private var lastFrameNanos = 0L

    @Volatile
    private var maskTextureDirty = true

    @Volatile
    private var maskPhysicsDirty = true

    @Volatile
    private var sensorDirty = false

    private var sensorAx = 0f
    private var sensorAy = 0f
    private var sensorTiltX = 0f
    private var sensorTiltY = 0f

    private var lastTouchX = 0f
    private var lastTouchY = 0f
    private var touching = false

    @Volatile
    private var listener: Listener? = null

    init {
        setEGLContextClientVersion(3)
        setEGLConfigChooser(8, 8, 8, 0, 0, 0)
        preserveEGLContextOnPause = true
        holder.setFormat(PixelFormat.OPAQUE)
        isClickable = true
        isFocusable = true

        maskController.copyInto(publishBitmap, publishCanvas)
        renderer.setPhysicsEngine(physics)
        renderer.setParams(params)
        renderer.setMaskBitmap(publishBitmap)
        setRenderer(PreviewRenderer())
        renderMode = RENDERMODE_CONTINUOUSLY
        isSleeping = false
        loadInitialAssetsAsync()
    }

    fun setListener(newListener: Listener?) {
        listener = newListener
    }

    // --------------------------------------------------------------- controls

    fun applyParams(newParams: LiquidParams) {
        params = newParams
        renderer.setParams(newParams)
        if (!newParams.autoSleep) physics.wake()
        requestWake()
    }

    fun reloadWallpaper() {
        loadWallpaperAsync()
    }

    fun setMode(newMode: Mode) {
        if (mode == Mode.MASK_EDIT && newMode != Mode.MASK_EDIT) {
            maskController.endStroke()
        }
        mode = newMode
        if (newMode == Mode.PREVIEW) {
            touching = false
            listener?.onBrushCursor(0f, 0f, 0f, false, erasing)
        }
        updateOverlay()
        requestWake()
    }

    fun setErasing(erase: Boolean) {
        erasing = erase
    }

    fun setBrushSize(sizeNorm: Float) {
        brushSizeNorm = sizeNorm.coerceIn(0.005f, 0.3f)
    }

    fun setFeather(newFeather: Float) {
        feather = newFeather.coerceIn(0f, 1f)
    }

    fun setMaskOverlayVisible(visible: Boolean) {
        overlayVisible = visible
        updateOverlay()
        requestWake()
    }

    fun isErasing(): Boolean = erasing

    fun undo() {
        if (maskController.undo()) {
            publishMask()
            notifyHistory()
        }
    }

    fun redo() {
        if (maskController.redo()) {
            publishMask()
            notifyHistory()
        }
    }

    fun fillAll() {
        maskController.fillAll()
        publishMask()
        notifyHistory()
    }

    fun clearAll() {
        maskController.clearAll()
        publishMask()
        notifyHistory()
    }

    fun canUndo(): Boolean = maskController.canUndo()

    fun canRedo(): Boolean = maskController.canRedo()

    fun snapshotMask(): Bitmap? = runCatching { maskController.copyMask() }.getOrNull()

    fun getRegionInfos(): List<LiquidPhysicsEngine.RegionInfo> = physics.getRegionInfos()

    fun getPhysicsTelemetry(): String = physics.getTelemetrySummary()

    fun injectDebugSensor(ax: Float, ay: Float, tiltX: Float = 0f, tiltY: Float = 0f) {
        physics.applySensorInput(ax, ay, tiltX, tiltY)
        requestWake()
    }

    fun injectDebugPoke(nx: Float, ny: Float, dx: Float, dy: Float) {
        physics.applyTouch(nx, ny, dx, dy, true)
        requestWake()
    }

    // ---------------------------------------------------------------- lifecycle

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (renderingResumed) {
            startSensors()
            requestWake()
        }
    }

    override fun onDetachedFromWindow() {
        stopSensors()
        sensorThread.quitSafely()
        loader.shutdownNow()
        super.onDetachedFromWindow()
    }

    override fun onResume() {
        super.onResume()
        renderingResumed = true
        lastFrameNanos = 0L
        startSensors()
        requestWake()
    }

    override fun onPause() {
        renderingResumed = false
        maskController.endStroke()
        touching = false
        listener?.onBrushCursor(0f, 0f, 0f, false, erasing)
        stopSensors()
        super.onPause()
    }

    fun requestWake() {
        if (!renderingResumed) return
        if (isSleeping) {
            isSleeping = false
            renderMode = RENDERMODE_CONTINUOUSLY
            requestRender()
        }
    }

    private fun startSensors() {
        if (sensorsStarted || !sensorController.isAvailable) return
        sensorController.start()
        sensorsStarted = true
    }

    private fun stopSensors() {
        if (!sensorsStarted) return
        sensorController.stop()
        sensorsStarted = false
    }

    // ------------------------------------------------------------------ touch

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (width <= 0 || height <= 0) return false
        return if (mode == Mode.MASK_EDIT) {
            handleMaskTouch(event)
        } else {
            handlePreviewTouch(event)
        }
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    private fun handlePreviewTouch(event: MotionEvent): Boolean {
        val nx = (event.x / width.toFloat()).coerceIn(0f, 1f)
        val ny = (event.y / height.toFloat()).coerceIn(0f, 1f)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                lastTouchX = nx
                lastTouchY = ny
                touching = true
                physics.applyTouch(nx, ny, 0f, 0f, true)
                performClick()
                requestWake()
            }

            MotionEvent.ACTION_MOVE -> {
                if (!touching) return true
                val dx = nx - lastTouchX
                val dy = ny - lastTouchY
                physics.applyTouch(nx, ny, dx, dy, true)
                lastTouchX = nx
                lastTouchY = ny
                requestWake()
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (touching) {
                    physics.applyTouch(lastTouchX, lastTouchY, 0f, 0f, false)
                }
                touching = false
                parent?.requestDisallowInterceptTouchEvent(false)
                requestWake()
            }
        }
        return true
    }

    private fun handleMaskTouch(event: MotionEvent): Boolean {
        val nx = (event.x / width.toFloat()).coerceIn(0f, 1f)
        val ny = (event.y / height.toFloat()).coerceIn(0f, 1f)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                lastTouchX = nx
                lastTouchY = ny
                touching = true
                maskController.beginStroke()
                maskController.paintStroke(
                    nx, ny, nx, ny, erasing, brushSizeNorm, feather
                )
                publishMask(updatePhysics = false, notifySave = false)
                notifyHistory()
                updateCursor(event.x, event.y, true)
                performClick()
            }

            MotionEvent.ACTION_MOVE -> {
                if (!touching) return true
                maskController.paintStroke(
                    lastTouchX, lastTouchY, nx, ny, erasing, brushSizeNorm, feather
                )
                lastTouchX = nx
                lastTouchY = ny
                publishMask(updatePhysics = false, notifySave = false)
                updateCursor(event.x, event.y, true)
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (touching) {
                    maskController.endStroke()
                    publishMask(updatePhysics = true, notifySave = true)
                    notifyHistory()
                }
                touching = false
                updateCursor(event.x, event.y, false)
                parent?.requestDisallowInterceptTouchEvent(false)
            }
        }
        return true
    }

    private fun publishMask(updatePhysics: Boolean = true, notifySave: Boolean = true) {
        synchronized(maskController.bitmapLock) {
            maskController.copyInto(publishBitmap, publishCanvas)
            maskTextureDirty = true
            if (updatePhysics) {
                maskPhysicsDirty = true
            }
        }
        requestWake()
        if (notifySave) {
            listener?.onMaskEdited()
        }
    }

    private fun notifyHistory() {
        listener?.onHistoryChanged(maskController.canUndo(), maskController.canRedo())
    }

    private fun updateCursor(x: Float, y: Float, visible: Boolean) {
        val radius = brushSizeNorm * width.toFloat()
        listener?.onBrushCursor(x, y, radius, visible, erasing)
    }

    private fun updateOverlay() {
        val overlay = if (mode == Mode.MASK_EDIT && overlayVisible) 1f else 0f
        renderer.setShowMaskOverlay(overlay)
    }

    // -------------------------------------------------------------- wallpaper

    private fun loadInitialAssetsAsync() {
        if (loader.isShutdown) return
        try {
            loader.execute {
                val mask = runCatching { storage.loadMaskBitmap() }.getOrNull()
                if (mask != null && !mask.isRecycled) {
                    maskController.replaceMask(mask)
                    synchronized(maskController.bitmapLock) {
                        maskController.copyInto(publishBitmap, publishCanvas)
                        maskTextureDirty = true
                        maskPhysicsDirty = true
                    }
                    post {
                        notifyHistory()
                        requestWake()
                    }
                }
                val bitmap = runCatching { storage.loadWallpaperBitmap() }.getOrNull()
                    ?: return@execute
                post {
                    renderer.setWallpaperBitmap(bitmap)
                    requestWake()
                }
            }
        } catch (_: Throwable) {
            // View is being detached; nothing to load.
        }
    }

    private fun loadWallpaperAsync() {
        if (loader.isShutdown) return
        try {
            loader.execute {
                val bitmap = runCatching { storage.loadWallpaperBitmap() }.getOrNull()
                    ?: return@execute
                post {
                    renderer.setWallpaperBitmap(bitmap)
                    requestWake()
                }
            }
        } catch (_: Throwable) {
            // View is being detached; nothing to load.
        }
    }

    // --------------------------------------------------------------- renderer

    private inner class PreviewRenderer : GLSurfaceView.Renderer {
        override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
            renderer.onSurfaceCreated(gl, config)
            renderer.setShowMaskOverlay(
                if (mode == Mode.MASK_EDIT && overlayVisible) 1f else 0f
            )
            maskTextureDirty = true
            maskPhysicsDirty = true
            requestRender()
        }

        override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
            renderer.onSurfaceChanged(gl, width, height)
            maskController.setCanvasAspect(width.toFloat() / height.coerceAtLeast(1))
        }

        override fun onDrawFrame(gl: GL10?) {
            val now = System.nanoTime()
            val dt = if (lastFrameNanos == 0L) {
                1f / 60f
            } else {
                ((now - lastFrameNanos) / 1_000_000_000.0).toFloat().coerceIn(0.001f, 0.05f)
            }
            lastFrameNanos = now

            applySensorSample()
            if (maskTextureDirty || maskPhysicsDirty) {
                var needPhysics = false
                synchronized(maskController.bitmapLock) {
                    if (maskTextureDirty) {
                        renderer.setMaskBitmap(publishBitmap)
                        renderer.flushPendingUploads()
                        maskTextureDirty = false
                    }
                    if (maskPhysicsDirty) {
                        needPhysics = true
                        maskPhysicsDirty = false
                    }
                }
                if (needPhysics) {
                    physics.updateMaskWeights(publishBitmap)
                    val updatedRegions = physics.getRegionInfos()
                    post { listener?.onRegionsUpdated(updatedRegions) }
                }
            }

            val active = physics.step(dt, params)
            renderer.setLightDir(physics.tiltX, physics.tiltY)
            renderer.onDrawFrame(gl)

            if (params.autoSleep && !active && !touching) {
                if (!isSleeping) {
                    isSleeping = true
                    renderMode = RENDERMODE_WHEN_DIRTY
                }
            } else if (isSleeping) {
                isSleeping = false
                renderMode = RENDERMODE_CONTINUOUSLY
            }
        }

        private fun applySensorSample() {
            var ax = 0f
            var ay = 0f
            var tx = 0f
            var ty = 0f
            var has = false
            synchronized(sensorLock) {
                if (sensorDirty) {
                    ax = sensorAx
                    ay = sensorAy
                    tx = sensorTiltX
                    ty = sensorTiltY
                    sensorDirty = false
                    has = true
                }
            }
            if (has) {
                physics.applySensorInput(ax, ay, tx, ty)
            }
        }
    }
}

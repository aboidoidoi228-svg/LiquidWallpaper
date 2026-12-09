package com.liquidwallpaper.app.wallpaper

import android.graphics.Bitmap
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.os.Handler
import android.os.HandlerThread
import android.service.wallpaper.WallpaperService
import android.util.Log
import android.view.Choreographer
import android.view.MotionEvent
import android.view.SurfaceHolder
import com.liquidwallpaper.app.data.LiquidParams
import com.liquidwallpaper.app.data.LiquidStorage
import com.liquidwallpaper.app.engine.LiquidGlRenderer
import com.liquidwallpaper.app.engine.LiquidPhysicsEngine
import com.liquidwallpaper.app.engine.LiquidSensorController
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * EGL14 + OpenGL ES 3.0 live wallpaper with Choreographer-driven rendering,
 * sensor input, home-screen touch and automatic 0 FPS idle sleep.
 */
class LiquidWallpaperService : WallpaperService() {

    companion object {
        private const val TAG = "LiquidWallpaper"
    }

    override fun onCreateEngine(): Engine = LiquidEngine()

    inner class LiquidEngine : Engine() {

        private lateinit var storage: LiquidStorage
        private lateinit var glThread: HandlerThread
        private lateinit var glHandler: Handler
        private lateinit var loader: ExecutorService
        private lateinit var sensorController: LiquidSensorController
        private lateinit var changeListener: LiquidStorage.ChangeListener

        private val renderer = LiquidGlRenderer()
        private val physics = LiquidPhysicsEngine()

        @Volatile
        private var params: LiquidParams = LiquidParams.default()

        private var choreographer: Choreographer? = null

        private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
        private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
        private var eglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
        private var eglConfig: EGLConfig? = null

        private var surfaceReady = false
        private var engineVisible = false
        private var sensorsStarted = false

        private var frameScheduled = false
        private var lastFrameNanos = 0L
        private var lastStepNanos = 0L

        @Volatile
        private var surfaceWidth = 0

        @Volatile
        private var surfaceHeight = 0

        private var loadedWallpaperVersion = -1L
        private var loadedMaskVersion = -1L
        private var wallpaperLoading = false
        private var maskLoading = false

        private var touchDown = false
        private var lastTouchX = 0f
        private var lastTouchY = 0f

        private val frameCallback = Choreographer.FrameCallback { frameTimeNanos ->
            frameScheduled = false
            onFrame(frameTimeNanos)
        }

        override fun onCreate(surfaceHolder: SurfaceHolder) {
            super.onCreate(surfaceHolder)
            setTouchEventsEnabled(true)

            storage = LiquidStorage(this@LiquidWallpaperService)
            params = storage.loadParams()
            renderer.setParams(params)

            glThread = HandlerThread("LiquidWallpaperGL").apply { start() }
            glHandler = Handler(glThread.looper)
            loader = Executors.newSingleThreadExecutor()

            sensorController = LiquidSensorController(
                this@LiquidWallpaperService,
                glHandler,
                { ax, ay, tiltX, tiltY ->
                    physics.applySensorInput(ax, ay, tiltX, tiltY)
                },
                { wakeRendering() }
            )

            changeListener = LiquidStorage.ChangeListener {
                glHandler.post { applyPrefsChanges() }
            }
            storage.registerChangeListener(changeListener)

            glHandler.post {
                choreographer = Choreographer.getInstance()
                renderer.setPhysicsEngine(physics)
                loadMaskAsync()
                loadWallpaperAsync()
            }
        }

        override fun onDestroy() {
            if (::storage.isInitialized && ::changeListener.isInitialized) {
                storage.unregisterChangeListener(changeListener)
            }
            if (::glHandler.isInitialized) {
                glHandler.post {
                    stopRendering()
                    stopSensors()
                    releaseEgl()
                    loader.shutdownNow()
                    glThread.quitSafely()
                }
            }
            super.onDestroy()
        }

        // ---------------------------------------------------------- surface

        override fun onSurfaceCreated(holder: SurfaceHolder) {
            super.onSurfaceCreated(holder)
            val width = holder.surfaceFrame.width()
            val height = holder.surfaceFrame.height()
            glHandler.post {
                if (width > 0) surfaceWidth = width
                if (height > 0) surfaceHeight = height
                if (createEgl(holder)) {
                    renderSingleFrameNow()
                    if (engineVisible) {
                        startSensors()
                        physics.wake()
                        wakeRendering()
                    }
                }
            }
        }

        override fun onSurfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
            super.onSurfaceChanged(holder, format, width, height)
            glHandler.post {
                surfaceWidth = width
                surfaceHeight = height
                if (surfaceReady) {
                    renderer.onSurfaceChanged(null, width, height)
                    renderSingleFrameNow()
                    if (engineVisible) {
                        physics.wake()
                        wakeRendering()
                    }
                }
            }
        }

        override fun onSurfaceDestroyed(holder: SurfaceHolder) {
            glHandler.post {
                surfaceReady = false
                stopRendering()
                stopSensors()
                releaseEgl()
            }
            super.onSurfaceDestroyed(holder)
        }

        override fun onVisibilityChanged(visible: Boolean) {
            super.onVisibilityChanged(visible)
            glHandler.post {
                engineVisible = visible
                if (visible) {
                    startSensors()
                    if (surfaceReady) {
                        physics.wake()
                        wakeRendering()
                    }
                } else {
                    stopSensors()
                    stopRendering()
                }
            }
        }

        override fun onTouchEvent(event: MotionEvent) {
            val width = surfaceWidth
            val height = surfaceHeight
            if (width <= 0 || height <= 0) return
            val nx = (event.x / width.toFloat()).coerceIn(0f, 1f)
            val ny = (event.y / height.toFloat()).coerceIn(0f, 1f)
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    touchDown = true
                    lastTouchX = nx
                    lastTouchY = ny
                    glHandler.post {
                        physics.applyTouch(nx, ny, 0f, 0f, true)
                        wakeRendering()
                    }
                }

                MotionEvent.ACTION_MOVE -> {
                    if (!touchDown) return
                    val dx = nx - lastTouchX
                    val dy = ny - lastTouchY
                    lastTouchX = nx
                    lastTouchY = ny
                    glHandler.post {
                        physics.applyTouch(nx, ny, dx, dy, true)
                        wakeRendering()
                    }
                }

                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    touchDown = false
                    glHandler.post {
                        physics.applyTouch(lastTouchX, lastTouchY, 0f, 0f, false)
                        wakeRendering()
                    }
                }
            }
        }

        // -------------------------------------------------------------- EGL

        private fun createEgl(holder: SurfaceHolder): Boolean {
            return try {
                createEglInternal(holder)
            } catch (t: Throwable) {
                Log.e(TAG, "EGL setup failed", t)
                releaseEgl()
                false
            }
        }

        private fun createEglInternal(holder: SurfaceHolder): Boolean {
            releaseEgl()
            val display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
            if (display == EGL14.EGL_NO_DISPLAY) {
                Log.e(TAG, "eglGetDisplay failed")
                return false
            }
            val version = IntArray(2)
            if (!EGL14.eglInitialize(display, version, 0, version, 1)) {
                Log.e(TAG, "eglInitialize failed")
                EGL14.eglTerminate(display)
                return false
            }

            val surfaceObj = holder.surface
            if (surfaceObj == null || !surfaceObj.isValid) {
                Log.w(TAG, "SurfaceHolder surface is invalid")
                return false
            }

            val configAttribsEs3 = intArrayOf(
                EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT,
                EGL14.EGL_RENDERABLE_TYPE, EGLExt.EGL_OPENGL_ES3_BIT_KHR,
                EGL14.EGL_RED_SIZE, 8,
                EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_DEPTH_SIZE, 0,
                EGL14.EGL_STENCIL_SIZE, 0,
                EGL14.EGL_NONE
            )
            val configAttribsEs2 = intArrayOf(
                EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT,
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                EGL14.EGL_RED_SIZE, 8,
                EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_DEPTH_SIZE, 0,
                EGL14.EGL_STENCIL_SIZE, 0,
                EGL14.EGL_NONE
            )
            val configs = arrayOfNulls<EGLConfig>(1)
            val numConfigs = IntArray(1)
            val hasConfig =
                (EGL14.eglChooseConfig(display, configAttribsEs3, 0, configs, 0, 1, numConfigs, 0) &&
                    numConfigs[0] > 0) ||
                    (EGL14.eglChooseConfig(display, configAttribsEs2, 0, configs, 0, 1, numConfigs, 0) &&
                        numConfigs[0] > 0)
            if (!hasConfig || configs[0] == null) {
                Log.e(TAG, "no RGBA8888 EGL config")
                EGL14.eglTerminate(display)
                return false
            }
            val config = configs[0]!!

            val contextAttribs = intArrayOf(
                EGL14.EGL_CONTEXT_CLIENT_VERSION, 3,
                EGL14.EGL_NONE
            )
            val context = EGL14.eglCreateContext(
                display, config, EGL14.EGL_NO_CONTEXT, contextAttribs, 0
            )
            if (context == EGL14.EGL_NO_CONTEXT) {
                Log.e(TAG, "eglCreateContext failed")
                EGL14.eglTerminate(display)
                return false
            }

            val surfaceAttribs = intArrayOf(EGL14.EGL_NONE)
            val surface = EGL14.eglCreateWindowSurface(
                display, config, holder.surface, surfaceAttribs, 0
            )
            if (surface == EGL14.EGL_NO_SURFACE) {
                Log.e(TAG, "eglCreateWindowSurface failed")
                EGL14.eglDestroyContext(display, context)
                EGL14.eglTerminate(display)
                return false
            }

            if (!EGL14.eglMakeCurrent(display, surface, surface, context)) {
                Log.e(TAG, "eglMakeCurrent failed")
                EGL14.eglDestroySurface(display, surface)
                EGL14.eglDestroyContext(display, context)
                EGL14.eglTerminate(display)
                return false
            }

            EGL14.eglSwapInterval(display, 1)
            eglDisplay = display
            eglContext = context
            eglSurface = surface
            eglConfig = config
            surfaceReady = true

            renderer.onSurfaceCreated(null, null)
            if (surfaceWidth > 0 && surfaceHeight > 0) {
                renderer.onSurfaceChanged(null, surfaceWidth, surfaceHeight)
            }
            return true
        }

        private fun releaseEgl() {
            surfaceReady = false
            if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
                if (eglContext != EGL14.EGL_NO_CONTEXT &&
                    EGL14.eglGetCurrentContext() !== EGL14.EGL_NO_CONTEXT
                ) {
                    renderer.release()
                }
                EGL14.eglMakeCurrent(
                    eglDisplay,
                    EGL14.EGL_NO_SURFACE,
                    EGL14.EGL_NO_SURFACE,
                    EGL14.EGL_NO_CONTEXT
                )
                if (eglSurface != EGL14.EGL_NO_SURFACE) {
                    EGL14.eglDestroySurface(eglDisplay, eglSurface)
                }
                if (eglContext != EGL14.EGL_NO_CONTEXT) {
                    EGL14.eglDestroyContext(eglDisplay, eglContext)
                }
                EGL14.eglTerminate(eglDisplay)
            }
            eglDisplay = EGL14.EGL_NO_DISPLAY
            eglContext = EGL14.EGL_NO_CONTEXT
            eglSurface = EGL14.EGL_NO_SURFACE
            eglConfig = null
        }

        // ---------------------------------------------------------- rendering

        private fun renderSingleFrameNow() {
            if (!surfaceReady || eglDisplay == EGL14.EGL_NO_DISPLAY || eglSurface == EGL14.EGL_NO_SURFACE) return
            renderer.setLightDir(physics.tiltX, physics.tiltY)
            renderer.onDrawFrame(null)
            EGL14.eglSwapBuffers(eglDisplay, eglSurface)
        }

        private fun wakeRendering() {
            if (!engineVisible || !surfaceReady) return
            scheduleFrame()
        }

        private fun scheduleFrame() {
            if (!engineVisible || !surfaceReady || frameScheduled) return
            val ticker = choreographer ?: Choreographer.getInstance().also {
                choreographer = it
            }
            frameScheduled = true
            ticker.postFrameCallback(frameCallback)
        }

        private fun stopRendering() {
            frameScheduled = false
            choreographer?.removeFrameCallback(frameCallback)
            lastFrameNanos = 0L
            lastStepNanos = 0L
        }

        private fun onFrame(frameTimeNanos: Long) {
            if (!engineVisible || !surfaceReady) return

            val interval = 1_000_000_000L / params.maxFps.coerceIn(60, 120)
            if (lastFrameNanos != 0L &&
                frameTimeNanos - lastFrameNanos < interval - 1_000_000L
            ) {
                scheduleFrame()
                return
            }

            val dt = if (lastStepNanos == 0L) {
                1f / 60f
            } else {
                ((frameTimeNanos - lastStepNanos) / 1_000_000_000.0)
                    .toFloat().coerceIn(0.001f, 0.05f)
            }
            lastFrameNanos = frameTimeNanos
            lastStepNanos = frameTimeNanos

            val active = physics.step(dt, params)
            renderer.setLightDir(physics.tiltX, physics.tiltY)
            renderer.onDrawFrame(null)

            if (!EGL14.eglSwapBuffers(eglDisplay, eglSurface)) {
                Log.w(TAG, "eglSwapBuffers failed")
                stopRendering()
                return
            }

            if (engineVisible && (active || !params.autoSleep)) {
                scheduleFrame()
            }
        }

        // ------------------------------------------------------------ content

        private fun applyPrefsChanges() {
            val fresh = storage.loadParams()
            val old = params
            params = fresh
            renderer.setParams(fresh)

            if (fresh.wallpaperVersion != loadedWallpaperVersion) {
                loadWallpaperAsync()
            }
            if (fresh.maskVersion != loadedMaskVersion) {
                loadMaskAsync()
            }
            if (!fresh.autoSleep || fresh.maxFps != old.maxFps) {
                physics.wake()
            }
            wakeRendering()
        }

        private fun loadWallpaperAsync() {
            if (wallpaperLoading || loader.isShutdown) return
            wallpaperLoading = true
            val version = params.wallpaperVersion
            try {
                loader.execute {
                    val bitmap = runCatching { storage.loadWallpaperBitmap() }.getOrNull()
                    glHandler.post {
                        wallpaperLoading = false
                        if (bitmap != null && !bitmap.isRecycled) {
                            renderer.setWallpaperBitmap(bitmap)
                            loadedWallpaperVersion = version
                            renderSingleFrameNow()
                            wakeRendering()
                        } else {
                            loadedWallpaperVersion = version
                        }
                        if (params.wallpaperVersion != loadedWallpaperVersion) {
                            loadWallpaperAsync()
                        }
                    }
                }
            } catch (_: Throwable) {
                wallpaperLoading = false
            }
        }

        private fun loadMaskAsync() {
            if (maskLoading || loader.isShutdown) return
            maskLoading = true
            val version = params.maskVersion
            try {
                loader.execute {
                    val bitmap: Bitmap? = runCatching { storage.loadMaskBitmap() }.getOrNull()
                    glHandler.post {
                        maskLoading = false
                        if (bitmap != null && !bitmap.isRecycled) {
                            physics.updateMaskWeights(bitmap)
                            renderer.setMaskBitmap(bitmap)
                            loadedMaskVersion = version
                            renderSingleFrameNow()
                            wakeRendering()
                        } else {
                            loadedMaskVersion = version
                        }
                        if (params.maskVersion != loadedMaskVersion) {
                            loadMaskAsync()
                        }
                    }
                }
            } catch (_: Throwable) {
                maskLoading = false
            }
        }

        // ------------------------------------------------------------ sensors

        private fun startSensors() {
            if (sensorsStarted || !::sensorController.isInitialized) return
            if (!sensorController.isAvailable) return
            sensorController.start()
            sensorsStarted = true
        }

        private fun stopSensors() {
            if (!sensorsStarted || !::sensorController.isInitialized) return
            sensorController.stop()
            sensorsStarted = false
        }
    }
}

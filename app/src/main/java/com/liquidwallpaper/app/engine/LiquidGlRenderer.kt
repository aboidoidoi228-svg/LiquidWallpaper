package com.liquidwallpaper.app.engine

import android.graphics.Bitmap
import android.opengl.GLES30
import android.opengl.GLSurfaceView
import android.opengl.GLUtils
import android.util.Log
import com.liquidwallpaper.app.data.LiquidParams
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10

/**
 * OpenGL ES 3.0 fullscreen-quad renderer for the liquid glass effect.
 *
 * The same renderer feeds both [com.liquidwallpaper.app.ui.LiquidPreviewView]
 * (through GLSurfaceView) and the WallpaperService EGL14 surface.
 */
class LiquidGlRenderer : GLSurfaceView.Renderer {

    companion object {
        private const val TAG = "LiquidGlRenderer"

        private val VERTEX_SHADER = """
            #version 300 es
            layout(location = 0) in vec2 aPosition;
            layout(location = 1) in vec2 aUv;
            out vec2 vUv;

            void main() {
                vUv = aUv;
                gl_Position = vec4(aPosition, 0.0, 1.0);
            }
        """.trimIndent()

        private val FRAGMENT_SHADER = """
            #version 300 es
            precision highp float;

            in vec2 vUv;
            out vec4 fragColor;

            uniform sampler2D uWallpaperTex;
            uniform sampler2D uMaskTex;
            uniform sampler2D uDisplaceTex;
            uniform sampler2D uRippleTex;

            uniform vec2 uTexScale;
            uniform vec2 uCropScale;
            uniform vec2 uTexOffset;
            uniform float uFitCenter;
            uniform float uElasticity;
            uniform float uRippleStrength;
            uniform float uGlassRefraction;
            uniform vec3 uLightDir;
            uniform float uShowMaskOverlay;

            const vec2 DISPLACE_TEXEL = vec2(1.0 / 40.0, 1.0 / 64.0);
            const vec2 RIPPLE_TEXEL = vec2(1.0 / 72.0, 1.0 / 128.0);

            void main() {
                vec2 uv = clamp(vUv, 0.001, 0.999);
                float mask = clamp(texture(uMaskTex, uv).r, 0.0, 1.0);

                // Softly feathered mask envelope (prevents sharp creases on anime lineart).
                vec2 mStep = vec2(0.012, 0.012);
                float softMask = (
                    mask * 0.36 +
                    texture(uMaskTex, clamp(uv + vec2(mStep.x, 0.0), 0.001, 0.999)).r * 0.16 +
                    texture(uMaskTex, clamp(uv - vec2(mStep.x, 0.0), 0.001, 0.999)).r * 0.16 +
                    texture(uMaskTex, clamp(uv + vec2(0.0, mStep.y), 0.001, 0.999)).r * 0.16 +
                    texture(uMaskTex, clamp(uv - vec2(0.0, mStep.y), 0.001, 0.999)).r * 0.16
                );
                float weight = softMask * softMask * (3.0 - 2.0 * softMask);

                vec2 jelly = texture(uDisplaceTex, uv).rg * 2.0 - 1.0;
                float rippleCenter = texture(uRippleTex, uv).r * 2.0 - 1.0;

                vec2 jellyRight = texture(uDisplaceTex, uv + vec2(DISPLACE_TEXEL.x, 0.0)).rg * 2.0 - 1.0;
                vec2 jellyLeft = texture(uDisplaceTex, uv - vec2(DISPLACE_TEXEL.x, 0.0)).rg * 2.0 - 1.0;
                vec2 jellyDown = texture(uDisplaceTex, uv + vec2(0.0, DISPLACE_TEXEL.y)).rg * 2.0 - 1.0;
                vec2 jellyUp = texture(uDisplaceTex, uv - vec2(0.0, DISPLACE_TEXEL.y)).rg * 2.0 - 1.0;

                float rippleRight = texture(uRippleTex, uv + vec2(RIPPLE_TEXEL.x, 0.0)).r * 2.0 - 1.0;
                float rippleLeft = texture(uRippleTex, uv - vec2(RIPPLE_TEXEL.x, 0.0)).r * 2.0 - 1.0;
                float rippleDown = texture(uRippleTex, uv + vec2(0.0, RIPPLE_TEXEL.y)).r * 2.0 - 1.0;
                float rippleUp = texture(uRippleTex, uv - vec2(0.0, RIPPLE_TEXEL.y)).r * 2.0 - 1.0;

                vec2 jellyGrad = vec2(
                    (jellyRight.x - jellyLeft.x) * 0.5,
                    (jellyDown.y - jellyUp.y) * 0.5
                ) * uElasticity * weight;

                vec2 rippleGrad = vec2(
                    (rippleRight - rippleLeft) * 0.5,
                    (rippleDown - rippleUp) * 0.5
                ) * uRippleStrength * weight;

                // Clean, natural UV displacement range (~2.2%..7.4% screen) that preserves lineart!
                float amp = 0.022 + 0.052 * uElasticity;
                vec2 displacement = jelly * (amp * weight) + rippleGrad * 0.45;
                vec2 distortedUv = clamp(uv + displacement, vec2(0.001), vec2(0.999));

                vec2 slope = jellyGrad * 2.2 + rippleGrad * 7.5;
                vec3 normal = normalize(vec3(-slope.x, -slope.y, 1.0));

                vec2 texUv = (distortedUv - 0.5) * uTexScale + 0.5 + uTexOffset;
                float glass = clamp(uGlassRefraction, 0.0, 1.0) * weight;
                vec2 refraction = normal.xy * glass * 0.012;

                vec3 color;
                if (glass > 0.18) {
                    vec2 uvR = clamp(texUv + refraction * 1.4, vec2(0.001), vec2(0.999));
                    vec2 uvG = clamp(texUv + refraction * 0.7, vec2(0.001), vec2(0.999));
                    vec2 uvB = clamp(texUv - refraction * 0.3, vec2(0.001), vec2(0.999));
                    color = vec3(
                        texture(uWallpaperTex, uvR).r,
                        texture(uWallpaperTex, uvG).g,
                        texture(uWallpaperTex, uvB).b
                    );
                } else {
                    color = texture(uWallpaperTex, clamp(texUv, vec2(0.001), vec2(0.999))).rgb;
                }

                if (uFitCenter > 0.5) {
                    vec2 edgeDist = min(texUv, 1.0 - texUv);
                    float inBounds = smoothstep(-0.004, 0.012, min(edgeDist.x, edgeDist.y));
                    if (inBounds < 0.999) {
                        vec2 bgUv = clamp((uv - 0.5) * uCropScale + 0.5, vec2(0.01), vec2(0.99));
                        vec2 blur = vec2(0.022, 0.012);
                        vec3 amb = texture(uWallpaperTex, bgUv).rgb * 0.24;
                        amb += texture(uWallpaperTex, clamp(bgUv + vec2(blur.x, 0.0), 0.005, 0.995)).rgb * 0.12;
                        amb += texture(uWallpaperTex, clamp(bgUv - vec2(blur.x, 0.0), 0.005, 0.995)).rgb * 0.12;
                        amb += texture(uWallpaperTex, clamp(bgUv + vec2(0.0, blur.y), 0.005, 0.995)).rgb * 0.12;
                        amb += texture(uWallpaperTex, clamp(bgUv - vec2(0.0, blur.y), 0.005, 0.995)).rgb * 0.12;
                        amb += texture(uWallpaperTex, clamp(bgUv + blur, 0.005, 0.995)).rgb * 0.07;
                        amb += texture(uWallpaperTex, clamp(bgUv - blur, 0.005, 0.995)).rgb * 0.07;
                        amb += texture(uWallpaperTex, clamp(bgUv + vec2(blur.x, -blur.y), 0.005, 0.995)).rgb * 0.07;
                        amb += texture(uWallpaperTex, clamp(bgUv + vec2(-blur.x, blur.y), 0.005, 0.995)).rgb * 0.07;
                        vec3 backdrop = amb * 0.52 + vec3(0.025, 0.035, 0.065);
                        color = mix(backdrop, color, inBounds);
                    }
                }

                if (glass > 0.15) {
                    vec3 lightDir = normalize(vec3(uLightDir.xy, 1.0));
                    vec3 viewDir = vec3(0.0, 0.0, 1.0);
                    vec3 halfDir = normalize(lightDir + viewDir);
                    float slopeAmount = smoothstep(0.008, 0.38, length(slope));
                    float specular = pow(max(dot(normal, halfDir), 0.0), 64.0) * slopeAmount;
                    float fresnel = pow(1.0 - max(dot(normal, viewDir), 0.0), 3.0);
                    vec3 glassLight = vec3(0.75, 0.90, 1.0) * (specular * 0.55 + fresnel * 0.25) * glass;
                    color += glassLight;
                }

                if (uRippleStrength > 0.15) {
                    float crest = smoothstep(0.015, 0.28, rippleCenter);
                    color += vec3(0.30, 0.78, 1.0) * crest * uRippleStrength * weight * 0.16;
                }

                if (uShowMaskOverlay > 0.001) {
                    vec3 cyan = vec3(0.35, 0.88, 1.0);
                    float maskL = texture(uMaskTex, clamp(uv - vec2(1.0 / 512.0, 0.0), vec2(0.001), vec2(0.999))).r;
                    float maskR = texture(uMaskTex, clamp(uv + vec2(1.0 / 512.0, 0.0), vec2(0.001), vec2(0.999))).r;
                    float maskU = texture(uMaskTex, clamp(uv - vec2(0.0, 1.0 / 512.0), vec2(0.001), vec2(0.999))).r;
                    float maskD = texture(uMaskTex, clamp(uv + vec2(0.0, 1.0 / 512.0), vec2(0.001), vec2(0.999))).r;
                    float edgeGradient = length(vec2(maskR - maskL, maskD - maskU));
                    float edge = smoothstep(0.01, 0.18, edgeGradient);
                    vec3 tinted = mix(color, color * 0.42 + cyan * 0.72, 0.34 * mask);
                    tinted += cyan * edge * 1.35;
                    color = mix(color, tinted, uShowMaskOverlay);
                }

                float vignette = 1.0 - smoothstep(0.25, 0.95, length(uv - 0.5));
                color *= 0.84 + 0.16 * vignette;

                fragColor = vec4(clamp(color, 0.0, 1.0), 1.0);
            }
        """.trimIndent()
    }

    private val lock = Any()

    private var pendingWallpaper: Bitmap? = null
    private var pendingMask: Bitmap? = null
    private var currentWallpaper: Bitmap? = null
    private var currentMask: Bitmap? = null

    @Volatile
    private var params: LiquidParams = LiquidParams.default()

    @Volatile
    private var showMaskOverlay = 0f

    @Volatile
    private var lightX = 0f

    @Volatile
    private var lightY = 0f

    @Volatile
    private var physics: LiquidPhysicsEngine? = null

    private var program = 0
    private var vbo = 0
    private var wallpaperTex = 0
    private var maskTex = 0
    private var displaceTex = 0
    private var rippleTex = 0

    private var uWallpaperTex = -1
    private var uMaskTex = -1
    private var uDisplaceTex = -1
    private var uRippleTex = -1
    private var uTexScale = -1
    private var uCropScale = -1
    private var uTexOffset = -1
    private var uFitCenter = -1
    private var uElasticity = -1
    private var uRippleStrength = -1
    private var uGlassRefraction = -1
    private var uLightDir = -1
    private var uShowMaskOverlay = -1

    private var maxTextureSize = 4096
    private var viewportWidth = 1
    private var viewportHeight = 1
    private var wallpaperWidth = 0
    private var wallpaperHeight = 0
    private var maskTextureWidth = 0
    private var maskTextureHeight = 0

    private var texScaleX = 1f
    private var texScaleY = 1f
    private var cropScaleX = 1f
    private var cropScaleY = 1f
    private var texOffsetX = 0f
    private var texOffsetY = 0f

    // ------------------------------------------------------------ public API

    fun setPhysicsEngine(engine: LiquidPhysicsEngine?) {
        physics = engine
    }

    fun setParams(newParams: LiquidParams) {
        val fitChanged = params.fitCenter != newParams.fitCenter
        params = newParams
        if (fitChanged) {
            updateTextureCrop()
        }
    }

    fun setShowMaskOverlay(value: Float) {
        showMaskOverlay = value.coerceIn(0f, 1f)
    }

    fun setLightDir(x: Float, y: Float) {
        lightX = if (x.isFinite()) x.coerceIn(-1f, 1f) else 0f
        lightY = if (y.isFinite()) y.coerceIn(-1f, 1f) else 0f
    }

    fun setWallpaperBitmap(bitmap: Bitmap?) {
        if (bitmap == null || bitmap.isRecycled) return
        synchronized(lock) {
            currentWallpaper = bitmap
            pendingWallpaper = bitmap
        }
    }

    fun setMaskBitmap(bitmap: Bitmap?) {
        if (bitmap == null || bitmap.isRecycled) return
        synchronized(lock) {
            currentMask = bitmap
            pendingMask = bitmap
        }
    }

    /** Forces a texture upload even after an EGL context loss. */
    fun refreshFromCachedBitmaps() {
        synchronized(lock) {
            pendingWallpaper = currentWallpaper
            pendingMask = currentMask
        }
    }

    // ------------------------------------------------------- GLSurfaceView

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        setupGl()
    }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
        viewportWidth = width.coerceAtLeast(1)
        viewportHeight = height.coerceAtLeast(1)
        updateTextureCrop()
        GLES30.glViewport(0, 0, viewportWidth, viewportHeight)
    }

    override fun onDrawFrame(gl: GL10?) {
        drawFrame()
    }

    /** Uploads queued wallpaper/mask bitmaps immediately; must run on the GL thread. */
    fun flushPendingUploads() {
        drainPendingBitmaps()
    }

    // -------------------------------------------------------------- GL setup

    private fun setupGl() {
        val vertex = compileShader(GLES30.GL_VERTEX_SHADER, VERTEX_SHADER)
        val fragment = compileShader(GLES30.GL_FRAGMENT_SHADER, FRAGMENT_SHADER)
        if (vertex == 0 || fragment == 0) {
            if (vertex != 0) GLES30.glDeleteShader(vertex)
            if (fragment != 0) GLES30.glDeleteShader(fragment)
            program = 0
            return
        }

        program = GLES30.glCreateProgram()
        if (program == 0) {
            GLES30.glDeleteShader(vertex)
            GLES30.glDeleteShader(fragment)
            return
        }
        GLES30.glAttachShader(program, vertex)
        GLES30.glAttachShader(program, fragment)
        GLES30.glLinkProgram(program)
        val linked = IntArray(1)
        GLES30.glGetProgramiv(program, GLES30.GL_LINK_STATUS, linked, 0)
        GLES30.glDeleteShader(vertex)
        GLES30.glDeleteShader(fragment)
        if (linked[0] == 0) {
            Log.e(TAG, "program link failed: ${GLES30.glGetProgramInfoLog(program)}")
            GLES30.glDeleteProgram(program)
            program = 0
            return
        }

        uWallpaperTex = GLES30.glGetUniformLocation(program, "uWallpaperTex")
        uMaskTex = GLES30.glGetUniformLocation(program, "uMaskTex")
        uDisplaceTex = GLES30.glGetUniformLocation(program, "uDisplaceTex")
        uRippleTex = GLES30.glGetUniformLocation(program, "uRippleTex")
        uTexScale = GLES30.glGetUniformLocation(program, "uTexScale")
        uCropScale = GLES30.glGetUniformLocation(program, "uCropScale")
        uTexOffset = GLES30.glGetUniformLocation(program, "uTexOffset")
        uFitCenter = GLES30.glGetUniformLocation(program, "uFitCenter")
        uElasticity = GLES30.glGetUniformLocation(program, "uElasticity")
        uRippleStrength = GLES30.glGetUniformLocation(program, "uRippleStrength")
        uGlassRefraction = GLES30.glGetUniformLocation(program, "uGlassRefraction")
        uLightDir = GLES30.glGetUniformLocation(program, "uLightDir")
        uShowMaskOverlay = GLES30.glGetUniformLocation(program, "uShowMaskOverlay")

        createQuad()
        createTextures()

        val maxTexture = IntArray(1)
        GLES30.glGetIntegerv(GLES30.GL_MAX_TEXTURE_SIZE, maxTexture, 0)
        if (maxTexture[0] > 0) maxTextureSize = maxTexture[0]

        val wallpaper = synchronized(lock) { currentWallpaper }
        if (wallpaper != null && !wallpaper.isRecycled) uploadWallpaper(wallpaper)
        val mask = synchronized(lock) { currentMask }
        if (mask != null && !mask.isRecycled) uploadMask(mask)

        GLES30.glDisable(GLES30.GL_DEPTH_TEST)
        GLES30.glDisable(GLES30.GL_BLEND)
        GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 1)
    }

    private fun compileShader(type: Int, source: String): Int {
        val shader = GLES30.glCreateShader(type)
        if (shader == 0) return 0
        GLES30.glShaderSource(shader, source)
        GLES30.glCompileShader(shader)
        val status = IntArray(1)
        GLES30.glGetShaderiv(shader, GLES30.GL_COMPILE_STATUS, status, 0)
        if (status[0] == 0) {
            Log.e(TAG, "shader compile failed: ${GLES30.glGetShaderInfoLog(shader)}")
            GLES30.glDeleteShader(shader)
            return 0
        }
        return shader
    }

    private fun createQuad() {
        val quad = floatArrayOf(
            -1f, -1f, 0f, 1f,
            1f, -1f, 1f, 1f,
            -1f, 1f, 0f, 0f,
            1f, 1f, 1f, 0f
        )
        val buffer: FloatBuffer = ByteBuffer
            .allocateDirect(quad.size * 4)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()
        buffer.put(quad).position(0)

        val ids = IntArray(1)
        GLES30.glGenBuffers(1, ids, 0)
        vbo = ids[0]
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, vbo)
        GLES30.glBufferData(
            GLES30.GL_ARRAY_BUFFER,
            quad.size * 4,
            buffer,
            GLES30.GL_STATIC_DRAW
        )
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, 0)
    }

    private fun createTextures() {
        // 1x1 dark wallpaper placeholder until the real bitmap arrives.
        val pixel = ByteBuffer.allocateDirect(4).order(ByteOrder.nativeOrder())
        pixel.put(0x0B.toByte()).put(0x10.toByte()).put(0x20.toByte()).put(0xFF.toByte())
        pixel.position(0)
        wallpaperTex = createTexture(
            GLES30.GL_RGBA8, 1, 1, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, pixel
        )

        val white = ByteBuffer.allocateDirect(4).order(ByteOrder.nativeOrder())
        white.put(0xFF.toByte()).put(0xFF.toByte()).put(0xFF.toByte()).put(0xFF.toByte())
        white.position(0)
        maskTex = createTexture(
            GLES30.GL_RGBA8, 1, 1, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, white
        )
        maskTextureWidth = 1
        maskTextureHeight = 1

        // Neutral jelly displacement: rgba(0.5, 0.5, 0.5, 1).
        val dSize = LiquidPhysicsEngine.GRID_W * LiquidPhysicsEngine.GRID_H * 4
        val displacement = ByteBuffer.allocateDirect(dSize).order(ByteOrder.nativeOrder())
        for (i in 0 until LiquidPhysicsEngine.GRID_W * LiquidPhysicsEngine.GRID_H) {
            displacement.put(128.toByte())
            displacement.put(128.toByte())
            displacement.put(128.toByte())
            displacement.put(255.toByte())
        }
        displacement.position(0)
        displaceTex = createTexture(
            GLES30.GL_RGBA8,
            LiquidPhysicsEngine.GRID_W,
            LiquidPhysicsEngine.GRID_H,
            GLES30.GL_RGBA,
            GLES30.GL_UNSIGNED_BYTE,
            displacement
        )

        val rSize = LiquidPhysicsEngine.RIPPLE_W * LiquidPhysicsEngine.RIPPLE_H
        val ripple = ByteBuffer.allocateDirect(rSize).order(ByteOrder.nativeOrder())
        for (i in 0 until rSize) ripple.put(128.toByte())
        ripple.position(0)
        rippleTex = createTexture(
            GLES30.GL_R8,
            LiquidPhysicsEngine.RIPPLE_W,
            LiquidPhysicsEngine.RIPPLE_H,
            GLES30.GL_RED,
            GLES30.GL_UNSIGNED_BYTE,
            ripple
        )
    }

    private fun createTexture(
        internalFormat: Int,
        width: Int,
        height: Int,
        format: Int,
        type: Int,
        data: ByteBuffer?
    ): Int {
        val ids = IntArray(1)
        GLES30.glGenTextures(1, ids, 0)
        val texture = ids[0]
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, texture)
        GLES30.glTexImage2D(
            GLES30.GL_TEXTURE_2D, 0, internalFormat, width, height, 0,
            format, type, data
        )
        GLES30.glTexParameteri(
            GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR
        )
        GLES30.glTexParameteri(
            GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR
        )
        GLES30.glTexParameteri(
            GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE
        )
        GLES30.glTexParameteri(
            GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE
        )
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, 0)
        return texture
    }

    private fun uploadWallpaper(bitmap: Bitmap) {
        if (wallpaperTex == 0 || bitmap.isRecycled) return
        val longest = maxOf(bitmap.width, bitmap.height)
        var upload = bitmap
        if (longest > maxTextureSize && longest > 0) {
            val scale = maxTextureSize.toFloat() / longest
            val width = (bitmap.width * scale).toInt().coerceAtLeast(1)
            val height = (bitmap.height * scale).toInt().coerceAtLeast(1)
            upload = runCatching {
                Bitmap.createScaledBitmap(bitmap, width, height, true)
            }.getOrElse { bitmap }
        }
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, wallpaperTex)
        GLUtils.texImage2D(GLES30.GL_TEXTURE_2D, 0, upload, 0)
        GLES30.glTexParameteri(
            GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR
        )
        GLES30.glTexParameteri(
            GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR
        )
        GLES30.glTexParameteri(
            GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE
        )
        GLES30.glTexParameteri(
            GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE
        )
        wallpaperWidth = upload.width
        wallpaperHeight = upload.height
        updateTextureCrop()
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, 0)
        if (upload !== bitmap && !upload.isRecycled) upload.recycle()
    }

    private fun uploadMask(bitmap: Bitmap) {
        if (maskTex == 0 || bitmap.isRecycled) return
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, maskTex)
        if (maskTextureWidth == bitmap.width && maskTextureHeight == bitmap.height) {
            GLUtils.texSubImage2D(GLES30.GL_TEXTURE_2D, 0, 0, 0, bitmap)
        } else {
            GLUtils.texImage2D(GLES30.GL_TEXTURE_2D, 0, bitmap, 0)
            maskTextureWidth = bitmap.width
            maskTextureHeight = bitmap.height
        }
        GLES30.glTexParameteri(
            GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR
        )
        GLES30.glTexParameteri(
            GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR
        )
        GLES30.glTexParameteri(
            GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE
        )
        GLES30.glTexParameteri(
            GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE
        )
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, 0)
    }

    private fun updateTextureCrop() {
        if (wallpaperWidth <= 0 || wallpaperHeight <= 0) {
            texScaleX = 1f
            texScaleY = 1f
            cropScaleX = 1f
            cropScaleY = 1f
            texOffsetX = 0f
            texOffsetY = 0f
            return
        }
        val viewAspect = viewportWidth.toFloat() / viewportHeight.toFloat()
        val imageAspect = wallpaperWidth.toFloat() / wallpaperHeight.toFloat()

        // Always compute center-crop scale for full-screen ambient backdrop in fitCenter mode.
        if (imageAspect > viewAspect) {
            cropScaleX = viewAspect / imageAspect
            cropScaleY = 1f
        } else {
            cropScaleX = 1f
            cropScaleY = imageAspect / viewAspect
        }

        if (params.fitCenter) {
            // Fit entire image inside screen without cropping any side.
            if (imageAspect > viewAspect) {
                texScaleX = 1f
                texScaleY = imageAspect / viewAspect
            } else {
                texScaleX = viewAspect / imageAspect
                texScaleY = 1f
            }
        } else {
            texScaleX = cropScaleX
            texScaleY = cropScaleY
        }
        // Formula (distortedUv - 0.5) * uTexScale + 0.5 is already centered at 0.5.
        texOffsetX = 0f
        texOffsetY = 0f
    }

    // -------------------------------------------------------------- drawing

    private fun drawFrame() {
        if (program == 0) {
            GLES30.glViewport(0, 0, viewportWidth, viewportHeight)
            GLES30.glClearColor(0.027f, 0.047f, 0.094f, 1f)
            GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)
            return
        }

        drainPendingBitmaps()
        uploadPhysicsTextures()

        GLES30.glViewport(0, 0, viewportWidth, viewportHeight)
        GLES30.glClearColor(0.027f, 0.047f, 0.094f, 1f)
        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)
        GLES30.glUseProgram(program)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, wallpaperTex)
        GLES30.glUniform1i(uWallpaperTex, 0)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, maskTex)
        GLES30.glUniform1i(uMaskTex, 1)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE2)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, displaceTex)
        GLES30.glUniform1i(uDisplaceTex, 2)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE3)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, rippleTex)
        GLES30.glUniform1i(uRippleTex, 3)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)

        val current = params
        GLES30.glUniform2f(uTexScale, texScaleX, texScaleY)
        GLES30.glUniform2f(uCropScale, cropScaleX, cropScaleY)
        GLES30.glUniform2f(uTexOffset, texOffsetX, texOffsetY)
        GLES30.glUniform1f(uFitCenter, if (current.fitCenter) 1f else 0f)
        GLES30.glUniform1f(uElasticity, current.elasticity)
        GLES30.glUniform1f(uRippleStrength, current.rippleStrength)
        GLES30.glUniform1f(uGlassRefraction, current.glassRefraction)
        GLES30.glUniform3f(uLightDir, lightX, lightY, 1f)
        GLES30.glUniform1f(uShowMaskOverlay, showMaskOverlay)

        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, vbo)
        GLES30.glEnableVertexAttribArray(0)
        GLES30.glVertexAttribPointer(0, 2, GLES30.GL_FLOAT, false, 16, 0)
        GLES30.glEnableVertexAttribArray(1)
        GLES30.glVertexAttribPointer(1, 2, GLES30.GL_FLOAT, false, 16, 8)
        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
        GLES30.glDisableVertexAttribArray(0)
        GLES30.glDisableVertexAttribArray(1)
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, 0)
    }

    private fun drainPendingBitmaps() {
        val wallpaper: Bitmap?
        val mask: Bitmap?
        synchronized(lock) {
            wallpaper = pendingWallpaper
            pendingWallpaper = null
            mask = pendingMask
            pendingMask = null
        }
        if (wallpaper != null && !wallpaper.isRecycled) uploadWallpaper(wallpaper)
        if (mask != null && !mask.isRecycled) uploadMask(mask)
    }

    private fun uploadPhysicsTextures() {
        val engine = physics ?: return
        val displacement = engine.getDisplaceBuffer()
        displacement.position(0)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE2)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, displaceTex)
        GLES30.glTexSubImage2D(
            GLES30.GL_TEXTURE_2D, 0, 0, 0,
            LiquidPhysicsEngine.GRID_W,
            LiquidPhysicsEngine.GRID_H,
            GLES30.GL_RGBA,
            GLES30.GL_UNSIGNED_BYTE,
            displacement
        )

        val ripple = engine.getRippleBuffer()
        ripple.position(0)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE3)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, rippleTex)
        GLES30.glTexSubImage2D(
            GLES30.GL_TEXTURE_2D, 0, 0, 0,
            LiquidPhysicsEngine.RIPPLE_W,
            LiquidPhysicsEngine.RIPPLE_H,
            GLES30.GL_RED,
            GLES30.GL_UNSIGNED_BYTE,
            ripple
        )
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
    }

    // ---------------------------------------------------------------- release

    fun release() {
        if (program != 0) {
            GLES30.glDeleteProgram(program)
            program = 0
        }
        val textures = intArrayOf(wallpaperTex, maskTex, displaceTex, rippleTex)
        GLES30.glDeleteTextures(textures.size, textures, 0)
        wallpaperTex = 0
        maskTex = 0
        displaceTex = 0
        rippleTex = 0
        if (vbo != 0) {
            GLES30.glDeleteBuffers(1, intArrayOf(vbo), 0)
            vbo = 0
        }
    }
}

package com.liquidwallpaper.app.data

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ImageDecoder
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.Rect
import android.graphics.Shader
import android.media.ExifInterface
import android.net.Uri
import android.os.Build
import android.util.Log
import java.io.File
import java.io.FileOutputStream
import java.util.Random
import java.util.concurrent.CopyOnWriteArraySet
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Shared-preferences + internal-file persistence for the liquid wallpaper.
 * All methods are safe to call from any thread.
 */
class LiquidStorage(context: Context) {

    fun interface ChangeListener {
        fun onChanged()
    }

    companion object {
        private const val TAG = "LiquidStorage"
        const val PREFS_NAME = "liquid_wallpaper_prefs"
        const val MASK_RESOLUTION = 512

        private const val KEY_PARAMS = "liquid_params_json"
        private const val KEY_WALLPAPER_VERSION = "wallpaper_version"
        private const val KEY_MASK_VERSION = "mask_version"
        private const val WALLPAPER_FILE = "wallpaper.jpg"
        private const val MASK_FILE = "mask.png"
        private const val MAX_WALLPAPER_EDGE = 2160

        /** Shared by every LiquidStorage instance in the process (editor + wallpaper engine). */
        private val WALLPAPER_FILE_LOCK = Any()
    }

    private val appContext = context.applicationContext
    private val prefs: SharedPreferences =
        appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val listeners = CopyOnWriteArraySet<ChangeListener>()
    private val listenerLock = Any()
    private val versionLock = Any()
    private var prefsListenerRegistered = false

    private val prefsListener =
        SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == KEY_PARAMS || key == KEY_WALLPAPER_VERSION || key == KEY_MASK_VERSION) {
                listeners.forEach { it.onChanged() }
            }
        }

    // ---------------------------------------------------------------- params

    fun loadParams(): LiquidParams {
        val stored = LiquidParams.fromJson(prefs.getString(KEY_PARAMS, null))
        return stored.copy(
            wallpaperVersion = max(stored.wallpaperVersion, prefs.getLong(KEY_WALLPAPER_VERSION, 0L)),
            maskVersion = max(stored.maskVersion, prefs.getLong(KEY_MASK_VERSION, 0L))
        )
    }

    fun saveParams(params: LiquidParams) {
        val wallpaperVersion = max(params.wallpaperVersion, prefs.getLong(KEY_WALLPAPER_VERSION, 0L))
        val maskVersion = max(params.maskVersion, prefs.getLong(KEY_MASK_VERSION, 0L))
        val normalized = params.copy(
            wallpaperVersion = wallpaperVersion,
            maskVersion = maskVersion
        )
        prefs.edit()
            .putString(KEY_PARAMS, normalized.toJsonString())
            .putLong(KEY_WALLPAPER_VERSION, wallpaperVersion)
            .putLong(KEY_MASK_VERSION, maskVersion)
            .apply()
    }

    fun registerChangeListener(listener: ChangeListener) {
        listeners.add(listener)
        synchronized(listenerLock) {
            if (!prefsListenerRegistered) {
                prefs.registerOnSharedPreferenceChangeListener(prefsListener)
                prefsListenerRegistered = true
            }
        }
    }

    fun unregisterChangeListener(listener: ChangeListener) {
        listeners.remove(listener)
        synchronized(listenerLock) {
            if (prefsListenerRegistered && listeners.isEmpty()) {
                prefs.unregisterOnSharedPreferenceChangeListener(prefsListener)
                prefsListenerRegistered = false
            }
        }
    }

    // ------------------------------------------------------------- wallpaper

    /**
     * Decodes [uri] safely (EXIF rotation + downscale) and stores it as the wallpaper source.
     */
    fun saveWallpaperFromUri(uri: Uri): Boolean {
        val bitmap = runCatching { decodeWallpaper(uri) }.getOrNull() ?: return false
        return try {
            synchronized(WALLPAPER_FILE_LOCK) {
                val saved = writeAtomic(wallpaperFile, "wallpaper.tmp") { out ->
                    bitmap.compress(Bitmap.CompressFormat.JPEG, 92, out)
                }
                if (saved) bumpVersion(KEY_WALLPAPER_VERSION)
                saved
            }
        } finally {
            if (!bitmap.isRecycled) bitmap.recycle()
        }
    }

    /**
     * Loads the user wallpaper, or generates + caches the built-in liquid glass demo.
     */
    fun loadWallpaperBitmap(): Bitmap {
        val file = wallpaperFile
        if (file.isFile && file.length() > 0L) {
            val decoded = runCatching {
                BitmapFactory.decodeFile(file.absolutePath)
            }.getOrNull()
            if (decoded != null && decoded.width > 0 && decoded.height > 0) return decoded
        }
        val demo = runCatching { createDemoWallpaper(1080, 2340) }.getOrElse {
            Log.w(TAG, "demo wallpaper generation failed", it)
            Bitmap.createBitmap(1080, 2340, Bitmap.Config.ARGB_8888).apply {
                eraseColor(0xFF071226.toInt())
            }
        }
        synchronized(WALLPAPER_FILE_LOCK) {
            if (!file.isFile || file.length() <= 0L) {
                runCatching {
                    writeAtomic(wallpaperFile, "wallpaper.tmp") { out ->
                        demo.compress(Bitmap.CompressFormat.JPEG, 94, out)
                    }
                }
            }
        }
        return demo
    }

    fun getWallpaperAspectRatio(): Float? {
        val file = wallpaperFile
        if (!file.isFile || file.length() <= 0L) return null
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, opts)
        return if (opts.outWidth > 0 && opts.outHeight > 0) {
            opts.outWidth.toFloat() / opts.outHeight.toFloat()
        } else {
            null
        }
    }

    fun hasWallpaper(): Boolean {
        val file = wallpaperFile
        return file.isFile && file.length() > 0L
    }

    private fun decodeWallpaper(uri: Uri): Bitmap? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            decodeWithImageDecoder(uri)
        } else {
            decodeWithBitmapFactory(uri)
        }
    }

    @androidx.annotation.RequiresApi(Build.VERSION_CODES.P)
    private fun decodeWithImageDecoder(uri: Uri): Bitmap? {
        val source = ImageDecoder.createSource(appContext.contentResolver, uri)
        val decoded = ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            decoder.isMutableRequired = false
            val width = info.size.width
            val height = info.size.height
            val longest = max(width, height)
            if (longest > MAX_WALLPAPER_EDGE && longest > 0) {
                val scale = MAX_WALLPAPER_EDGE.toFloat() / longest
                decoder.setTargetSize(
                    max(1, (width * scale).roundToInt()),
                    max(1, (height * scale).roundToInt())
                )
            }
        }
        return scaleDown(decoded, MAX_WALLPAPER_EDGE)
    }

    private fun decodeWithBitmapFactory(uri: Uri): Bitmap? {
        val resolver = appContext.contentResolver
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        runCatching {
            resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

        var sample = 1
        val maxBounds = max(bounds.outWidth, bounds.outHeight)
        while (maxBounds / sample > MAX_WALLPAPER_EDGE * 3 / 2) {
            sample *= 2
        }
        val options = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        var bitmap = runCatching {
            resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, options) }
        }.getOrNull() ?: return null

        val orientation = runCatching {
            resolver.openInputStream(uri)?.use { stream ->
                ExifInterface(stream).getAttributeInt(
                    ExifInterface.TAG_ORIENTATION,
                    ExifInterface.ORIENTATION_NORMAL
                )
            }
        }.getOrNull() ?: ExifInterface.ORIENTATION_NORMAL

        bitmap = rotateForExif(bitmap, orientation)
        return scaleDown(bitmap, MAX_WALLPAPER_EDGE)
    }

    private fun rotateForExif(source: Bitmap, orientation: Int): Bitmap {
        val matrix = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> matrix.postRotate(90f)
            ExifInterface.ORIENTATION_ROTATE_180 -> matrix.postRotate(180f)
            ExifInterface.ORIENTATION_ROTATE_270 -> matrix.postRotate(270f)
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.postScale(-1f, 1f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.postScale(1f, -1f)
            ExifInterface.ORIENTATION_TRANSPOSE -> {
                matrix.postRotate(90f)
                matrix.postScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_TRANSVERSE -> {
                matrix.postRotate(270f)
                matrix.postScale(-1f, 1f)
            }
            else -> return source
        }
        val rotated = runCatching {
            Bitmap.createBitmap(source, 0, 0, source.width, source.height, matrix, true)
        }.getOrElse { return source }
        if (rotated !== source) source.recycle()
        return rotated
    }

    private fun scaleDown(source: Bitmap, maxEdge: Int): Bitmap {
        val longest = max(source.width, source.height)
        if (longest <= maxEdge || longest <= 0) return source
        val scale = maxEdge.toFloat() / longest
        val width = max(1, (source.width * scale).roundToInt())
        val height = max(1, (source.height * scale).roundToInt())
        val scaled = runCatching {
            Bitmap.createScaledBitmap(source, width, height, true)
        }.getOrElse { return source }
        if (scaled !== source) source.recycle()
        return scaled
    }

    // ------------------------------------------------------------------ mask

    fun loadMaskBitmap(): Bitmap {
        val file = maskFile
        if (file.isFile && file.length() > 0L) {
            val decoded = runCatching { BitmapFactory.decodeFile(file.absolutePath) }.getOrNull()
            if (decoded != null) {
                val normalized = normalizeMask(decoded)
                if (normalized !== decoded) decoded.recycle()
                if (!normalized.isMutable) {
                    val mutable = normalized.copy(Bitmap.Config.ARGB_8888, true)
                    normalized.recycle()
                    return mutable
                }
                return normalized
            }
        }
        return Bitmap.createBitmap(MASK_RESOLUTION, MASK_RESOLUTION, Bitmap.Config.ARGB_8888)
            .apply { eraseColor(Color.WHITE) }
    }

    /**
     * Saves the 512x512 liquefiable mask atomically and bumps the mask version.
     */
    fun saveMaskBitmap(bitmap: Bitmap): Boolean {
        val normalized = normalizeMask(bitmap)
        return try {
            val saved = writeAtomic(maskFile, "mask.tmp") { out ->
                normalized.compress(Bitmap.CompressFormat.PNG, 100, out)
            }
            if (saved) bumpVersion(KEY_MASK_VERSION)
            saved
        } finally {
            if (normalized !== bitmap && !normalized.isRecycled) normalized.recycle()
        }
    }

    private fun normalizeMask(source: Bitmap): Bitmap {
        val sameSize = source.width == MASK_RESOLUTION && source.height == MASK_RESOLUTION
        if (sameSize && source.isMutable && source.config == Bitmap.Config.ARGB_8888) return source
        val output = Bitmap.createBitmap(MASK_RESOLUTION, MASK_RESOLUTION, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(output)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        if (sameSize) {
            canvas.drawBitmap(source, 0f, 0f, paint)
        } else {
            canvas.drawBitmap(
                source,
                null,
                Rect(0, 0, MASK_RESOLUTION, MASK_RESOLUTION),
                paint
            )
        }
        return output
    }

    // -------------------------------------------------------------- internals

    private val wallpaperFile: File
        get() = File(appContext.filesDir, WALLPAPER_FILE)

    private val maskFile: File
        get() = File(appContext.filesDir, MASK_FILE)

    private fun bumpVersion(key: String): Long = synchronized(versionLock) {
        val next = prefs.getLong(key, 0L) + 1L
        prefs.edit().putLong(key, next).apply()
        next
    }

    private fun writeAtomic(
        target: File,
        tempName: String,
        write: (FileOutputStream) -> Boolean
    ): Boolean {
        val parent = target.parentFile ?: return false
        if (!parent.exists() && !parent.mkdirs()) return false
        val temp = File(parent, "$tempName.${System.nanoTime()}")
        return try {
            var ok = false
            FileOutputStream(temp).use { out ->
                ok = write(out)
                out.flush()
                runCatching { out.fd.sync() }
            }
            if (!ok) {
                temp.delete()
                return false
            }
            if (temp.renameTo(target)) {
                true
            } else {
                target.delete()
                val moved = temp.renameTo(target)
                if (!moved) temp.delete()
                moved
            }
        } catch (t: Throwable) {
            Log.w(TAG, "writeAtomic failed for ${target.name}", t)
            temp.delete()
            false
        }
    }

    // ------------------------------------------------------- demo wallpaper

    private fun createDemoWallpaper(width: Int, height: Int): Bitmap {
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        val w = width.toFloat()
        val h = height.toFloat()

        // Deep aurora base.
        paint.shader = LinearGradient(
            0f, 0f, w * 0.3f, h,
            intArrayOf(
                0xFF040714.toInt(),
                0xFF07152B.toInt(),
                0xFF0B2140.toInt(),
                0xFF040A17.toInt()
            ),
            floatArrayOf(0f, 0.36f, 0.72f, 1f),
            Shader.TileMode.CLAMP
        )
        canvas.drawRect(0f, 0f, w, h, paint)
        paint.shader = null

        // Soft aurora glows.
        drawGlow(canvas, paint, w * 0.12f, h * 0.18f, w * 0.95f, 0x5C2DD4BF)
        drawGlow(canvas, paint, w * 0.92f, h * 0.27f, w * 0.85f, 0x569B7BFF)
        drawGlow(canvas, paint, w * 0.28f, h * 0.82f, w * 1.05f, 0x4A38BDF8)
        drawGlow(canvas, paint, w * 0.80f, h * 0.64f, w * 0.62f, 0x3AFF7AC8)
        drawGlow(canvas, paint, w * 0.50f, h * 0.05f, w * 0.7f, 0x33E0F7FF)

        // Aurora ribbons.
        drawRibbon(
            canvas, paint, w, h,
            y0 = 0.30f, y1 = 0.16f, y2 = 0.40f, y3 = 0.24f,
            colors = intArrayOf(0x002DD4BF, 0x702DD4BF, 0x609B7BFF, 0x00FF7AC8),
            stroke = 0.11f, blur = 0.075f
        )
        drawRibbon(
            canvas, paint, w, h,
            y0 = 0.47f, y1 = 0.37f, y2 = 0.55f, y3 = 0.43f,
            colors = intArrayOf(0x0038BDF8, 0x4D38BDF8, 0x408B5CF6, 0x00000000),
            stroke = 0.055f, blur = 0.045f
        )

        // Liquid glass blobs / spheres.
        drawGlassSphere(canvas, paint, w * 0.26f, h * 0.30f, w * 0.17f, 0xFF9BEFFF.toInt())
        drawGlassSphere(canvas, paint, w * 0.76f, h * 0.42f, w * 0.115f, 0xFFB9A6FF.toInt())
        drawGlassSphere(canvas, paint, w * 0.46f, h * 0.58f, w * 0.065f, 0xFF9BF7E4.toInt())
        drawGlassSphere(canvas, paint, w * 0.18f, h * 0.70f, w * 0.085f, 0xFF9BD8FF.toInt())
        drawGlassSphere(canvas, paint, w * 0.84f, h * 0.78f, w * 0.14f, 0xFFFFC7EC.toInt())

        // Bottom liquid blob, like a droplet of molten glass.
        val blob = Path().apply {
            moveTo(-w * 0.1f, h * 0.90f)
            cubicTo(w * 0.18f, h * 0.80f, w * 0.38f, h * 0.98f, w * 0.62f, h * 0.88f)
            cubicTo(w * 0.80f, h * 0.81f, w * 0.92f, h * 0.92f, w * 1.1f, h * 0.86f)
            lineTo(w * 1.1f, h * 1.1f)
            lineTo(-w * 0.1f, h * 1.1f)
            close()
        }
        paint.style = Paint.Style.FILL
        paint.shader = LinearGradient(
            0f, h * 0.82f, w, h,
            intArrayOf(0x002DD4BF, 0x552DD4BF, 0x669B7BFF, 0x33FF7AC8),
            floatArrayOf(0f, 0.35f, 0.7f, 1f),
            Shader.TileMode.CLAMP
        )
        paint.maskFilter = BlurMaskFilter(w * 0.045f, BlurMaskFilter.Blur.NORMAL)
        canvas.drawPath(blob, paint)
        paint.maskFilter = null
        paint.shader = null

        // Vignette for depth.
        paint.shader = RadialGradient(
            w * 0.5f, h * 0.44f, w * 0.95f,
            intArrayOf(0x00000000, 0x00000000, 0x77000000.toInt()),
            floatArrayOf(0f, 0.62f, 1f),
            Shader.TileMode.CLAMP
        )
        canvas.drawRect(0f, 0f, w, h, paint)
        paint.shader = null

        // Subtle grain so gradients never band on OLED panels.
        val random = Random(20240517L)
        paint.style = Paint.Style.FILL
        paint.color = 0x0EFFFFFF
        val dots = 2600
        for (i in 0 until dots) {
            val x = random.nextFloat() * w
            val y = random.nextFloat() * h
            val radius = 0.7f + random.nextFloat() * 1.5f
            canvas.drawCircle(x, y, radius, paint)
        }

        return bitmap
    }

    private fun drawGlow(
        canvas: Canvas,
        paint: Paint,
        cx: Float,
        cy: Float,
        radius: Float,
        color: Int
    ) {
        val alpha = (color ushr 24) and 0xFF
        val solid = Color.argb(alpha, Color.red(color), Color.green(color), Color.blue(color))
        val transparent = Color.argb(0, Color.red(color), Color.green(color), Color.blue(color))
        paint.style = Paint.Style.FILL
        paint.shader = RadialGradient(
            cx, cy, radius,
            intArrayOf(solid, transparent),
            floatArrayOf(0f, 1f),
            Shader.TileMode.CLAMP
        )
        canvas.drawCircle(cx, cy, radius, paint)
        paint.shader = null
    }

    private fun drawRibbon(
        canvas: Canvas,
        paint: Paint,
        w: Float,
        h: Float,
        y0: Float,
        y1: Float,
        y2: Float,
        y3: Float,
        colors: IntArray,
        stroke: Float,
        blur: Float
    ) {
        val path = Path().apply {
            moveTo(-w * 0.05f, h * y0)
            cubicTo(w * 0.28f, h * y1, w * 0.62f, h * y2, w * 1.05f, h * y3)
        }
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = w * stroke
        paint.strokeCap = Paint.Cap.ROUND
        paint.shader = LinearGradient(
            0f, 0f, w, 0f,
            colors,
            floatArrayOf(0f, 0.34f, 0.70f, 1f),
            Shader.TileMode.CLAMP
        )
        paint.maskFilter = BlurMaskFilter(w * blur, BlurMaskFilter.Blur.NORMAL)
        canvas.drawPath(path, paint)
        paint.maskFilter = null
        paint.shader = null
    }

    private fun drawGlassSphere(
        canvas: Canvas,
        paint: Paint,
        cx: Float,
        cy: Float,
        radius: Float,
        tint: Int
    ) {
        // Outer bloom.
        drawGlow(canvas, paint, cx, cy, radius * 1.55f, (0x33 shl 24) or (tint and 0xFFFFFF))

        // Glass body.
        paint.style = Paint.Style.FILL
        paint.shader = RadialGradient(
            cx - radius * 0.35f,
            cy - radius * 0.42f,
            radius * 1.30f,
            intArrayOf(
                0x8AFFFFFF.toInt(),
                (0x46 shl 24) or (tint and 0xFFFFFF),
                0x1AFFFFFF,
                0x05FFFFFF
            ),
            floatArrayOf(0f, 0.34f, 0.72f, 1f),
            Shader.TileMode.CLAMP
        )
        canvas.drawCircle(cx, cy, radius, paint)
        paint.shader = null

        // Fresnel rim.
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = radius * 0.045f
        paint.color = 0x66E8FBFF
        paint.maskFilter = BlurMaskFilter(radius * 0.05f, BlurMaskFilter.Blur.NORMAL)
        canvas.drawCircle(cx, cy, radius * 0.965f, paint)
        paint.maskFilter = null

        // Bottom inner glow (refracted light).
        paint.style = Paint.Style.FILL
        paint.shader = RadialGradient(
            cx + radius * 0.18f,
            cy + radius * 0.55f,
            radius * 0.80f,
            intArrayOf((0x40 shl 24) or (tint and 0xFFFFFF), 0x00FFFFFF),
            floatArrayOf(0f, 1f),
            Shader.TileMode.CLAMP
        )
        canvas.drawCircle(cx, cy, radius * 0.88f, paint)
        paint.shader = null

        // Crisp specular highlight.
        paint.color = 0xB3FFFFFF.toInt()
        paint.maskFilter = BlurMaskFilter(radius * 0.08f, BlurMaskFilter.Blur.NORMAL)
        canvas.save()
        canvas.rotate(-32f, cx, cy)
        canvas.drawOval(
            cx - radius * 0.42f,
            cy - radius * 0.58f,
            cx + radius * 0.05f,
            cy - radius * 0.35f,
            paint
        )
        canvas.restore()
        paint.maskFilter = null

        // Tiny counter highlight.
        paint.color = 0x66FFFFFF
        canvas.drawCircle(cx + radius * 0.38f, cy + radius * 0.42f, radius * 0.07f, paint)
    }
}

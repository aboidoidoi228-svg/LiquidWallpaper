package com.liquidwallpaper.app.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.RadialGradient
import android.graphics.Shader
import com.liquidwallpaper.app.data.LiquidStorage
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.sqrt

/**
 * Mutable 512x512 liquefiable-mask editor with a 20-step undo/redo history.
 * Painting is done as soft radial dabs along the stroke, so fast drags never
 * leave gaps. Elliptical dabs compensate for the 1:1 mask being stretched to a
 * tall viewport, keeping the on-screen brush perfectly round.
 */
class MaskBrushController(initialMask: Bitmap) {

    companion object {
        private const val MAX_HISTORY = 20
        private const val SIZE = LiquidStorage.MASK_RESOLUTION
        private const val DAB_SPACING = 0.22f
    }

    private val lock = Any()
    private val maskBitmap: Bitmap = ensureMutableMask(initialMask)
    private val canvas = Canvas(maskBitmap)
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        isDither = true
    }
    private val copyPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val shaderMatrix = Matrix()

    private val undoStack = ArrayDeque<Bitmap>()
    private val redoStack = ArrayDeque<Bitmap>()

    @Volatile
    private var canvasAspect = 0.46f
    private var gradient: RadialGradient? = null
    private var gradientRadius = -1f
    private var gradientFeather = -1f
    private var gradientErase = false
    private var strokeActive = false

    val bitmap: Bitmap
        get() = maskBitmap

    /** Keeps a sibling view lock for tear-free texture uploads. */
    val bitmapLock: Any
        get() = lock

    fun setCanvasAspect(aspect: Float) {
        if (!aspect.isFinite() || aspect <= 0f) return
        canvasAspect = aspect.coerceIn(0.2f, 3f)
    }

    fun beginStroke() {
        synchronized(lock) {
            if (strokeActive) return
            pushUndoLocked()
            strokeActive = true
        }
    }

    fun endStroke() {
        synchronized(lock) {
            strokeActive = false
            gradient = null
            gradientRadius = -1f
        }
    }

    fun paintStroke(
        fromNormX: Float,
        fromNormY: Float,
        toNormX: Float,
        toNormY: Float,
        isErase: Boolean,
        brushSizeNorm: Float,
        feather: Float
    ) {
        synchronized(lock) {
            if (!strokeActive) {
                pushUndoLocked()
                strokeActive = true
            }
            val radius = max(1.5f, brushSizeNorm.coerceIn(0.002f, 0.4f) * SIZE)
            ensureGradient(radius, feather.coerceIn(0f, 1f), isErase)

            val fx = fromNormX.coerceIn(0f, 1f) * SIZE
            val fy = fromNormY.coerceIn(0f, 1f) * SIZE
            val tx = toNormX.coerceIn(0f, 1f) * SIZE
            val ty = toNormY.coerceIn(0f, 1f) * SIZE
            val dx = tx - fx
            val dy = ty - fy
            val distance = sqrt(dx * dx + dy * dy)
            val spacing = max(0.75f, radius * DAB_SPACING)
            val steps = ceil(distance / spacing).toInt().coerceIn(1, 220)

            for (step in 0..steps) {
                val t = if (steps == 0) 1f else step / steps.toFloat()
                val cx = fx + dx * t
                val cy = fy + dy * t
                drawDabLocked(cx, cy, radius)
            }
        }
    }

    private fun drawDabLocked(cx: Float, cy: Float, radius: Float) {
        val shader = gradient ?: return
        canvas.save()
        // Screen-space circular brush -> vertically squashed mask-space dab.
        canvas.translate(cx, cy)
        canvas.scale(1f, canvasAspect)
        canvas.translate(-cx, -cy)
        shaderMatrix.setTranslate(cx, cy)
        shader.setLocalMatrix(shaderMatrix)
        paint.shader = shader
        paint.alpha = 125
        canvas.drawCircle(cx, cy, radius, paint)
        canvas.restore()
        paint.shader = null
        paint.alpha = 255
    }

    private fun ensureGradient(radius: Float, feather: Float, erase: Boolean) {
        if (gradient != null &&
            gradientRadius == radius &&
            gradientFeather == feather &&
            gradientErase == erase
        ) {
            return
        }
        val color = if (erase) Color.BLACK else Color.WHITE
        val transparent = Color.argb(0, Color.red(color), Color.green(color), Color.blue(color))
        val inner = (1f - feather * 0.88f).coerceIn(0.04f, 0.92f)
        gradient = RadialGradient(
            0f,
            0f,
            radius,
            intArrayOf(color, color, transparent),
            floatArrayOf(0f, inner, 1f),
            Shader.TileMode.CLAMP
        )
        gradientRadius = radius
        gradientFeather = feather
        gradientErase = erase
    }

    fun fillAll() {
        synchronized(lock) {
            pushUndoLocked()
            canvas.drawColor(Color.WHITE)
            strokeActive = false
        }
    }

    fun clearAll() {
        synchronized(lock) {
            pushUndoLocked()
            canvas.drawColor(Color.BLACK)
            strokeActive = false
        }
    }

    fun undo(): Boolean {
        synchronized(lock) {
            if (undoStack.isEmpty()) return false
            val previous = undoStack.removeLast()
            redoStack.addLast(copyBitmapLocked())
            trimHistory(redoStack)
            blitIntoTarget(previous)
            previous.recycle()
            strokeActive = false
            gradient = null
            return true
        }
    }

    fun redo(): Boolean {
        synchronized(lock) {
            if (redoStack.isEmpty()) return false
            val next = redoStack.removeLast()
            undoStack.addLast(copyBitmapLocked())
            trimHistory(undoStack)
            blitIntoTarget(next)
            next.recycle()
            strokeActive = false
            gradient = null
            return true
        }
    }

    fun canUndo(): Boolean = synchronized(lock) { undoStack.isNotEmpty() }

    fun canRedo(): Boolean = synchronized(lock) { redoStack.isNotEmpty() }

    fun copyMask(): Bitmap = synchronized(lock) {
        maskBitmap.copy(Bitmap.Config.ARGB_8888, false)
    }

    /** Copies the current mask into an existing 512x512 bitmap using a reused Canvas. */
    fun copyInto(target: Bitmap, targetCanvas: Canvas) {
        synchronized(lock) {
            if (target.width != maskBitmap.width || target.height != maskBitmap.height) return
            targetCanvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
            targetCanvas.drawBitmap(maskBitmap, 0f, 0f, copyPaint)
        }
    }

    fun replaceMask(bitmapIn: Bitmap) {
        synchronized(lock) {
            val normalized = ensureMutableMask(bitmapIn)
            if (normalized !== maskBitmap) {
                canvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
                canvas.drawBitmap(normalized, 0f, 0f, copyPaint)
                if (normalized !== bitmapIn) normalized.recycle()
            }
            clearHistoryLocked()
            gradient = null
            strokeActive = false
        }
    }

    private fun blitIntoTarget(source: Bitmap) {
        canvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
        canvas.drawBitmap(source, 0f, 0f, copyPaint)
    }

    private fun pushUndoLocked() {
        undoStack.addLast(copyBitmapLocked())
        trimHistory(undoStack)
        while (redoStack.isNotEmpty()) {
            redoStack.removeLast().recycle()
        }
    }

    private fun trimHistory(stack: ArrayDeque<Bitmap>) {
        while (stack.size > MAX_HISTORY) {
            stack.removeFirst().recycle()
        }
    }

    private fun copyBitmapLocked(): Bitmap =
        maskBitmap.copy(Bitmap.Config.ARGB_8888, false)

    private fun clearHistoryLocked() {
        while (undoStack.isNotEmpty()) undoStack.removeLast().recycle()
        while (redoStack.isNotEmpty()) redoStack.removeLast().recycle()
    }

    private fun ensureMutableMask(source: Bitmap): Bitmap {
        if (source.width == SIZE && source.height == SIZE &&
            source.isMutable && source.config == Bitmap.Config.ARGB_8888
        ) {
            return source
        }
        val output = Bitmap.createBitmap(SIZE, SIZE, Bitmap.Config.ARGB_8888)
        val outputCanvas = Canvas(output)
        outputCanvas.drawColor(Color.WHITE)
        outputCanvas.drawBitmap(
            source,
            null,
            android.graphics.Rect(0, 0, SIZE, SIZE),
            Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        )
        return output
    }
}

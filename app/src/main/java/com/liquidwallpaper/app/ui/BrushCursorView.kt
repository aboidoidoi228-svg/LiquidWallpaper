package com.liquidwallpaper.app.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import com.liquidwallpaper.app.engine.LiquidPhysicsEngine
import kotlin.math.abs

/**
 * Lightweight non-interactive overlay that draws the mask brush cursor and
 * detected independent soft-body region markers.
 */
class BrushCursorView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    private val density = resources.displayMetrics.density
    private val outerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 3f * density
        color = Color.WHITE
    }
    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 7f * density
        color = 0x667BEFFF
    }
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.WHITE
    }

    private val regionRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.0f * density
        pathEffect = DashPathEffect(floatArrayOf(8f * density, 5f * density), 0f)
    }
    private val regionBadgeBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val regionBadgeStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.6f * density
        color = Color.WHITE
    }
    private val regionTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 11.5f * density
        textAlign = Paint.Align.CENTER
        isFakeBoldText = true
    }

    private val regionColors = intArrayOf(
        0xFF38D9FF.toInt(),
        0xFFFF7EB6.toInt(),
        0xFFFFC857.toInt(),
        0xFF5CE1A6.toInt()
    )

    private var cursorX = 0f
    private var cursorY = 0f
    private var cursorRadius = 40f
    private var cursorVisible = false
    private var erasing = false

    private var regions: List<LiquidPhysicsEngine.RegionInfo> = emptyList()
    private var showRegions = false

    init {
        setWillNotDraw(false)
        isClickable = false
        isFocusable = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    fun setCursor(x: Float, y: Float, radiusPx: Float, visible: Boolean, erase: Boolean) {
        val changed = visible != cursorVisible ||
            abs(x - cursorX) > 0.5f ||
            abs(y - cursorY) > 0.5f ||
            abs(radiusPx - cursorRadius) > 0.5f ||
            erase != erasing
        if (!changed) return
        cursorX = x
        cursorY = y
        cursorRadius = radiusPx.coerceAtLeast(4f * density)
        cursorVisible = visible
        erasing = erase
        invalidate()
    }

    fun hideCursor() {
        if (!cursorVisible) return
        cursorVisible = false
        invalidate()
    }

    fun setRegions(newRegions: List<LiquidPhysicsEngine.RegionInfo>, visible: Boolean) {
        regions = newRegions
        showRegions = visible
        invalidate()
    }

    fun setShowRegions(visible: Boolean) {
        if (showRegions == visible) return
        showRegions = visible
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)

        if (showRegions && regions.isNotEmpty() && width > 0 && height > 0) {
            val w = width.toFloat()
            val h = height.toFloat()
            val badgeR = 11f * density
            val textOffset = (regionTextPaint.descent() + regionTextPaint.ascent()) * 0.5f
            for ((idx, region) in regions.withIndex()) {
                val color = regionColors[idx % regionColors.size]
                val cx = region.centerX * w
                val cy = region.centerY * h
                val rx = (region.radiusX * w).coerceAtLeast(18f * density)
                val ry = (region.radiusY * h).coerceAtLeast(18f * density)

                regionRingPaint.color = (color and 0x00FFFFFF) or 0xCC000000.toInt()
                canvas.drawOval(cx - rx, cy - ry, cx + rx, cy + ry, regionRingPaint)

                regionBadgeBgPaint.color = (color and 0x00FFFFFF) or 0xDD000000.toInt()
                canvas.drawCircle(cx, cy, badgeR, regionBadgeBgPaint)
                canvas.drawCircle(cx, cy, badgeR, regionBadgeStrokePaint)
                canvas.drawText(region.id.toString(), cx, cy - textOffset, regionTextPaint)
            }
        }

        if (!cursorVisible) return
        val ringColor = if (erasing) 0xFFFFB3C7.toInt() else 0xFF7BEFFF.toInt()
        outerPaint.color = ringColor
        glowPaint.color = if (erasing) 0x55FF8FB0 else 0x557BEFFF
        val radius = cursorRadius.coerceAtMost(
            (width.coerceAtLeast(1)) * 0.45f
        )
        canvas.drawCircle(cursorX, cursorY, radius, glowPaint)
        canvas.drawCircle(cursorX, cursorY, radius, outerPaint)
        canvas.drawCircle(cursorX, cursorY, 2.4f * density, dotPaint)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean = false
}

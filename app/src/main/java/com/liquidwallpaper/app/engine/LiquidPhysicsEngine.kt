package com.liquidwallpaper.app.engine

import android.graphics.Bitmap
import com.liquidwallpaper.app.data.LiquidParams
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Allocation-free 2D multi-region soft-body & liquid simulation.
 *
 *  - A 40x64 spring-mass jelly grid (inspired by Jellfie's coupled wave mesh)
 *    with strict per-region coupling isolation so touching one side does not
 *    bleed into the other.
 *  - Up to 4 independent soft-body oscillators, each with translation,
 *    volume-preserving squash & stretch, and local rotational sway around its
 *    own centroid.
 *  - A 72x128 damped wave-equation buffer for water/glass ripples.
 *
 * Not thread safe by itself: [step] and [updateMaskWeights] must be called from
 * one thread (the GL thread), while [applyTouch] and [applySensorInput] are
 * thread-safe producers.
 */
class LiquidPhysicsEngine {

    data class RegionInfo(
        val id: Int,
        val centerX: Float,
        val centerY: Float,
        val radiusX: Float,
        val radiusY: Float
    )

    companion object {
        const val GRID_W = 40
        const val GRID_H = 64
        const val RIPPLE_W = 72
        const val RIPPLE_H = 128

        private const val GRID_POINTS = GRID_W * GRID_H
        private const val RIPPLE_POINTS = RIPPLE_W * RIPPLE_H
        private const val TOUCH_CAPACITY = 96
        private const val TOUCH_STRIDE = 5
        private const val MAX_REGIONS = 4

        private const val MAX_DISP = 0.88f
        private const val MAX_VELOCITY = 6.5f
        private const val MAX_SQUASH = 0.65f
        private const val MAX_ROT = 0.55f
        private const val MAX_RIPPLE = 0.35f
        private const val MAX_SENSOR_FORCE = 12f
        private const val SLEEP_SECONDS = 0.45f

        private const val EPS_DISP = 0.0022f
        private const val EPS_VEL = 0.0075f
        private const val EPS_RIPPLE = 0.0015f
    }

    // Local spring-mass jelly grid (40x64).
    private val dispX = FloatArray(GRID_POINTS)
    private val dispY = FloatArray(GRID_POINTS)
    private val velX = FloatArray(GRID_POINTS)
    private val velY = FloatArray(GRID_POINTS)
    private val forceX = FloatArray(GRID_POINTS)
    private val forceY = FloatArray(GRID_POINTS)
    private val maskGrid = FloatArray(GRID_POINTS) { 1f }
    private val rawMaskGrid = FloatArray(GRID_POINTS) { 1f }
    private val maskScratch = FloatArray(GRID_POINTS)
    private val primaryRegion = IntArray(GRID_POINTS) { 0 }

    // Independent multi-region soft-body oscillators (supports true left/right independent bounce).
    private var regionCount = 1
    private val regionMasks = Array(MAX_REGIONS) { FloatArray(GRID_POINTS) }
    private val bodyDispX = FloatArray(MAX_REGIONS)
    private val bodyDispY = FloatArray(MAX_REGIONS)
    private val bodyVelX = FloatArray(MAX_REGIONS)
    private val bodyVelY = FloatArray(MAX_REGIONS)
    private val bodyLagX = FloatArray(MAX_REGIONS)
    private val bodyLagY = FloatArray(MAX_REGIONS)
    private val bodySquash = FloatArray(MAX_REGIONS)
    private val bodySquashVel = FloatArray(MAX_REGIONS)
    private val bodyRot = FloatArray(MAX_REGIONS)
    private val bodyRotVel = FloatArray(MAX_REGIONS)

    private val regionCenterX = FloatArray(MAX_REGIONS) { 0.5f }
    private val regionCenterY = FloatArray(MAX_REGIONS) { 0.5f }
    private val regionRadiusX = FloatArray(MAX_REGIONS) { 0.25f }
    private val regionRadiusY = FloatArray(MAX_REGIONS) { 0.25f }
    private val regionFreqScale = FloatArray(MAX_REGIONS) { 1f }
    private val regionDampScale = FloatArray(MAX_REGIONS) { 1f }

    @Volatile
    private var publishedRegions: List<RegionInfo> = emptyList()

    // Pre-allocated BFS scratch buffers for connected-component region detection.
    private val bfsLabels = IntArray(GRID_POINTS)
    private val bfsQueue = IntArray(GRID_POINTS)
    private val colProfile = FloatArray(GRID_W)

    // Water ripple buffers (ping-pong).
    private var hPrev = FloatArray(RIPPLE_POINTS)
    private var hCurr = FloatArray(RIPPLE_POINTS)
    private var hNext = FloatArray(RIPPLE_POINTS)
    private val rippleMask = FloatArray(RIPPLE_POINTS) { 1f }

    // Producer -> consumer touch queue.
    private val touchLock = Any()
    private val touchData = FloatArray(TOUCH_CAPACITY * TOUCH_STRIDE)
    private var touchHead = 0
    private var touchCount = 0

    // Producer -> consumer sensor state.
    private val sensorLock = Any()
    private var pendingAx = 0f
    private var pendingAy = 0f
    private var pendingShake = 0f
    private var targetTiltX = 0f
    private var targetTiltY = 0f
    private var lastNotifiedTiltX = 0f
    private var lastNotifiedTiltY = 0f

    @Volatile
    private var wakeRequested = false

    var tiltX = 0f
        private set
    var tiltY = 0f
        private set

    var isActive = true
        private set

    private var quietTime = 0f
    private var maxDisp = 0f
    private var maxVel = 0f
    private var maxRipple = 0f

    private var maskPixels = IntArray(512 * 512)
    private var randomState = 0x13579BDF

    private val displaceBytes = ByteArray(GRID_POINTS * 4)
    private val rippleBytes = ByteArray(RIPPLE_POINTS)
    private val displaceBuffer: ByteBuffer =
        ByteBuffer.allocateDirect(GRID_POINTS * 4).order(ByteOrder.nativeOrder())
    private val rippleBuffer: ByteBuffer =
        ByteBuffer.allocateDirect(RIPPLE_POINTS).order(ByteOrder.nativeOrder())

    init {
        regionMasks[0].fill(1f)
        for (i in 0 until GRID_POINTS) {
            displaceBytes[i * 4] = 128.toByte()
            displaceBytes[i * 4 + 1] = 128.toByte()
            displaceBytes[i * 4 + 2] = 128.toByte()
            displaceBytes[i * 4 + 3] = 255.toByte()
        }
        rippleBytes.fill(128.toByte())
        uploadBuffers()
    }

    // --------------------------------------------------------------- public queries

    fun getRegionInfos(): List<RegionInfo> = publishedRegions

    fun getRegionCount(): Int = regionCount

    fun getTelemetrySummary(): String {
        val sb = StringBuilder()
        sb.append("regions=").append(regionCount)
        for (r in 0 until regionCount) {
            sb.append(
                String.format(
                    Locale.US,
                    " | r%d(c=%.2f,%.2f d=%.3f,%.3f sq=%.3f rot=%.3f)",
                    r,
                    regionCenterX[r],
                    regionCenterY[r],
                    bodyDispX[r],
                    bodyDispY[r],
                    bodySquash[r],
                    bodyRot[r]
                )
            )
        }
        if (regionCount >= 2) {
            val diffX = abs(bodyDispX[0] - bodyDispX[1])
            val diffY = abs(bodyDispY[0] - bodyDispY[1])
            val diffSq = abs(bodySquash[0] - bodySquash[1])
            sb.append(
                String.format(
                    Locale.US,
                    " | LR_diff=(%.3f,%.3f sq=%.3f)",
                    diffX,
                    diffY,
                    diffSq
                )
            )
        }
        return sb.toString()
    }

    // --------------------------------------------------------------- inputs

    fun applySensorInput(ax: Float, ay: Float, tiltXIn: Float, tiltYIn: Float) {
        val safeAx = if (ax.isFinite()) ax.coerceIn(-40f, 40f) else 0f
        val safeAy = if (ay.isFinite()) ay.coerceIn(-40f, 40f) else 0f
        val tx = if (tiltXIn.isFinite()) tiltXIn.coerceIn(-1f, 1f) else 0f
        val ty = if (tiltYIn.isFinite()) tiltYIn.coerceIn(-1f, 1f) else 0f
        var needsWake = false
        synchronized(sensorLock) {
            val magnitude = sqrt(safeAx * safeAx + safeAy * safeAy)
            if (magnitude > 0.001f) {
                pendingAx = safeAx
                pendingAy = safeAy
            }
            if (magnitude > 0.35f) {
                pendingShake = max(pendingShake, magnitude)
                needsWake = true
            }
            if (abs(tx - lastNotifiedTiltX) > 0.025f || abs(ty - lastNotifiedTiltY) > 0.025f) {
                lastNotifiedTiltX = tx
                lastNotifiedTiltY = ty
                needsWake = true
            }
            targetTiltX = tx
            targetTiltY = ty
            if (needsWake) wakeRequested = true
        }
    }

    fun applyTouch(
        normX: Float,
        normY: Float,
        deltaX: Float,
        deltaY: Float,
        isDown: Boolean
    ) {
        val nx = if (normX.isFinite()) normX.coerceIn(0f, 1f) else 0.5f
        val ny = if (normY.isFinite()) normY.coerceIn(0f, 1f) else 0.5f
        val dx = if (deltaX.isFinite()) deltaX.coerceIn(-0.25f, 0.25f) else 0f
        val dy = if (deltaY.isFinite()) deltaY.coerceIn(-0.25f, 0.25f) else 0f
        synchronized(touchLock) {
            val index: Int
            if (touchCount == TOUCH_CAPACITY) {
                index = touchHead
                touchHead = (touchHead + 1) % TOUCH_CAPACITY
            } else {
                index = (touchHead + touchCount) % TOUCH_CAPACITY
                touchCount++
            }
            val base = index * TOUCH_STRIDE
            touchData[base] = nx
            touchData[base + 1] = ny
            touchData[base + 2] = dx
            touchData[base + 3] = dy
            touchData[base + 4] = if (isDown) 1f else 0f
        }
        wakeRequested = true
    }

    fun wake() {
        wakeRequested = true
        isActive = true
        quietTime = 0f
    }

    // ---------------------------------------------------------------- simulation

    fun step(dtSec: Float, params: LiquidParams): Boolean {
        val dt = when {
            !dtSec.isFinite() || dtSec <= 0f -> 1f / 60f
            dtSec > 0.033f -> 0.033f
            dtSec < 0.001f -> 0.001f
            else -> dtSec
        }

        if (!params.autoSleep) {
            isActive = true
            quietTime = 0f
        }

        val woke = wakeRequested
        wakeRequested = false
        if (!isActive && !woke) return false
        if (woke) {
            isActive = true
            quietTime = 0f
        }

        var ax = 0f
        var ay = 0f
        var shake = 0f
        var tTx = 0f
        var tTy = 0f
        synchronized(sensorLock) {
            ax = pendingAx
            ay = pendingAy
            shake = pendingShake
            tTx = targetTiltX
            tTy = targetTiltY
            pendingShake = 0f
            pendingAx *= 0.80f
            pendingAy *= 0.80f
        }

        val tiltAlpha = min(1f, dt * 6.5f)
        tiltX += (tTx - tiltX) * tiltAlpha
        tiltY += (tTy - tiltY) * tiltAlpha

        drainTouchQueue(params)

        if (shake > 0.35f && params.shakeSensitivity > 0.01f) {
            injectShakeEnergy(shake, params)
        }

        updateJellyGrid(dt, params, ax, ay)
        updateRippleField(dt, params)
        packBuffers()

        if (params.autoSleep) {
            if (maxDisp < EPS_DISP && maxVel < EPS_VEL && maxRipple < EPS_RIPPLE) {
                quietTime += dt
                if (quietTime >= SLEEP_SECONDS) isActive = false
            } else {
                quietTime = 0f
            }
        } else {
            quietTime = 0f
            isActive = true
        }
        return isActive
    }

    private fun drainTouchQueue(params: LiquidParams) {
        synchronized(touchLock) {
            while (touchCount > 0) {
                val base = touchHead * TOUCH_STRIDE
                val nx = touchData[base]
                val ny = touchData[base + 1]
                val dx = touchData[base + 2]
                val dy = touchData[base + 3]
                val down = touchData[base + 4] > 0.5f
                touchHead = (touchHead + 1) % TOUCH_CAPACITY
                touchCount--
                applyTouchImpulse(nx, ny, dx, dy, down, params)
            }
        }
    }

    private fun findHitRegion(nx: Float, ny: Float, cx: Int, cy: Int): Int {
        if (regionCount <= 1) return 0
        val cell = cy * GRID_W + cx
        var bestR = -1
        var bestW = 0.04f
        for (r in 0 until regionCount) {
            val w = regionMasks[r][cell]
            if (w > bestW) {
                bestW = w
                bestR = r
            }
        }
        if (bestR >= 0) return bestR

        // Check a tight 2-cell halo in case finger lands on the soft edge of a region.
        var bestDist2 = 0.04f
        for (r in 0 until regionCount) {
            val ddx = (nx - regionCenterX[r]) / max(0.06f, regionRadiusX[r])
            val ddy = (ny - regionCenterY[r]) / max(0.06f, regionRadiusY[r])
            val d2 = ddx * ddx + ddy * ddy
            if (d2 < 1.35f && d2 < bestDist2 * 35f) {
                bestDist2 = d2 / 35f
                bestR = r
            }
        }
        return bestR
    }

    private fun applyTouchImpulse(
        nx: Float,
        ny: Float,
        deltaX: Float,
        deltaY: Float,
        down: Boolean,
        params: LiquidParams
    ) {
        if (!down) return
        val gx = nx * (GRID_W - 1)
        val gy = ny * (GRID_H - 1)
        val cx = gx.toInt().coerceIn(0, GRID_W - 1)
        val cy = gy.toInt().coerceIn(0, GRID_H - 1)
        val hitRegion = findHitRegion(nx, ny, cx, cy)
        val isolateRegion = regionCount >= 2 && hitRegion >= 0

        // Tighter, region-isolated Gaussian cushion on the 40x64 grid:
        // poking left never bleeds into right!
        val reach = if (isolateRegion) 7.0f else 11.0f
        val sigma = if (isolateRegion) 2.5f else 3.8f
        val twoSigmaSq = 2f * sigma * sigma
        val x0 = max(0, (gx - reach).toInt())
        val x1 = min(GRID_W - 1, (gx + reach).toInt())
        val y0 = max(0, (gy - reach).toInt())
        val y1 = min(GRID_H - 1, (gy + reach).toInt())

        val dragStrength = 16.0f
        for (yy in y0..y1) {
            val row = yy * GRID_W
            for (xx in x0..x1) {
                val ddx = xx - gx
                val ddy = yy - gy
                val dist2 = ddx * ddx + ddy * ddy
                if (dist2 > reach * reach) continue
                val i = row + xx
                val mask = if (isolateRegion) regionMasks[hitRegion][i] else maskGrid[i]
                if (mask <= 0.02f) continue
                val falloff = exp(-dist2 / twoSigmaSq) * mask
                if (falloff < 0.008f) continue

                velX[i] += deltaX * dragStrength * falloff
                velY[i] += deltaY * dragStrength * falloff

                val dist = sqrt(dist2) + 0.6f
                val push = 0.24f * falloff
                velX[i] += (ddx / dist) * push
                velY[i] += (ddy / dist) * push

                if (velX[i] > MAX_VELOCITY) velX[i] = MAX_VELOCITY
                if (velX[i] < -MAX_VELOCITY) velX[i] = -MAX_VELOCITY
                if (velY[i] > MAX_VELOCITY) velY[i] = MAX_VELOCITY
                if (velY[i] < -MAX_VELOCITY) velY[i] = -MAX_VELOCITY
            }
        }

        // Excite ONLY the touched region's independent soft-body oscillator + squash + rot!
        val dragMag = sqrt(deltaX * deltaX + deltaY * deltaY)
        if (hitRegion >= 0) {
            val cell = cy * GRID_W + cx
            val rw = max(regionMasks[hitRegion][cell], 0.55f)
            val relX = ((nx - regionCenterX[hitRegion]) / max(0.05f, regionRadiusX[hitRegion]))
                .coerceIn(-1.2f, 1.2f)
            val relY = ((ny - regionCenterY[hitRegion]) / max(0.05f, regionRadiusY[hitRegion]))
                .coerceIn(-1.2f, 1.2f)

            val isTap = dragMag < 0.0025f
            val tapKickY = if (isTap) 2.85f else 0f
            val tapKickX = if (isTap) -relX * 1.45f else 0f

            bodyVelX[hitRegion] = (bodyVelX[hitRegion] + (deltaX * 36f + tapKickX) * rw)
                .coerceIn(-MAX_VELOCITY, MAX_VELOCITY)
            bodyVelY[hitRegion] = (bodyVelY[hitRegion] + (deltaY * 36f + tapKickY) * rw)
                .coerceIn(-MAX_VELOCITY, MAX_VELOCITY)

            // Pressing or dragging vertically squashes the soft sphere (volume-preserving)!
            val squashKick = if (isTap) 4.8f else (abs(deltaY) * 48f + abs(deltaX) * 20f)
            bodySquashVel[hitRegion] = (bodySquashVel[hitRegion] + squashKick * rw)
                .coerceIn(-MAX_VELOCITY, MAX_VELOCITY)

            // Off-center touch creates organic rotational wobble around that lobe's own center.
            val rotKick = (relX * (deltaY * 24f + tapKickY * 0.85f) - relY * deltaX * 24f) * rw
            bodyRotVel[hitRegion] = (bodyRotVel[hitRegion] + rotKick)
                .coerceIn(-MAX_VELOCITY, MAX_VELOCITY)
        }

        if (params.rippleStrength > 0.12f) {
            val drag = sqrt(deltaX * deltaX + deltaY * deltaY)
            val splashStrength =
                0.04f * params.rippleStrength * (0.45f + min(drag * 45f, 2.0f))
            if (splashStrength > 0.0001f) {
                splash(nx, ny, splashStrength)
            }
        }
    }

    private fun injectShakeEnergy(shake: Float, params: LiquidParams) {
        if (params.rippleStrength <= 0.22f) return
        val sensitivity = params.shakeSensitivity
        val splashStrength =
            0.005f * params.rippleStrength * sensitivity * min(shake * 0.6f, 1.4f)
        splash(nextRandom(), nextRandom(), splashStrength)
    }

    private fun updateJellyGrid(dt: Float, params: LiquidParams, ax: Float, ay: Float) {
        val elasticity = params.elasticity.coerceIn(0.05f, 1f)
        val damping = params.damping.coerceIn(0f, 1f)

        // 1) Independent soft-body harmonic oscillators for each detected region.
        val baseBodyK = 165f + 210f * (1f - elasticity * 0.55f)
        val baseBodyDamp = 2.2f + damping * 8.2f

        val sagX = -tiltX * 0.12f
        val sagY = tiltY * 0.12f
        val sensorForceX = (-ax * 2.7f * params.shakeSensitivity).coerceIn(
            -MAX_SENSOR_FORCE, MAX_SENSOR_FORCE
        )
        val sensorForceY = (ay * 2.7f * params.shakeSensitivity).coerceIn(
            -MAX_SENSOR_FORCE, MAX_SENSOR_FORCE
        )

        // Compute the group's own horizontal center so off-center anime compositions
        // still get perfectly symmetric left (-1) vs right (+1) independent bounce!
        var groupCenterX = 0.5f
        if (regionCount >= 2) {
            var sumCx = 0f
            for (r in 0 until regionCount) sumCx += regionCenterX[r]
            groupCenterX = sumCx / regionCount.toFloat()
        }

        val lagAlpha = min(1f, dt * 10.5f)
        maxDisp = 0f
        maxVel = 0f

        for (r in 0 until regionCount) {
            val k = baseBodyK * regionFreqScale[r]
            val bodyDamp = baseBodyDamp * regionDampScale[r]
            val bodyDampingFactor = exp(-bodyDamp * dt)

            val sideSign = if (regionCount >= 2) {
                val offset = regionCenterX[r] - groupCenterX
                when {
                    offset < -0.02f -> -1.0f
                    offset > 0.02f -> 1.0f
                    else -> if (r % 2 == 0) -1.0f else 1.0f
                }
            } else {
                0f
            }

            val localSagX = sagX * (1f + sideSign * 0.14f)
            val localSagY = sagY + sideSign * tiltX * 0.14f

            // Seesaw coupling: horizontal shake lifts one side while dipping the other;
            // vertical bounce also adds opposite inward/outward sway so L & R visibly separate!
            val asymGain = 1f + sideSign * 0.22f
            val crossForceY = sideSign * sensorForceX * 1.10f
            val crossForceX = -sideSign * sensorForceY * 0.48f

            val bForceX = -k * (bodyDispX[r] - localSagX) + (sensorForceX * asymGain + crossForceX) * 4.8f
            val bForceY = -k * (bodyDispY[r] - localSagY) + (sensorForceY * (1f - sideSign * 0.18f) + crossForceY) * 4.8f

            val vx = ((bodyVelX[r] + bForceX * dt) * bodyDampingFactor)
                .coerceIn(-MAX_VELOCITY, MAX_VELOCITY)
            val vy = ((bodyVelY[r] + bForceY * dt) * bodyDampingFactor)
                .coerceIn(-MAX_VELOCITY, MAX_VELOCITY)
            bodyVelX[r] = vx
            bodyVelY[r] = vy

            val dx = (bodyDispX[r] + vx * dt).coerceIn(-MAX_DISP, MAX_DISP)
            val dy = (bodyDispY[r] + vy * dt).coerceIn(-MAX_DISP, MAX_DISP)
            bodyDispX[r] = dx
            bodyDispY[r] = dy

            bodyLagX[r] += (dx - bodyLagX[r]) * lagAlpha
            bodyLagY[r] += (dy - bodyLagY[r]) * lagAlpha

            // Volume-preserving squash & stretch oscillator (slightly higher frequency than translation).
            val squashK = k * 1.40f
            val squashDrive = (sensorForceY * 1.65f + sideSign * sensorForceX * 1.55f)
            val sqForce = -squashK * bodySquash[r] + squashDrive
            val sqVel = ((bodySquashVel[r] + sqForce * dt) * exp(-(bodyDamp * 1.10f) * dt))
                .coerceIn(-MAX_VELOCITY, MAX_VELOCITY)
            bodySquashVel[r] = sqVel
            val sq = (bodySquash[r] + sqVel * dt).coerceIn(-MAX_SQUASH, MAX_SQUASH)
            bodySquash[r] = sq

            // Local rotational sway oscillator around each region's own center.
            val rotK = k * 1.18f
            val rotDrive = (sideSign * sensorForceY * 1.10f - sensorForceX * 0.85f)
            val rotForce = -rotK * bodyRot[r] + rotDrive
            val rotVel = ((bodyRotVel[r] + rotForce * dt) * exp(-(bodyDamp * 1.05f) * dt))
                .coerceIn(-MAX_VELOCITY, MAX_VELOCITY)
            bodyRotVel[r] = rotVel
            val rot = (bodyRot[r] + rotVel * dt).coerceIn(-MAX_ROT, MAX_ROT)
            bodyRot[r] = rot

            val adx = abs(dx - localSagX)
            val ady = abs(dy - localSagY)
            val asq = abs(sq)
            val arot = abs(rot)
            if (adx > maxDisp) maxDisp = adx
            if (ady > maxDisp) maxDisp = ady
            if (asq > maxDisp) maxDisp = asq
            if (arot > maxDisp) maxDisp = arot
            val avx = abs(vx)
            val avy = abs(vy)
            val asqv = abs(sqVel)
            if (avx > maxVel) maxVel = avx
            if (avy > maxVel) maxVel = avy
            if (asqv > maxVel) maxVel = asqv
        }

        // 2) Smooth local spring mesh with STRICT per-region coupling isolation!
        val anchorK = 75f + 100f * (1f - elasticity * 0.4f)
        val coupleK = 155f + 185f * elasticity
        val dampCoef = 2.6f + damping * 8.5f
        val velocityDamping = exp(-dampCoef * dt)
        val isolate = regionCount >= 2

        for (y in 0 until GRID_H) {
            val row = y * GRID_W
            for (x in 0 until GRID_W) {
                val i = row + x
                val mask = maskGrid[i]
                if (mask <= 0.005f) {
                    forceX[i] = 0f
                    forceY[i] = 0f
                    continue
                }
                val reg = primaryRegion[i]
                val cx = dispX[i]
                val cy = dispY[i]

                var lapX = 0f
                var lapY = 0f
                if (x > 0) {
                    val n = i - 1
                    if (!isolate || primaryRegion[n] == reg) {
                        lapX += dispX[n] - cx
                        lapY += dispY[n] - cy
                    }
                }
                if (x < GRID_W - 1) {
                    val n = i + 1
                    if (!isolate || primaryRegion[n] == reg) {
                        lapX += dispX[n] - cx
                        lapY += dispY[n] - cy
                    }
                }
                if (y > 0) {
                    val n = i - GRID_W
                    if (!isolate || primaryRegion[n] == reg) {
                        lapX += dispX[n] - cx
                        lapY += dispY[n] - cy
                    }
                }
                if (y < GRID_H - 1) {
                    val n = i + GRID_W
                    if (!isolate || primaryRegion[n] == reg) {
                        lapX += dispX[n] - cx
                        lapY += dispY[n] - cy
                    }
                }

                forceX[i] = (-anchorK * cx + coupleK * lapX) * mask
                forceY[i] = (-anchorK * cy + coupleK * lapY) * mask
            }
        }

        for (i in 0 until GRID_POINTS) {
            if (maskGrid[i] <= 0.005f) {
                dispX[i] = 0f
                dispY[i] = 0f
                velX[i] = 0f
                velY[i] = 0f
                continue
            }

            var vx = (velX[i] + forceX[i] * dt) * velocityDamping
            var vy = (velY[i] + forceY[i] * dt) * velocityDamping
            if (vx > MAX_VELOCITY) vx = MAX_VELOCITY
            if (vx < -MAX_VELOCITY) vx = -MAX_VELOCITY
            if (vy > MAX_VELOCITY) vy = MAX_VELOCITY
            if (vy < -MAX_VELOCITY) vy = -MAX_VELOCITY
            velX[i] = vx
            velY[i] = vy

            var nx = dispX[i] + vx * dt
            var ny = dispY[i] + vy * dt
            if (nx > MAX_DISP) {
                nx = MAX_DISP
                if (vx > 0f) velX[i] = 0f
            } else if (nx < -MAX_DISP) {
                nx = -MAX_DISP
                if (vx < 0f) velX[i] = 0f
            }
            if (ny > MAX_DISP) {
                ny = MAX_DISP
                if (vy > 0f) velY[i] = 0f
            } else if (ny < -MAX_DISP) {
                ny = -MAX_DISP
                if (vy < 0f) velY[i] = 0f
            }
            dispX[i] = nx
            dispY[i] = ny

            val adx = abs(nx)
            val ady = abs(ny)
            if (adx > maxDisp) maxDisp = adx
            if (ady > maxDisp) maxDisp = ady
            val avx = abs(velX[i])
            val avy = abs(velY[i])
            if (avx > maxVel) maxVel = avx
            if (avy > maxVel) maxVel = avy
        }
    }

    private fun updateRippleField(dt: Float, params: LiquidParams) {
        val speed = 0.185f * (dt * 120f).coerceIn(0.55f, 1.55f)
        val damping = exp(-(1.05f + params.damping * 2.4f) * dt)
        maxRipple = 0f

        for (y in 1 until RIPPLE_H - 1) {
            val row = y * RIPPLE_W
            for (x in 1 until RIPPLE_W - 1) {
                val i = row + x
                val lap =
                    hCurr[i - 1] + hCurr[i + 1] + hCurr[i - RIPPLE_W] + hCurr[i + RIPPLE_W] -
                        4f * hCurr[i]
                val velocity = (hCurr[i] - hPrev[i]) * damping
                var next = hCurr[i] + velocity + lap * speed
                next *= rippleMask[i]
                if (next > MAX_RIPPLE) next = MAX_RIPPLE
                if (next < -MAX_RIPPLE) next = -MAX_RIPPLE
                hNext[i] = next
                val a = abs(next)
                if (a > maxRipple) maxRipple = a
            }
        }

        val top = 0
        val bottom = (RIPPLE_H - 1) * RIPPLE_W
        for (x in 0 until RIPPLE_W) {
            hNext[top + x] = 0f
            hNext[bottom + x] = 0f
        }
        for (y in 0 until RIPPLE_H) {
            hNext[y * RIPPLE_W] = 0f
            hNext[y * RIPPLE_W + RIPPLE_W - 1] = 0f
        }

        val recycle = hPrev
        hPrev = hCurr
        hCurr = hNext
        hNext = recycle
    }

    private fun splash(normX: Float, normY: Float, strength: Float) {
        if (strength <= 0f) return
        val cx = normX.coerceIn(0f, 1f) * (RIPPLE_W - 1)
        val cy = normY.coerceIn(0f, 1f) * (RIPPLE_H - 1)
        val radius = 6.2f
        val sigma2 = 2f * 2.3f * 2.3f
        val x0 = max(1, (cx - radius).toInt())
        val x1 = min(RIPPLE_W - 2, (cx + radius).toInt())
        val y0 = max(1, (cy - radius).toInt())
        val y1 = min(RIPPLE_H - 2, (cy + radius).toInt())
        for (yy in y0..y1) {
            val row = yy * RIPPLE_W
            for (xx in x0..x1) {
                val ddx = xx - cx
                val ddy = yy - cy
                val dist2 = ddx * ddx + ddy * ddy
                if (dist2 > radius * radius) continue
                val i = row + xx
                val mask = rippleMask[i]
                if (mask <= 0.01f) continue
                val falloff = exp(-dist2 / sigma2) * mask
                var next = hCurr[i] + strength * falloff
                if (next > MAX_RIPPLE) next = MAX_RIPPLE
                if (next < -MAX_RIPPLE) next = -MAX_RIPPLE
                hCurr[i] = next
            }
        }
    }

    // ------------------------------------------------------------------- mask

    fun updateMaskWeights(maskBitmap: Bitmap) {
        val width = maskBitmap.width
        val height = maskBitmap.height
        if (width <= 0 || height <= 0) return
        val expected = width * height
        if (maskPixels.size < expected) maskPixels = IntArray(expected)
        val pixels = maskPixels
        val ok = runCatching {
            maskBitmap.getPixels(pixels, 0, width, 0, 0, width, height)
        }.isSuccess
        if (!ok) return

        for (gy in 0 until GRID_H) {
            val py = (((gy + 0.5f) / GRID_H) * height).toInt().coerceIn(0, height - 1)
            val row = py * width
            val gridRow = gy * GRID_W
            for (gx in 0 until GRID_W) {
                val px = (((gx + 0.5f) / GRID_W) * width).toInt().coerceIn(0, width - 1)
                val color = pixels[row + px]
                val value = ((color shr 16) and 0xFF) / 255f
                val i = gridRow + gx
                rawMaskGrid[i] = value
                maskGrid[i] = value
                if (value <= 0.01f) {
                    dispX[i] = 0f
                    dispY[i] = 0f
                    velX[i] = 0f
                    velY[i] = 0f
                }
            }
        }

        // Gentle smoothing on the 40x64 mask preserves crisp lobe separation while keeping edges plush.
        smoothGridInPlace(maskGrid, 2)

        // Segment independent regions & update visual region metadata.
        rebuildIndependentRegions()

        for (ry in 0 until RIPPLE_H) {
            val py = (((ry + 0.5f) / RIPPLE_H) * height).toInt().coerceIn(0, height - 1)
            val row = py * width
            val gridRow = ry * RIPPLE_W
            for (rx in 0 until RIPPLE_W) {
                val px = (((rx + 0.5f) / RIPPLE_W) * width).toInt().coerceIn(0, width - 1)
                val color = pixels[row + px]
                val value = ((color shr 16) and 0xFF) / 255f
                val i = gridRow + rx
                rippleMask[i] = value
                if (value <= 0.01f) hCurr[i] = 0f
            }
        }

        isActive = true
        quietTime = 0f
        wakeRequested = true
    }

    private fun smoothGridInPlace(grid: FloatArray, passes: Int) {
        repeat(passes) {
            for (gy in 0 until GRID_H) {
                val row = gy * GRID_W
                for (gx in 0 until GRID_W) {
                    val i = row + gx
                    val l = if (gx > 0) grid[i - 1] else grid[i]
                    val r = if (gx < GRID_W - 1) grid[i + 1] else grid[i]
                    val u = if (gy > 0) grid[i - GRID_W] else grid[i]
                    val d = if (gy < GRID_H - 1) grid[i + GRID_W] else grid[i]
                    maskScratch[i] = grid[i] * 0.48f + (l + r + u + d) * 0.13f
                }
            }
            System.arraycopy(maskScratch, 0, grid, 0, GRID_POINTS)
        }
    }

    private fun rebuildIndependentRegions() {
        bfsLabels.fill(-1)
        primaryRegion.fill(-1)
        var found = 0
        var activeCells = 0
        val compSizes = IntArray(64)
        val compSumX = FloatArray(64)
        val compSumY = FloatArray(64)
        val compMinX = IntArray(64) { GRID_W }
        val compMaxX = IntArray(64) { -1 }
        val compMinY = IntArray(64) { GRID_H }
        val compMaxY = IntArray(64) { -1 }

        for (i in 0 until GRID_POINTS) {
            if (rawMaskGrid[i] <= 0.22f) continue
            activeCells++
            if (bfsLabels[i] != -1) continue
            val label = found
            if (label >= compSizes.size) break
            found++

            var head = 0
            var tail = 0
            bfsLabels[i] = label
            bfsQueue[tail++] = i
            while (head < tail) {
                val cur = bfsQueue[head++]
                val cx = cur % GRID_W
                val cy = cur / GRID_W
                compSizes[label]++
                compSumX[label] += cx / (GRID_W - 1f)
                compSumY[label] += cy / (GRID_H - 1f)
                if (cx < compMinX[label]) compMinX[label] = cx
                if (cx > compMaxX[label]) compMaxX[label] = cx
                if (cy < compMinY[label]) compMinY[label] = cy
                if (cy > compMaxY[label]) compMaxY[label] = cy

                if (cx > 0) {
                    val n = cur - 1
                    if (bfsLabels[n] == -1 && rawMaskGrid[n] > 0.22f) {
                        bfsLabels[n] = label
                        bfsQueue[tail++] = n
                    }
                }
                if (cx < GRID_W - 1) {
                    val n = cur + 1
                    if (bfsLabels[n] == -1 && rawMaskGrid[n] > 0.22f) {
                        bfsLabels[n] = label
                        bfsQueue[tail++] = n
                    }
                }
                if (cy > 0) {
                    val n = cur - GRID_W
                    if (bfsLabels[n] == -1 && rawMaskGrid[n] > 0.22f) {
                        bfsLabels[n] = label
                        bfsQueue[tail++] = n
                    }
                }
                if (cy < GRID_H - 1) {
                    val n = cur + GRID_W
                    if (bfsLabels[n] == -1 && rawMaskGrid[n] > 0.22f) {
                        bfsLabels[n] = label
                        bfsQueue[tail++] = n
                    }
                }
            }
        }

        for (r in 0 until MAX_REGIONS) regionMasks[r].fill(0f)

        val coverage = activeCells.toFloat() / GRID_POINTS.toFloat()
        if (found == 0 || coverage > 0.58f) {
            regionCount = 1
            System.arraycopy(maskGrid, 0, regionMasks[0], 0, GRID_POINTS)
            for (i in 0 until GRID_POINTS) {
                if (maskGrid[i] > 0.01f) primaryRegion[i] = 0
            }
            regionCenterX[0] = 0.5f
            regionCenterY[0] = 0.5f
            regionRadiusX[0] = 0.45f
            regionRadiusY[0] = 0.45f
            regionFreqScale[0] = 1f
            regionDampScale[0] = 1f
            publishedRegions = emptyList()
            return
        }

        if (found == 1) {
            // Check if a single localized region is actually two touching left/right lobes
            // (either figure-8 valley OR horizontally wide oval painted across both sides).
            colProfile.fill(0f)
            val minX = compMinX[0]
            val maxX = compMaxX[0]
            val minY = compMinY[0]
            val maxY = compMaxY[0]
            for (y in minY..maxY) {
                val row = y * GRID_W
                for (x in minX..maxX) {
                    val v = rawMaskGrid[row + x]
                    if (v > 0.18f) colProfile[x] += v
                }
            }
            val spanX = maxX - minX + 1
            val spanY = maxY - minY + 1
            val widthNorm = spanX.toFloat() / GRID_W.toFloat()
            val heightNorm = spanY.toFloat() / GRID_H.toFloat()

            var splitX = -1
            if (spanX >= 8) {
                val midStart = minX + max(2, spanX / 5)
                val midEnd = maxX - max(2, spanX / 5)
                var valleyX = (minX + maxX) / 2
                var valleyVal = Float.MAX_VALUE
                for (x in midStart..midEnd) {
                    if (colProfile[x] < valleyVal) {
                        valleyVal = colProfile[x]
                        valleyX = x
                    }
                }
                var leftPeak = 0f
                for (x in minX until valleyX) leftPeak = max(leftPeak, colProfile[x])
                var rightPeak = 0f
                for (x in (valleyX + 1)..maxX) rightPeak = max(rightPeak, colProfile[x])
                val hasValley = valleyVal < min(leftPeak, rightPeak) * 0.90f
                // Also split horizontally wide localized chest regions (aspect > 1.15 on screen).
                val isWidePair = widthNorm > heightNorm * 1.15f && widthNorm > 0.22f
                if (hasValley || isWidePair) {
                    splitX = valleyX
                }
            }

            if (splitX > 0) {
                regionCount = 2
                for (y in 0 until GRID_H) {
                    val row = y * GRID_W
                    for (x in 0 until GRID_W) {
                        val i = row + x
                        val v = rawMaskGrid[i]
                        if (v <= 0.01f) continue
                        if (x < splitX) {
                            regionMasks[0][i] = v
                            primaryRegion[i] = 0
                        } else if (x > splitX) {
                            regionMasks[1][i] = v
                            primaryRegion[i] = 1
                        } else {
                            // Keep a narrow 1-cell softened seam without cross-coupling.
                            regionMasks[0][i] = v * 0.45f
                            regionMasks[1][i] = v * 0.45f
                            primaryRegion[i] = -1
                        }
                    }
                }
                smoothGridInPlace(regionMasks[0], 1)
                smoothGridInPlace(regionMasks[1], 1)
                computeRegionGeometry(0)
                computeRegionGeometry(1)
                // Distinct organic L/R resonance frequencies & damping for visible independent bounce!
                regionFreqScale[0] = 0.88f
                regionFreqScale[1] = 1.13f
                regionDampScale[0] = 0.94f
                regionDampScale[1] = 1.06f
                publishRegionSummaries()
                return
            }

            // Single non-split lobe.
            regionCount = 1
            System.arraycopy(maskGrid, 0, regionMasks[0], 0, GRID_POINTS)
            for (i in 0 until GRID_POINTS) {
                if (maskGrid[i] > 0.01f) primaryRegion[i] = 0
            }
            computeRegionGeometry(0)
            regionFreqScale[0] = 1f
            regionDampScale[0] = 1f
            publishRegionSummaries()
            return
        }

        // Multiple separate islands detected: ignore tiny stray brush specks (< 6 cells).
        val valid = IntArray(found)
        var validCount = 0
        for (c in 0 until found) {
            if (compSizes[c] >= 6) {
                valid[validCount++] = c
            }
        }
        if (validCount == 0) {
            valid[0] = 0
            validCount = 1
        }

        // Sort descending by size and keep top MAX_REGIONS.
        for (a in 1 until validCount) {
            val key = valid[a]
            var b = a - 1
            while (b >= 0 && compSizes[valid[b]] < compSizes[key]) {
                valid[b + 1] = valid[b]
                b--
            }
            valid[b + 1] = key
        }
        val keep = min(validCount, MAX_REGIONS)
        val keptLabels = IntArray(keep) { valid[it] }

        // Sort kept labels left-to-right by centroid X for stable oscillator assignment.
        for (a in 1 until keep) {
            val key = keptLabels[a]
            val keyCx = compSumX[key] / max(1, compSizes[key])
            var b = a - 1
            while (b >= 0 && (compSumX[keptLabels[b]] / max(1, compSizes[keptLabels[b]])) > keyCx) {
                keptLabels[b + 1] = keptLabels[b]
                b--
            }
            keptLabels[b + 1] = key
        }

        regionCount = keep
        for (r in 0 until keep) {
            val lbl = keptLabels[r]
            val sz = max(1, compSizes[lbl])
            for (i in 0 until GRID_POINTS) {
                if (bfsLabels[i] == lbl) {
                    regionMasks[r][i] = rawMaskGrid[i]
                    primaryRegion[i] = r
                }
            }
            smoothGridInPlace(regionMasks[r], 1)
            computeRegionGeometry(r)

            val massBias = (1.06f - (sz.toFloat() / 160f).coerceIn(0f, 0.14f))
            val pairSpread = if (r % 2 == 0) 0.88f else 1.13f
            regionFreqScale[r] = massBias * pairSpread
            regionDampScale[r] = if (r % 2 == 0) 0.94f else 1.06f
        }
        publishRegionSummaries()
    }

    private fun computeRegionGeometry(r: Int) {
        val mask = regionMasks[r]
        var sumW = 0f
        var sumX = 0f
        var sumY = 0f
        var minX = GRID_W
        var maxX = -1
        var minY = GRID_H
        var maxY = -1
        for (y in 0 until GRID_H) {
            val row = y * GRID_W
            for (x in 0 until GRID_W) {
                val w = mask[row + x]
                if (w > 0.15f) {
                    sumW += w
                    sumX += (x / (GRID_W - 1f)) * w
                    sumY += (y / (GRID_H - 1f)) * w
                    if (x < minX) minX = x
                    if (x > maxX) maxX = x
                    if (y < minY) minY = y
                    if (y > maxY) maxY = y
                }
            }
        }
        if (sumW > 0.001f) {
            regionCenterX[r] = (sumX / sumW).coerceIn(0.05f, 0.95f)
            regionCenterY[r] = (sumY / sumW).coerceIn(0.05f, 0.95f)
            regionRadiusX[r] = max(0.05f, (maxX - minX + 1) / (2f * GRID_W))
            regionRadiusY[r] = max(0.04f, (maxY - minY + 1) / (2f * GRID_H))
        } else {
            regionCenterX[r] = 0.5f
            regionCenterY[r] = 0.5f
            regionRadiusX[r] = 0.12f
            regionRadiusY[r] = 0.12f
        }
    }

    private fun publishRegionSummaries() {
        val list = ArrayList<RegionInfo>(regionCount)
        for (r in 0 until regionCount) {
            list.add(
                RegionInfo(
                    id = r + 1,
                    centerX = regionCenterX[r],
                    centerY = regionCenterY[r],
                    radiusX = regionRadiusX[r],
                    radiusY = regionRadiusY[r]
                )
            )
        }
        publishedRegions = list
    }

    // ------------------------------------------------------------------ output

    fun getDisplaceBuffer(): ByteBuffer = displaceBuffer

    fun getRippleBuffer(): ByteBuffer = rippleBuffer

    private fun packBuffers() {
        var p = 0
        val count = regionCount
        for (y in 0 until GRID_H) {
            val row = y * GRID_W
            val py = y / (GRID_H - 1f)
            val primaryW = 0.78f + 0.22f * py
            val lagW = 0.22f - 0.22f * py
            for (x in 0 until GRID_W) {
                val i = row + x
                val px = x / (GRID_W - 1f)
                var sumX = 0f
                var sumY = 0f
                var weightSum = 0f

                for (r in 0 until count) {
                    val rw = regionMasks[r][i]
                    if (rw > 0.003f) {
                        val relX = ((px - regionCenterX[r]) / max(0.05f, regionRadiusX[r]))
                            .coerceIn(-1.2f, 1.2f)
                        val relY = ((py - regionCenterY[r]) / max(0.04f, regionRadiusY[r]))
                            .coerceIn(-1.2f, 1.2f)

                        // Volume-preserving squash & stretch + local rotational sway around lobe center!
                        val sq = bodySquash[r]
                        val rot = bodyRot[r]
                        val sqX = relX * sq * 0.26f
                        val sqY = -relY * sq * 0.30f
                        val rotX = -relY * rot * 0.18f
                        val rotY = relX * rot * 0.18f

                        val bx = (bodyDispX[r] * primaryW + bodyLagX[r] * lagW) + sqX + rotX
                        val by = (bodyDispY[r] * primaryW + bodyLagY[r] * lagW) + sqY + rotY
                        sumX += bx * rw
                        sumY += by * rw
                        weightSum += rw
                    }
                }

                val w = maskGrid[i]
                val smoothW = w * w * (3f - 2f * w)
                val bodyX = if (weightSum > 0.001f) sumX / max(1f, weightSum) else 0f
                val bodyY = if (weightSum > 0.001f) sumY / max(1f, weightSum) else 0f
                val totalX = (bodyX + dispX[i] * smoothW).coerceIn(-1f, 1f)
                val totalY = (bodyY + dispY[i] * smoothW).coerceIn(-1f, 1f)

                val rByte = (0.5f + totalX * 0.5f).coerceIn(0f, 1f)
                val gByte = (0.5f + totalY * 0.5f).coerceIn(0f, 1f)
                displaceBytes[p++] = (rByte * 255f + 0.5f).toInt().toByte()
                displaceBytes[p++] = (gByte * 255f + 0.5f).toInt().toByte()
                displaceBytes[p++] = 128.toByte()
                displaceBytes[p++] = 255.toByte()
            }
        }

        for (i in 0 until RIPPLE_POINTS) {
            val v = (0.5f + hCurr[i] * 0.5f).coerceIn(0f, 1f)
            rippleBytes[i] = (v * 255f + 0.5f).toInt().toByte()
        }
        uploadBuffers()
    }

    private fun uploadBuffers() {
        displaceBuffer.clear()
        displaceBuffer.put(displaceBytes)
        displaceBuffer.position(0)
        rippleBuffer.clear()
        rippleBuffer.put(rippleBytes)
        rippleBuffer.position(0)
    }

    private fun nextRandom(): Float {
        randomState = randomState * 1664525 + 1013904223
        return ((randomState ushr 8) and 0xFFFFFF) / 16777215f
    }
}

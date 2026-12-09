package com.liquidwallpaper.app.engine

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Sensor bridge with graceful fallbacks:
 *  - prefers TYPE_LINEAR_ACCELERATION + TYPE_GRAVITY
 *  - falls back to a high-pass / low-pass filtered TYPE_ACCELEROMETER
 *
 * Callbacks are delivered on the supplied [Handler] (the GL thread in the
 * wallpaper service) and invoke [onWakeNeeded] only for meaningful motion.
 */
class LiquidSensorController(
    context: Context,
    private val handler: Handler,
    private val onSample: (ax: Float, ay: Float, tiltX: Float, tiltY: Float) -> Unit,
    private val onWakeNeeded: () -> Unit
) : SensorEventListener {

    companion object {
        private const val GRAVITY_EARTH = 9.80665f
        private const val LINEAR_DEADZONE = 0.30f
        private const val WAKE_ACCEL = 0.55f
        private const val WAKE_TILT = 0.03f
        private const val WAKE_COOLDOWN_NS = 90_000_000L
    }

    private val sensorManager: SensorManager? =
        context.applicationContext.getSystemService(Context.SENSOR_SERVICE) as? SensorManager

    private val linearSensor: Sensor? =
        sensorManager?.getDefaultSensor(Sensor.TYPE_LINEAR_ACCELERATION)
    private val gravitySensor: Sensor? =
        sensorManager?.getDefaultSensor(Sensor.TYPE_GRAVITY)
    private val accelerometerSensor: Sensor? =
        sensorManager?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)

    private var started = false
    private var hasLowPass = false
    private var tiltReady = false

    private val lowPass = FloatArray(3)
    private var linearSmoothX = 0f
    private var linearSmoothY = 0f
    private var tiltSmoothX = 0f
    private var tiltSmoothY = 0f
    private var lastWakeTiltX = 0f
    private var lastWakeTiltY = 0f
    private var lastWakeNanos = 0L

    val isAvailable: Boolean
        get() = sensorManager != null &&
            (linearSensor != null || gravitySensor != null || accelerometerSensor != null)

    fun start() {
        if (started) return
        val manager = sensorManager ?: return
        started = true

        linearSensor?.let {
            runCatching {
                manager.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME, handler)
            }
        }
        gravitySensor?.let {
            runCatching {
                manager.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME, handler)
            }
        }
        if (linearSensor == null || gravitySensor == null) {
            accelerometerSensor?.let {
                runCatching {
                    manager.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME, handler)
                }
            }
        }
    }

    fun stop() {
        if (!started) return
        started = false
        runCatching { sensorManager?.unregisterListener(this) }
    }

    fun release() {
        stop()
    }

    override fun onSensorChanged(event: SensorEvent) {
        val values = event.values
        when (event.sensor.type) {
            Sensor.TYPE_LINEAR_ACCELERATION -> {
                if (values.size >= 2) emit(values[0], values[1], tiltReady)
            }

            Sensor.TYPE_GRAVITY -> {
                if (values.size >= 3) {
                    updateTilt(values[0], values[2])
                    tiltReady = true
                    onSample(0f, 0f, tiltSmoothX, tiltSmoothY)
                    maybeWake(0f)
                }
            }

            Sensor.TYPE_ACCELEROMETER -> {
                if (values.size < 3) return
                if (!hasLowPass) {
                    lowPass[0] = values[0]
                    lowPass[1] = values[1]
                    lowPass[2] = values[2]
                    hasLowPass = true
                } else {
                    lowPass[0] += (values[0] - lowPass[0]) * 0.14f
                    lowPass[1] += (values[1] - lowPass[1]) * 0.14f
                    lowPass[2] += (values[2] - lowPass[2]) * 0.14f
                }

                if (gravitySensor == null) {
                    updateTilt(lowPass[0], lowPass[2])
                    tiltReady = true
                }

                if (linearSensor == null) {
                    // High-pass filter: instantaneous acceleration minus gravity.
                    emit(
                        values[0] - lowPass[0],
                        values[1] - lowPass[1],
                        tiltReady
                    )
                } else if (gravitySensor == null) {
                    onSample(0f, 0f, tiltSmoothX, tiltSmoothY)
                    maybeWake(0f)
                }
            }
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    private fun updateTilt(gravityX: Float, gravityZ: Float) {
        val nx = (gravityX / GRAVITY_EARTH).coerceIn(-1f, 1f)
        val ny = (-gravityZ / GRAVITY_EARTH).coerceIn(-1f, 1f)
        tiltSmoothX += (nx - tiltSmoothX) * 0.18f
        tiltSmoothY += (ny - tiltSmoothY) * 0.18f
    }

    private fun emit(ax: Float, ay: Float, tiltValid: Boolean) {
        val safeAx = if (ax.isFinite()) ax else 0f
        val safeAy = if (ay.isFinite()) ay else 0f
        linearSmoothX += (safeAx - linearSmoothX) * 0.35f
        linearSmoothY += (safeAy - linearSmoothY) * 0.35f

        val magnitude = sqrt(linearSmoothX * linearSmoothX + linearSmoothY * linearSmoothY)
        val gatedX = if (magnitude > LINEAR_DEADZONE) linearSmoothX else 0f
        val gatedY = if (magnitude > LINEAR_DEADZONE) linearSmoothY else 0f

        if (!tiltReady && tiltValid) tiltReady = true
        onSample(gatedX, gatedY, tiltSmoothX, tiltSmoothY)
        maybeWake(magnitude)
    }

    private fun maybeWake(magnitude: Float) {
        val now = System.nanoTime()
        val tiltChanged =
            abs(tiltSmoothX - lastWakeTiltX) > WAKE_TILT ||
                abs(tiltSmoothY - lastWakeTiltY) > WAKE_TILT
        val shouldWake = magnitude > WAKE_ACCEL || tiltChanged
        if (shouldWake && now - lastWakeNanos > WAKE_COOLDOWN_NS) {
            lastWakeNanos = now
            lastWakeTiltX = tiltSmoothX
            lastWakeTiltY = tiltSmoothY
            onWakeNeeded()
        }
    }
}

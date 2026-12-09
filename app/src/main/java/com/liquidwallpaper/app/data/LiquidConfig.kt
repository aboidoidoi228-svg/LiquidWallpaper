package com.liquidwallpaper.app.data

import org.json.JSONObject

/**
 * Built-in liquid presets. Values are normalised 0..1 unless noted otherwise.
 */
enum class LiquidPreset(
    val id: String,
    val label: String,
    val elasticity: Float,
    val damping: Float,
    val shakeSensitivity: Float,
    val rippleStrength: Float,
    val glassRefraction: Float
) {
    JELLY("jelly", "果冻捏捏", 0.62f, 0.28f, 0.72f, 0.08f, 0.12f),
    WATER("water", "清澈水波", 0.40f, 0.22f, 0.65f, 0.85f, 0.55f),
    LIQUID_GLASS("glass", "液态玻璃", 0.32f, 0.45f, 0.55f, 0.30f, 0.88f);

    companion object {
        fun fromId(id: String?): LiquidPreset =
            entries.firstOrNull { it.id == id } ?: JELLY
    }
}

/**
 * Persisted liquid wallpaper parameters.
 */
data class LiquidParams(
    val presetId: String = LiquidPreset.JELLY.id,
    val elasticity: Float = LiquidPreset.JELLY.elasticity,
    val damping: Float = LiquidPreset.JELLY.damping,
    val shakeSensitivity: Float = LiquidPreset.JELLY.shakeSensitivity,
    val rippleStrength: Float = LiquidPreset.JELLY.rippleStrength,
    val glassRefraction: Float = LiquidPreset.JELLY.glassRefraction,
    val maxFps: Int = 120,
    val autoSleep: Boolean = true,
    val fitCenter: Boolean = false,
    val wallpaperVersion: Long = 0L,
    val maskVersion: Long = 0L
) {
    val preset: LiquidPreset
        get() = LiquidPreset.fromId(presetId)

    fun withPreset(preset: LiquidPreset): LiquidParams = copy(
        presetId = preset.id,
        elasticity = preset.elasticity,
        damping = preset.damping,
        shakeSensitivity = preset.shakeSensitivity,
        rippleStrength = preset.rippleStrength,
        glassRefraction = preset.glassRefraction
    )

    fun toJson(): JSONObject = JSONObject().apply {
        put(KEY_PRESET_ID, presetId)
        put(KEY_ELASTICITY, elasticity.toDouble())
        put(KEY_DAMPING, damping.toDouble())
        put(KEY_SHAKE, shakeSensitivity.toDouble())
        put(KEY_RIPPLE, rippleStrength.toDouble())
        put(KEY_GLASS, glassRefraction.toDouble())
        put(KEY_MAX_FPS, maxFps)
        put(KEY_AUTO_SLEEP, autoSleep)
        put(KEY_FIT_CENTER, fitCenter)
        put(KEY_WALLPAPER_VERSION, wallpaperVersion)
        put(KEY_MASK_VERSION, maskVersion)
    }

    fun toJsonString(): String = toJson().toString()

    companion object {
        private const val KEY_PRESET_ID = "presetId"
        private const val KEY_ELASTICITY = "elasticity"
        private const val KEY_DAMPING = "damping"
        private const val KEY_SHAKE = "shakeSensitivity"
        private const val KEY_RIPPLE = "rippleStrength"
        private const val KEY_GLASS = "glassRefraction"
        private const val KEY_MAX_FPS = "maxFps"
        private const val KEY_AUTO_SLEEP = "autoSleep"
        private const val KEY_FIT_CENTER = "fitCenter"
        private const val KEY_WALLPAPER_VERSION = "wallpaperVersion"
        private const val KEY_MASK_VERSION = "maskVersion"

        fun default(): LiquidParams = LiquidParams()

        fun fromJson(json: String?): LiquidParams {
            if (json.isNullOrBlank()) return default()
            return runCatching {
                val obj = JSONObject(json)
                val preset = LiquidPreset.fromId(obj.optString(KEY_PRESET_ID, LiquidPreset.JELLY.id))
                LiquidParams(
                    presetId = preset.id,
                    elasticity = obj.optDouble(KEY_ELASTICITY, preset.elasticity.toDouble())
                        .toFloat().coerceIn(0f, 1f),
                    damping = obj.optDouble(KEY_DAMPING, preset.damping.toDouble())
                        .toFloat().coerceIn(0f, 1f),
                    shakeSensitivity = obj.optDouble(KEY_SHAKE, preset.shakeSensitivity.toDouble())
                        .toFloat().coerceIn(0f, 1f),
                    rippleStrength = obj.optDouble(KEY_RIPPLE, preset.rippleStrength.toDouble())
                        .toFloat().coerceIn(0f, 1f),
                    glassRefraction = obj.optDouble(KEY_GLASS, preset.glassRefraction.toDouble())
                        .toFloat().coerceIn(0f, 1f),
                    maxFps = if (obj.optInt(KEY_MAX_FPS, 120) <= 60) 60 else 120,
                    autoSleep = obj.optBoolean(KEY_AUTO_SLEEP, true),
                    fitCenter = obj.optBoolean(KEY_FIT_CENTER, false),
                    wallpaperVersion = obj.optLong(KEY_WALLPAPER_VERSION, 0L),
                    maskVersion = obj.optLong(KEY_MASK_VERSION, 0L)
                )
            }.getOrElse { default() }
        }
    }
}

/** Applies one preset while keeping storage versions and playback preferences untouched. */
fun applyPreset(preset: LiquidPreset): LiquidParams =
    LiquidParams.default().withPreset(preset)

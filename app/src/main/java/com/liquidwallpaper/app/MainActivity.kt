package com.liquidwallpaper.app

import android.app.WallpaperManager
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ApplicationInfo
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.View
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.updateLayoutParams
import androidx.lifecycle.lifecycleScope
import com.google.android.material.slider.Slider
import com.liquidwallpaper.app.data.LiquidParams
import com.liquidwallpaper.app.data.LiquidPreset
import com.liquidwallpaper.app.data.LiquidStorage
import com.liquidwallpaper.app.databinding.ActivityMainBinding
import com.liquidwallpaper.app.engine.LiquidPhysicsEngine
import com.liquidwallpaper.app.ui.LiquidPreviewView
import com.liquidwallpaper.app.wallpaper.LiquidWallpaperService
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : AppCompatActivity() {

    private enum class ActiveSheet { DOCK, TUNE, MASK, SETTINGS }
    private enum class TuneParam { ELASTICITY, DAMPING, SHAKE, RIPPLE, GLASS }

    private lateinit var binding: ActivityMainBinding
    private lateinit var storage: LiquidStorage

    private val handler = Handler(Looper.getMainLooper())
    private val ioExecutor = Executors.newSingleThreadExecutor()

    private var params: LiquidParams = LiquidParams.default()
    private var uiReady = false
    private var applyingUi = false

    private var activeSheet = ActiveSheet.DOCK
    private var activeTuneParam = TuneParam.ELASTICITY
    private var editingFeather = false
    private var pureFullscreen = false
    private var paintingFaded = false

    private var maskOverlayVisible = true
    private var erasing = false
    private var brushSizeNorm = 0.055f
    private var feather = 0.60f
    private var pickingImage = false
    private var maskDirtyForSave = false
    private var detectedRegions: List<LiquidPhysicsEngine.RegionInfo> = emptyList()
    private var debugSimReceiver: BroadcastReceiver? = null

    private val saveParamsRunnable = Runnable { storage.saveParams(params) }
    private val saveMaskRunnable = Runnable { persistMaskNow() }

    private val pickImageLauncher =
        registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
            if (uri == null) return@registerForActivityResult
            importWallpaper(uri)
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        storage = LiquidStorage(this)

        setupEdgeToEdge()
        setupTopBar()
        setupDock()
        setupTuneSheet()
        setupMaskSheet()
        setupSettingsSheet()
        setupPreviewListener()

        params = storage.loadParams()
        applyParamsToUi()
        applyMaskSlidersToPreview()
        binding.previewView.applyParams(params)
        uiReady = true
        showSheet(ActiveSheet.DOCK, animate = false)
        registerDebugSimReceiverIfDebuggable()
    }

    // ------------------------------------------------------------------ setup

    private fun setupEdgeToEdge() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, binding.root).apply {
            isAppearanceLightStatusBars = false
            isAppearanceLightNavigationBars = false
        }

        val topBase = (binding.topBar.layoutParams as android.view.ViewGroup.MarginLayoutParams).topMargin
        val topHorizontal = (binding.topBar.layoutParams as android.view.ViewGroup.MarginLayoutParams).marginStart
        val bottomBase = (binding.bottomPanel.layoutParams as android.view.ViewGroup.MarginLayoutParams).bottomMargin
        val bottomHorizontal = (binding.bottomPanel.layoutParams as android.view.ViewGroup.MarginLayoutParams).marginStart
        val restoreBottomBase = (binding.btnRestoreUi.layoutParams as android.view.ViewGroup.MarginLayoutParams).bottomMargin

        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { _, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            binding.topBar.updateLayoutParams<android.view.ViewGroup.MarginLayoutParams> {
                topMargin = topBase + bars.top
                marginStart = topHorizontal + bars.left
                marginEnd = topHorizontal + bars.right
            }
            binding.bottomPanel.updateLayoutParams<android.view.ViewGroup.MarginLayoutParams> {
                bottomMargin = bottomBase + bars.bottom
                marginStart = bottomHorizontal + bars.left
                marginEnd = bottomHorizontal + bars.right
            }
            binding.btnRestoreUi.updateLayoutParams<android.view.ViewGroup.MarginLayoutParams> {
                bottomMargin = restoreBottomBase + bars.bottom
            }
            insets
        }
        ViewCompat.requestApplyInsets(binding.root)
    }

    private fun setupTopBar() {
        binding.btnSetWallpaper.setOnClickListener { openLiveWallpaperPicker() }
        binding.btnPureMode.setOnClickListener { setPureFullscreen(true) }
        binding.statusPill.setOnClickListener { setPureFullscreen(!pureFullscreen) }
        binding.btnRestoreUi.setOnClickListener { setPureFullscreen(false) }
    }

    private fun setupDock() {
        binding.dockPickImage.setOnClickListener {
            if (!pickingImage) pickImageLauncher.launch("image/*")
        }
        binding.dockMask.setOnClickListener { showSheet(ActiveSheet.MASK) }
        binding.dockTune.setOnClickListener { showSheet(ActiveSheet.TUNE) }
        binding.dockSettings.setOnClickListener { showSheet(ActiveSheet.SETTINGS) }
    }

    private fun setupTuneSheet() {
        binding.btnTuneDone.setOnClickListener { showSheet(ActiveSheet.DOCK) }

        binding.presetJelly.setOnClickListener { selectPreset(LiquidPreset.JELLY) }
        binding.presetWater.setOnClickListener { selectPreset(LiquidPreset.WATER) }
        binding.presetGlass.setOnClickListener { selectPreset(LiquidPreset.LIQUID_GLASS) }

        binding.tabElasticity.setOnClickListener { selectTuneParam(TuneParam.ELASTICITY) }
        binding.tabDamping.setOnClickListener { selectTuneParam(TuneParam.DAMPING) }
        binding.tabShake.setOnClickListener { selectTuneParam(TuneParam.SHAKE) }
        binding.tabRipple.setOnClickListener { selectTuneParam(TuneParam.RIPPLE) }
        binding.tabGlass.setOnClickListener { selectTuneParam(TuneParam.GLASS) }

        binding.sliderActiveParam.addOnChangeListener { _, value, fromUser ->
            binding.valueActiveParam.text = percent(value)
            if (!fromUser || !uiReady || applyingUi) return@addOnChangeListener
            params = when (activeTuneParam) {
                TuneParam.ELASTICITY -> params.copy(elasticity = value)
                TuneParam.DAMPING -> params.copy(damping = value)
                TuneParam.SHAKE -> params.copy(shakeSensitivity = value)
                TuneParam.RIPPLE -> params.copy(rippleStrength = value)
                TuneParam.GLASS -> params.copy(glassRefraction = value)
            }
            updateTuneTabValues()
            binding.previewView.applyParams(params)
            scheduleSave()
        }
    }

    private fun setupMaskSheet() {
        binding.btnMaskDone.setOnClickListener { showSheet(ActiveSheet.DOCK) }

        binding.btnBrush.setOnClickListener {
            erasing = false
            binding.previewView.setErasing(false)
            updateMaskToolUi()
        }
        binding.btnEraser.setOnClickListener {
            erasing = true
            binding.previewView.setErasing(true)
            updateMaskToolUi()
        }
        binding.btnUndo.setOnClickListener { binding.previewView.undo() }
        binding.btnRedo.setOnClickListener { binding.previewView.redo() }
        binding.btnFill.setOnClickListener { binding.previewView.fillAll() }
        binding.btnClear.setOnClickListener { binding.previewView.clearAll() }
        binding.btnOverlay.setOnClickListener {
            maskOverlayVisible = !maskOverlayVisible
            binding.previewView.setMaskOverlayVisible(maskOverlayVisible)
            binding.brushCursor.setShowRegions(activeSheet == ActiveSheet.MASK && maskOverlayVisible)
            updateOverlayButton()
        }

        binding.tabBrushSize.setOnClickListener {
            editingFeather = false
            syncActiveBrushSlider()
        }
        binding.tabBrushFeather.setOnClickListener {
            editingFeather = true
            syncActiveBrushSlider()
        }

        binding.sliderActiveBrush.addOnChangeListener { _, value, fromUser ->
            if (!fromUser || applyingUi) return@addOnChangeListener
            if (editingFeather) {
                feather = value
                binding.previewView.setFeather(value)
                binding.valueActiveBrush.text = percent(value)
            } else {
                brushSizeNorm = value
                binding.previewView.setBrushSize(value)
                binding.valueActiveBrush.text = String.format(Locale.US, "%.1f%%", value * 100f)
            }
        }

        binding.btnUndo.isEnabled = false
        binding.btnRedo.isEnabled = false
        binding.btnUndo.alpha = 0.38f
        binding.btnRedo.alpha = 0.38f
        updateMaskToolUi()
        updateOverlayButton()
        syncActiveBrushSlider()
    }

    private fun setupSettingsSheet() {
        binding.btnSettingsDone.setOnClickListener { showSheet(ActiveSheet.DOCK) }

        binding.btnFitCrop.setOnClickListener {
            if (!params.fitCenter) return@setOnClickListener
            params = params.copy(fitCenter = false)
            updateSettingsUi()
            binding.previewView.applyParams(params)
            scheduleSave()
        }
        binding.btnFitCenter.setOnClickListener {
            if (params.fitCenter) return@setOnClickListener
            params = params.copy(fitCenter = true)
            updateSettingsUi()
            binding.previewView.applyParams(params)
            scheduleSave()
        }
        binding.btnFps60.setOnClickListener {
            if (params.maxFps == 60) return@setOnClickListener
            params = params.copy(maxFps = 60)
            updateSettingsUi()
            binding.previewView.applyParams(params)
            scheduleSave()
        }
        binding.btnFps120.setOnClickListener {
            if (params.maxFps == 120) return@setOnClickListener
            params = params.copy(maxFps = 120)
            updateSettingsUi()
            binding.previewView.applyParams(params)
            scheduleSave()
        }
        binding.switchAutoSleep.setOnCheckedChangeListener { _, checked ->
            if (!uiReady || applyingUi) return@setOnCheckedChangeListener
            params = params.copy(autoSleep = checked)
            binding.previewView.applyParams(params)
            scheduleSave()
        }
    }

    private fun setupPreviewListener() {
        binding.previewView.setListener(object : LiquidPreviewView.Listener {
            override fun onMaskEdited() {
                maskDirtyForSave = true
                scheduleMaskSave()
            }

            override fun onHistoryChanged(canUndo: Boolean, canRedo: Boolean) {
                binding.btnUndo.isEnabled = canUndo
                binding.btnRedo.isEnabled = canRedo
                binding.btnUndo.alpha = if (canUndo) 1f else 0.38f
                binding.btnRedo.alpha = if (canRedo) 1f else 0.38f
            }

            override fun onBrushCursor(
                x: Float,
                y: Float,
                radiusPx: Float,
                visible: Boolean,
                erase: Boolean
            ) {
                binding.brushCursor.setCursor(x, y, radiusPx, visible, erase)
                if (activeSheet == ActiveSheet.MASK) {
                    setPaintingFade(visible)
                }
            }

            override fun onRegionsUpdated(regions: List<LiquidPhysicsEngine.RegionInfo>) {
                detectedRegions = regions
                binding.brushCursor.setRegions(regions, activeSheet == ActiveSheet.MASK && maskOverlayVisible)
                updateStatusTexts()
            }
        })
    }

    // -------------------------------------------------------------- navigation

    private fun showSheet(sheet: ActiveSheet, animate: Boolean = true) {
        val leavingMask = activeSheet == ActiveSheet.MASK && sheet != ActiveSheet.MASK
        activeSheet = sheet
        if (pureFullscreen) setPureFullscreen(false)
        setPaintingFade(false)

        if (sheet == ActiveSheet.MASK) {
            binding.previewView.setErasing(erasing)
            binding.previewView.setBrushSize(brushSizeNorm)
            binding.previewView.setFeather(feather)
            binding.previewView.setMaskOverlayVisible(maskOverlayVisible)
            binding.previewView.setMode(LiquidPreviewView.Mode.MASK_EDIT)
            binding.brushCursor.setRegions(detectedRegions, maskOverlayVisible)
        } else {
            if (leavingMask) persistMaskNow()
            binding.previewView.setMode(LiquidPreviewView.Mode.PREVIEW)
            binding.brushCursor.hideCursor()
            binding.brushCursor.setShowRegions(false)
        }

        val views = listOf(
            ActiveSheet.DOCK to binding.dockBar,
            ActiveSheet.TUNE to binding.tuneSheet,
            ActiveSheet.MASK to binding.maskSheet,
            ActiveSheet.SETTINGS to binding.settingsSheet
        )
        for ((key, v) in views) {
            if (key == sheet) {
                v.visibility = View.VISIBLE
                if (animate) {
                    v.alpha = 0f
                    v.translationY = 18f
                    v.animate().alpha(1f).translationY(0f).setDuration(170L).start()
                } else {
                    v.alpha = 1f
                    v.translationY = 0f
                }
            } else {
                v.animate().cancel()
                v.visibility = View.GONE
            }
        }
        updateStatusTexts()
    }

    private fun setPureFullscreen(pure: Boolean) {
        if (pureFullscreen == pure) return
        pureFullscreen = pure
        if (pure) {
            if (activeSheet == ActiveSheet.MASK) showSheet(ActiveSheet.DOCK, animate = false)
            binding.topBar.animate().alpha(0f).setDuration(180L).withEndAction {
                if (pureFullscreen) binding.topBar.visibility = View.GONE
            }.start()
            binding.bottomPanel.animate().alpha(0f).setDuration(180L).withEndAction {
                if (pureFullscreen) binding.bottomPanel.visibility = View.GONE
            }.start()
            binding.btnRestoreUi.visibility = View.VISIBLE
            binding.btnRestoreUi.alpha = 0f
            binding.btnRestoreUi.animate().alpha(0.75f).setDuration(200L).start()
        } else {
            binding.btnRestoreUi.animate().alpha(0f).setDuration(140L).withEndAction {
                if (!pureFullscreen) binding.btnRestoreUi.visibility = View.GONE
            }.start()
            binding.topBar.visibility = View.VISIBLE
            binding.bottomPanel.visibility = View.VISIBLE
            binding.topBar.animate().alpha(1f).setDuration(180L).start()
            binding.bottomPanel.animate().alpha(1f).setDuration(180L).start()
        }
    }

    private fun setPaintingFade(faded: Boolean) {
        if (paintingFaded == faded) return
        paintingFaded = faded
        val targetAlpha = if (faded) 0.14f else 1.0f
        binding.topBar.animate().alpha(targetAlpha).setDuration(120L).start()
        binding.bottomPanel.animate().alpha(targetAlpha).setDuration(120L).start()
    }

    // -------------------------------------------------------------- UI state

    private fun selectPreset(preset: LiquidPreset) {
        if (!uiReady) return
        params = params.withPreset(preset)
        applyParamsToUi()
        binding.previewView.applyParams(params)
        scheduleSave()
    }

    private fun selectTuneParam(param: TuneParam) {
        activeTuneParam = param
        updateTuneTabHighlight()
        syncActiveParamSlider()
    }

    private fun applyParamsToUi() {
        applyingUi = true
        updatePresetHighlight()
        updateTuneTabValues()
        updateTuneTabHighlight()
        syncActiveParamSlider()
        updateSettingsUi()
        applyingUi = false
    }

    private fun updatePresetHighlight() {
        stylePill(binding.presetJelly, params.preset == LiquidPreset.JELLY)
        stylePill(binding.presetWater, params.preset == LiquidPreset.WATER)
        stylePill(binding.presetGlass, params.preset == LiquidPreset.LIQUID_GLASS)
    }

    private fun updateTuneTabValues() {
        binding.valueElasticity.text = percent(params.elasticity)
        binding.valueDamping.text = percent(params.damping)
        binding.valueShake.text = percent(params.shakeSensitivity)
        binding.valueRipple.text = percent(params.rippleStrength)
        binding.valueGlass.text = percent(params.glassRefraction)
    }

    private fun updateTuneTabHighlight() {
        val accent = ContextCompat.getColor(this, R.color.liquid_accent)
        val secondary = ContextCompat.getColor(this, R.color.liquid_text_secondary)
        val muted = ContextCompat.getColor(this, R.color.liquid_text_muted)

        val tabs = listOf(
            Triple(TuneParam.ELASTICITY, binding.tabElasticity, Pair(binding.labelElasticity, binding.valueElasticity)),
            Triple(TuneParam.DAMPING, binding.tabDamping, Pair(binding.labelDamping, binding.valueDamping)),
            Triple(TuneParam.SHAKE, binding.tabShake, Pair(binding.labelShake, binding.valueShake)),
            Triple(TuneParam.RIPPLE, binding.tabRipple, Pair(binding.labelRipple, binding.valueRipple)),
            Triple(TuneParam.GLASS, binding.tabGlass, Pair(binding.labelGlass, binding.valueGlass))
        )
        for ((key, box, labels) in tabs) {
            val selected = key == activeTuneParam
            box.setBackgroundResource(if (selected) R.drawable.bg_pill_selected else R.drawable.bg_pill_normal)
            labels.first.setTextColor(if (selected) accent else secondary)
            labels.first.setTypeface(null, if (selected) Typeface.BOLD else Typeface.NORMAL)
            labels.second.setTextColor(if (selected) secondary else muted)
        }
    }

    private fun syncActiveParamSlider() {
        val wasApplying = applyingUi
        applyingUi = true
        val (from, to, current) = when (activeTuneParam) {
            TuneParam.ELASTICITY -> Triple(0.10f, 1.00f, params.elasticity)
            TuneParam.DAMPING -> Triple(0.05f, 0.90f, params.damping)
            TuneParam.SHAKE -> Triple(0.10f, 1.00f, params.shakeSensitivity)
            TuneParam.RIPPLE -> Triple(0.00f, 1.00f, params.rippleStrength)
            TuneParam.GLASS -> Triple(0.00f, 1.00f, params.glassRefraction)
        }
        setSliderSafely(binding.sliderActiveParam, from, to, 0.01f, current)
        binding.valueActiveParam.text = percent(current)
        applyingUi = wasApplying
    }

    private fun syncActiveBrushSlider() {
        val wasApplying = applyingUi
        applyingUi = true
        stylePill(binding.tabBrushSize, !editingFeather)
        stylePill(binding.tabBrushFeather, editingFeather)
        if (editingFeather) {
            setSliderSafely(binding.sliderActiveBrush, 0.00f, 1.00f, 0.01f, feather)
            binding.valueActiveBrush.text = percent(feather)
        } else {
            setSliderSafely(binding.sliderActiveBrush, 0.010f, 0.200f, 0.001f, brushSizeNorm)
            binding.valueActiveBrush.text = String.format(Locale.US, "%.1f%%", brushSizeNorm * 100f)
        }
        applyingUi = wasApplying
    }

    private fun updateMaskToolUi() {
        stylePill(binding.btnBrush, !erasing)
        stylePill(binding.btnEraser, erasing)
    }

    private fun updateOverlayButton() {
        binding.btnOverlay.setImageResource(
            if (maskOverlayVisible) R.drawable.ic_eye else R.drawable.ic_eye_off
        )
        binding.btnOverlay.alpha = if (maskOverlayVisible) 1.0f else 0.65f
    }

    private fun updateSettingsUi() {
        stylePill(binding.btnFitCrop, !params.fitCenter)
        stylePill(binding.btnFitCenter, params.fitCenter)
        stylePill(binding.btnFps60, params.maxFps < 120)
        stylePill(binding.btnFps120, params.maxFps >= 120)
        binding.switchAutoSleep.isChecked = params.autoSleep
    }

    private fun updateStatusTexts() {
        val count = detectedRegions.size
        binding.statusText.text = when {
            count >= 2 -> "${count}区独立 · 液态壁纸"
            count == 1 -> "单区液化 · 液态壁纸"
            else -> "全屏液化 · 液态壁纸"
        }
        binding.maskRegionStatus.text = when {
            count >= 2 -> "已识别 $count 个独立区"
            count == 1 -> "已识别 1 个局部区"
            else -> "全屏液化 · 清空后可局部画"
        }
    }

    private fun stylePill(view: TextView, selected: Boolean) {
        view.setBackgroundResource(if (selected) R.drawable.bg_pill_selected else R.drawable.bg_pill_normal)
        view.setTextColor(
            ContextCompat.getColor(
                this,
                if (selected) R.color.liquid_accent else R.color.liquid_text_secondary
            )
        )
        view.setTypeface(null, if (selected) Typeface.BOLD else Typeface.NORMAL)
    }

    private fun setSliderSafely(slider: Slider, from: Float, to: Float, step: Float, value: Float) {
        slider.stepSize = 0f
        slider.valueFrom = from
        slider.valueTo = to
        var snapped = value.coerceIn(from, to)
        if (step > 0f) {
            snapped = from + ((snapped - from) / step).roundToInt() * step
            snapped = snapped.coerceIn(from, to)
        }
        slider.value = snapped
        slider.stepSize = step
    }

    private fun applyMaskSlidersToPreview() {
        binding.previewView.setBrushSize(brushSizeNorm)
        binding.previewView.setFeather(feather)
        binding.previewView.setErasing(erasing)
        binding.previewView.setMaskOverlayVisible(maskOverlayVisible)
    }

    // -------------------------------------------------------------------- data

    private fun scheduleSave() {
        handler.removeCallbacks(saveParamsRunnable)
        handler.postDelayed(saveParamsRunnable, 150L)
    }

    private fun scheduleMaskSave() {
        handler.removeCallbacks(saveMaskRunnable)
        handler.postDelayed(saveMaskRunnable, 500L)
    }

    private fun persistMaskNow() {
        if (!maskDirtyForSave) return
        maskDirtyForSave = false
        val snapshot = binding.previewView.snapshotMask() ?: return
        ioExecutor.execute {
            try {
                storage.saveMaskBitmap(snapshot)
            } finally {
                if (!snapshot.isRecycled) snapshot.recycle()
            }
        }
    }

    private fun percent(value: Float): String = "${(value * 100f).roundToInt()}%"

    // ------------------------------------------------------------------ actions

    private fun importWallpaper(uri: android.net.Uri) {
        if (pickingImage) return
        pickingImage = true
        binding.dockPickImage.isEnabled = false
        binding.dockPickLabel.text = "处理中"
        lifecycleScope.launch {
            val saved = runCatching {
                withContext(Dispatchers.IO) { storage.saveWallpaperFromUri(uri) }
            }.getOrDefault(false)
            pickingImage = false
            binding.dockPickImage.isEnabled = true
            binding.dockPickLabel.text = "选图"
            if (saved) {
                val imgAspect = withContext(Dispatchers.IO) { storage.getWallpaperAspectRatio() }
                val dm = resources.displayMetrics
                val screenAspect = dm.widthPixels.toFloat() / dm.heightPixels.coerceAtLeast(1).toFloat()
                val shouldFitCenter = imgAspect != null &&
                    (imgAspect > screenAspect * 1.15f || imgAspect < screenAspect * 0.85f)
                params = params.copy(
                    wallpaperVersion = storage.loadParams().wallpaperVersion,
                    fitCenter = shouldFitCenter
                )
                applyParamsToUi()
                binding.previewView.applyParams(params)
                storage.saveParams(params)
                binding.previewView.reloadWallpaper()
                toast(
                    if (shouldFitCenter) "已自动切换「完整」显示以保留整张图片，可在设置中切换铺满"
                    else "新壁纸已就绪，点击「涂抹」可划定晃动区域"
                )
            } else {
                toast("图片读取失败，请换一张试试")
            }
        }
    }

    private fun openLiveWallpaperPicker() {
        handler.removeCallbacks(saveParamsRunnable)
        storage.saveParams(params)
        handler.removeCallbacks(saveMaskRunnable)
        persistMaskNow()

        val component = ComponentName(this, LiquidWallpaperService::class.java)
        val direct = Intent(WallpaperManager.ACTION_CHANGE_LIVE_WALLPAPER).apply {
            putExtra(WallpaperManager.EXTRA_LIVE_WALLPAPER_COMPONENT, component)
        }
        val opened = runCatching { startActivity(direct); true }.getOrDefault(false)
        if (!opened) {
            val chooser = Intent(WallpaperManager.ACTION_LIVE_WALLPAPER_CHOOSER)
            val chooserOpened = runCatching { startActivity(chooser); true }.getOrDefault(false)
            if (!chooserOpened) {
                toast("请到「设置 > 桌面与锁屏 > 动态壁纸」选择「液态壁纸 · 捏捏乐」")
                return
            }
        }
        if (isColorOs()) {
            toast("ColorOS 提示：选择「液态壁纸 · 捏捏乐」后，桌面与锁屏均可摇晃/触摸")
        } else {
            toast("选择「液态壁纸 · 捏捏乐」后即可在桌面与锁屏体验")
        }
    }

    private fun isColorOs(): Boolean {
        val brand = (Build.BRAND + " " + Build.MANUFACTURER).lowercase(Locale.ROOT)
        return brand.contains("oppo") || brand.contains("oneplus") || brand.contains("realme")
    }

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
    }

    // --------------------------------------------------------------- lifecycle

    override fun onResume() {
        super.onResume()
        binding.previewView.onResume()
    }

    override fun onPause() {
        handler.removeCallbacks(saveParamsRunnable)
        storage.saveParams(params)
        handler.removeCallbacks(saveMaskRunnable)
        persistMaskNow()
        binding.previewView.onPause()
        super.onPause()
    }

    override fun onDestroy() {
        debugSimReceiver?.let { runCatching { unregisterReceiver(it) } }
        debugSimReceiver = null
        handler.removeCallbacksAndMessages(null)
        binding.previewView.setListener(null)
        ioExecutor.shutdown()
        super.onDestroy()
    }

    // -------------------------------------------------------- debug automation

    private fun registerDebugSimReceiverIfDebuggable() {
        val isDebuggable = (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
        if (!isDebuggable) return
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                val cmd = intent?.getStringExtra("cmd") ?: "status"
                when (cmd) {
                    "status" -> {
                        val regions = binding.previewView.getRegionInfos()
                        Log.i("LiquidDebugSim", "STATUS ${binding.previewView.getPhysicsTelemetry()} regionList=$regions")
                    }
                    "sheet", "mode" -> {
                        val target = intent?.getStringExtra("sheet") ?: intent?.getStringExtra("mode") ?: "dock"
                        when (target) {
                            "mask" -> showSheet(ActiveSheet.MASK, animate = false)
                            "tune" -> showSheet(ActiveSheet.TUNE, animate = false)
                            "settings" -> showSheet(ActiveSheet.SETTINGS, animate = false)
                            "pure" -> setPureFullscreen(true)
                            else -> showSheet(ActiveSheet.DOCK, animate = false)
                        }
                        Log.i("LiquidDebugSim", "SHEET switched=$target")
                    }
                    "poke" -> {
                        val regions = binding.previewView.getRegionInfos()
                        val regIdx = intent?.getIntExtra("region", -1) ?: -1
                        val nx = if (regIdx in regions.indices) regions[regIdx].centerX
                        else intent?.getFloatExtra("x", 0.5f) ?: 0.5f
                        val ny = if (regIdx in regions.indices) regions[regIdx].centerY
                        else intent?.getFloatExtra("y", 0.5f) ?: 0.5f
                        val dx = intent?.getFloatExtra("dx", 0f) ?: 0f
                        val dy = intent?.getFloatExtra("dy", 0.045f) ?: 0.045f
                        Log.i("LiquidDebugSim", "POKE start region=$regIdx at=($nx,$ny) delta=($dx,$dy)")
                        binding.previewView.injectDebugPoke(nx, ny, dx, dy)
                        sampleTelemetrySeries("POKE_r$regIdx", 12, 40L)
                    }
                    "shake" -> {
                        val ax = intent?.getFloatExtra("ax", 14f) ?: 14f
                        val ay = intent?.getFloatExtra("ay", 5f) ?: 5f
                        Log.i("LiquidDebugSim", "SHAKE start ax=$ax ay=$ay")
                        binding.previewView.injectDebugSensor(ax, ay)
                        handler.postDelayed({ binding.previewView.injectDebugSensor(-ax * 0.85f, -ay * 0.6f) }, 80L)
                        handler.postDelayed({ binding.previewView.injectDebugSensor(ax * 0.55f, ay * 0.4f) }, 160L)
                        sampleTelemetrySeries("SHAKE", 16, 40L)
                    }
                }
            }
        }
        val filter = IntentFilter("com.liquidwallpaper.app.DEBUG_SIM")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
        } else {
            @Suppress("DEPRECATION")
            registerReceiver(receiver, filter)
        }
        debugSimReceiver = receiver
    }

    private fun sampleTelemetrySeries(tag: String, samples: Int, intervalMs: Long) {
        for (i in 0 until samples) {
            handler.postDelayed({
                Log.i("LiquidDebugSim", "$tag t=${i * intervalMs}ms ${binding.previewView.getPhysicsTelemetry()}")
            }, i * intervalMs)
        }
    }
}

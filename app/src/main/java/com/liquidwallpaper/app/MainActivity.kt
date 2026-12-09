package com.liquidwallpaper.app

import android.app.WallpaperManager
import android.content.ComponentName
import android.content.Intent
import android.os.Bundle
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import com.liquidwallpaper.app.wallpaper.LiquidWallpaperService

class MainActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(64, 64, 64, 64)
            setBackgroundColor(getColor(R.color.liquid_bg))
        }

        val title = TextView(this).apply {
            text = getString(R.string.app_name)
            textSize = 26f
            setTextColor(getColor(R.color.liquid_text_primary))
        }

        val subtitle = TextView(this).apply {
            text = "项目已初始化，待接入液态物理引擎与画笔编辑器"
            textSize = 14f
            setPadding(0, 24, 0, 48)
            setTextColor(getColor(R.color.liquid_text_secondary))
        }

        val applyBtn = Button(this).apply {
            text = "预览并设为动态壁纸"
            setOnClickListener { openLiveWallpaperPicker() }
        }

        root.addView(title)
        root.addView(subtitle)
        root.addView(applyBtn)
        setContentView(root)
    }

    private fun openLiveWallpaperPicker() {
        val intent = Intent(WallpaperManager.ACTION_CHANGE_LIVE_WALLPAPER).apply {
            putExtra(
                WallpaperManager.EXTRA_LIVE_WALLPAPER_COMPONENT,
                ComponentName(this@MainActivity, LiquidWallpaperService::class.java)
            )
        }
        runCatching { startActivity(intent) }.onFailure {
            startActivity(Intent(WallpaperManager.ACTION_LIVE_WALLPAPER_CHOOSER))
        }
    }
}

package com.liquidwallpaper.app.wallpaper

import android.graphics.Color
import android.service.wallpaper.WallpaperService
import android.view.SurfaceHolder

class LiquidWallpaperService : WallpaperService() {

    override fun onCreateEngine(): Engine = LiquidEngine()

    inner class LiquidEngine : Engine() {
        override fun onSurfaceCreated(holder: SurfaceHolder) {
            super.onSurfaceCreated(holder)
            val canvas = holder.lockCanvas() ?: return
            try {
                canvas.drawColor(Color.parseColor("#0B1020"))
            } finally {
                holder.unlockCanvasAndPost(canvas)
            }
        }
    }
}

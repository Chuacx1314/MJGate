package com.mjgate.service

import android.service.wallpaper.WallpaperService
import android.view.SurfaceHolder

/**
 * Minimal static dark-canvas WallpaperService used ONLY as a sleep-kill exemption
 * on FYT/Joying head units running com.syu.ms (whose killAllAppButSome() spares packages
 * returned by PackageManager.queryIntentServices(WallpaperService)).
 *
 * - Disabled in AndroidManifest.xml by default.
 * - Dynamically enabled ONLY when carModeEnabled && carFytWallpaperKeepAlive && com.syu.ms installed.
 * - Draws #131314 once on surface creation/change: zero timers, zero animations, zero WakeLocks.
 */
class CarKeepAliveWallpaperService : WallpaperService() {
    override fun onCreateEngine(): Engine = StaticDarkEngine()

    private inner class StaticDarkEngine : Engine() {
        override fun onSurfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
            super.onSurfaceChanged(holder, format, width, height)
            drawOnce(holder)
        }

        override fun onVisibilityChanged(visible: Boolean) {
            super.onVisibilityChanged(visible)
            if (visible) {
                drawOnce(surfaceHolder)
            }
        }

        private fun drawOnce(holder: SurfaceHolder) {
            val canvas = try {
                holder.lockCanvas()
            } catch (_: Exception) {
                null
            } ?: return
            try {
                canvas.drawColor(DARK_CANVAS_COLOR)
            } finally {
                try {
                    holder.unlockCanvasAndPost(canvas)
                } catch (_: Exception) {
                }
            }
        }
    }

    companion object {
        private const val DARK_CANVAS_COLOR = 0xFF131314.toInt()
    }
}

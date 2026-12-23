package com.mjgate.service

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import com.mjgate.data.AppPreferences

/**
 * 15-minute persisted watchdog active ONLY in car mode when floating overlay is enabled.
 * Recovers ProximityService silently if killed by aggressive car head unit cleaners (e.g., TS10S).
 */
class CarKeepAliveJobService : JobService() {
    override fun onStartJob(params: JobParameters?): Boolean {
        val prefs = AppPreferences.get(this)
        if (!prefs.carModeEnabled || prefs.floatingOverlayMode == AppPreferences.OVERLAY_OFF) {
            cancel(this)
            return false
        }
        FytKeepAliveController.sync(this, prefs)
        if (!ProximityService.isRunning) {
            try {
                ProximityService.start(this, fromBoot = true)
            } catch (_: Exception) {
            }
        }
        return false
    }

    override fun onStopJob(params: JobParameters?): Boolean = false

    companion object {
        private const val JOB_ID = 7102
        private const val PERIODIC_INTERVAL_MS = 15L * 60L * 1000L

        fun schedule(context: Context) {
            val prefs = AppPreferences.get(context)
            if (!prefs.carModeEnabled || prefs.floatingOverlayMode == AppPreferences.OVERLAY_OFF) {
                cancel(context)
                return
            }
            val js = context.getSystemService(Context.JOB_SCHEDULER_SERVICE) as? JobScheduler ?: return
            val existing = js.allPendingJobs.any { it.id == JOB_ID }
            if (existing) return
            val cn = ComponentName(context, CarKeepAliveJobService::class.java)
            val info = JobInfo.Builder(JOB_ID, cn)
                .setPeriodic(PERIODIC_INTERVAL_MS)
                .setPersisted(true)
                .build()
            try {
                js.schedule(info)
            } catch (_: Exception) {
            }
        }

        fun cancel(context: Context) {
            val js = context.getSystemService(Context.JOB_SCHEDULER_SERVICE) as? JobScheduler ?: return
            try {
                js.cancel(JOB_ID)
            } catch (_: Exception) {
            }
        }
    }
}

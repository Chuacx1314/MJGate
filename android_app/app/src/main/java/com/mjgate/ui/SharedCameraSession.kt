package com.mjgate.ui

import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import androidx.media3.exoplayer.ExoPlayer

/**
 * Pure-Kotlin matcher for verifying camera session handoff compatibility and expiry.
 */
object CameraHandoffMatcher {
    const val HANDOFF_TIMEOUT_MS = 4_000L

    fun matches(
        sessionDeviceId: String,
        sessionStreamName: String,
        expectedDeviceId: String,
        expectedStreamName: String?,
        handoffStartedAtMs: Long,
        nowMs: Long
    ): Boolean {
        if (sessionDeviceId.isBlank() || sessionDeviceId != expectedDeviceId) return false
        if (expectedStreamName != null && sessionStreamName != expectedStreamName) return false
        if (handoffStartedAtMs > 0L && (nowMs - handoffStartedAtMs) > HANDOFF_TIMEOUT_MS) return false
        return true
    }
}

data class CameraSessionState(
    val player: ExoPlayer,
    val deviceId: String,
    val streamName: String,
    val isHd: Boolean,
    val isMuted: Boolean,
    val isRemote: Boolean,
    val videoWidth: Int,
    val videoHeight: Int,
    val transitionFrame: Bitmap?,
    val isPlaying: Boolean
)

/**
 * Application-scoped ExoPlayer handoff holder enabling zero-reload, zero-black-flash
 * switching between MainActivity preview and CameraFullscreenActivity (both ways).
 *
 * Leak & bandwidth safety:
 * - Always holds an ExoPlayer created with applicationContext (never an Activity).
 * - Armed with a 4s auto-release watchdog during handoff; if target Activity fails to claim,
 *   the stream is immediately stopped and released.
 * - Home / app backgrounding does NOT start a handoff, so playback disconnects right away.
 */
class SharedCameraSession {
    private val mainHandler = Handler(Looper.getMainLooper())
    private var active: CameraSessionState? = null
    private var owner: Any? = null
    private var handoffPending = false
    private var handoffStartedAtMs = 0L

    private val watchdogRunnable = Runnable {
        if (handoffPending) {
            releaseInternal()
        }
    }

    fun attachActive(
        owner: Any,
        player: ExoPlayer,
        deviceId: String,
        streamName: String,
        isHd: Boolean,
        isMuted: Boolean,
        isRemote: Boolean,
        videoWidth: Int = 0,
        videoHeight: Int = 0,
        isPlaying: Boolean = false
    ) {
        mainHandler.removeCallbacks(watchdogRunnable)
        val prev = active
        if (prev != null && prev.player !== player) {
            safeReleasePlayer(prev.player)
        }
        this.owner = owner
        this.handoffPending = false
        this.handoffStartedAtMs = 0L
        this.active = CameraSessionState(
            player = player,
            deviceId = deviceId,
            streamName = streamName,
            isHd = isHd,
            isMuted = isMuted,
            isRemote = isRemote,
            videoWidth = videoWidth,
            videoHeight = videoHeight,
            transitionFrame = null,
            isPlaying = isPlaying
        )
    }

    fun updateMeta(
        owner: Any,
        player: ExoPlayer,
        isMuted: Boolean? = null,
        isPlaying: Boolean? = null,
        videoWidth: Int? = null,
        videoHeight: Int? = null
    ) {
        val cur = active ?: return
        if (this.owner !== owner || cur.player !== player) return
        active = cur.copy(
            isMuted = isMuted ?: cur.isMuted,
            isPlaying = isPlaying ?: cur.isPlaying,
            videoWidth = if (videoWidth != null && videoWidth > 0) videoWidth else cur.videoWidth,
            videoHeight = if (videoHeight != null && videoHeight > 0) videoHeight else cur.videoHeight
        )
    }

    fun beginHandoff(fromOwner: Any, transitionFrame: Bitmap?): Boolean {
        val cur = active ?: return false
        if (owner !== fromOwner) return false
        owner = null
        handoffPending = true
        handoffStartedAtMs = System.currentTimeMillis()
        active = cur.copy(transitionFrame = transitionFrame)
        mainHandler.removeCallbacks(watchdogRunnable)
        mainHandler.postDelayed(watchdogRunnable, CameraHandoffMatcher.HANDOFF_TIMEOUT_MS)
        return true
    }

    fun hasPendingFor(deviceId: String): Boolean {
        val cur = active ?: return false
        return handoffPending && CameraHandoffMatcher.matches(
            sessionDeviceId = cur.deviceId,
            sessionStreamName = cur.streamName,
            expectedDeviceId = deviceId,
            expectedStreamName = null,
            handoffStartedAtMs = handoffStartedAtMs,
            nowMs = System.currentTimeMillis()
        )
    }

    fun claim(
        newOwner: Any,
        expectedDeviceId: String,
        expectedStreamName: String?
    ): CameraSessionState? {
        val cur = active ?: return null
        if (!handoffPending) return null
        mainHandler.removeCallbacks(watchdogRunnable)
        val ok = CameraHandoffMatcher.matches(
            sessionDeviceId = cur.deviceId,
            sessionStreamName = cur.streamName,
            expectedDeviceId = expectedDeviceId,
            expectedStreamName = expectedStreamName,
            handoffStartedAtMs = handoffStartedAtMs,
            nowMs = System.currentTimeMillis()
        )
        if (!ok) {
            releaseInternal()
            return null
        }
        owner = newOwner
        handoffPending = false
        handoffStartedAtMs = 0L
        active = cur.copy(transitionFrame = null)
        return cur
    }

    fun releaseIfOwner(caller: Any, player: ExoPlayer? = null) {
        val cur = active ?: return
        if (owner === caller && (player == null || cur.player === player)) {
            releaseInternal()
        }
    }

    fun clearTransitionFrame() {
        val cur = active ?: return
        if (cur.transitionFrame != null) {
            active = cur.copy(transitionFrame = null)
        }
        if (owner == null && !handoffPending) {
            releaseInternal()
        }
    }

    fun release() {
        releaseInternal()
    }

    private fun releaseInternal() {
        mainHandler.removeCallbacks(watchdogRunnable)
        val cur = active
        active = null
        owner = null
        handoffPending = false
        handoffStartedAtMs = 0L
        if (cur != null) {
            safeReleasePlayer(cur.player)
        }
    }

    private fun safeReleasePlayer(player: ExoPlayer) {
        try {
            player.stop()
            player.release()
        } catch (_: Exception) {
        }
    }
}

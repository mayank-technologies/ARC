package com.example.core

import android.content.Intent

data class PendingScreenShareRequest(
    val resultCode: Int,
    val data: Intent
)

/**
 * Thread-safe queue holding foreground-service actions requested before
 * ServiceConnection.onServiceConnected completes, preventing silent drops
 * when Screen Share, Anti-Theft Guard, or Edge Glow starts from an idle state.
 */
class PendingServiceQueue {
    private val lock = Any()
    private var screenShare: PendingScreenShareRequest? = null
    private var antiTheftArmed: Boolean? = null
    private var stopSirenPending: Boolean = false
    private var edgeGlow: Pair<Boolean, Boolean>? = null

    fun enqueueScreenShare(resultCode: Int, data: Intent) = synchronized(lock) {
        screenShare = PendingScreenShareRequest(resultCode, data)
    }

    fun clearScreenShare() = synchronized(lock) {
        screenShare = null
    }

    fun enqueueAntiTheftArmed(armed: Boolean) = synchronized(lock) {
        antiTheftArmed = armed
    }

    fun enqueueStopSiren() = synchronized(lock) {
        stopSirenPending = true
        antiTheftArmed = false
    }

    fun enqueueEdgeGlow(visible: Boolean, isSpeaking: Boolean) = synchronized(lock) {
        edgeGlow = visible to isSpeaking
    }

    data class Snapshot(
        val screenShare: PendingScreenShareRequest?,
        val antiTheftArmed: Boolean?,
        val stopSiren: Boolean,
        val edgeGlow: Pair<Boolean, Boolean>?
    )

    fun drainAll(): Snapshot = synchronized(lock) {
        val snap = Snapshot(
            screenShare = screenShare,
            antiTheftArmed = antiTheftArmed,
            stopSiren = stopSirenPending,
            edgeGlow = edgeGlow
        )
        screenShare = null
        antiTheftArmed = null
        stopSirenPending = false
        edgeGlow = null
        snap
    }
}

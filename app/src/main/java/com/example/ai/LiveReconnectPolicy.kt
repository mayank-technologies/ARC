package com.example.ai

/**
 * Pure policy governing Gemini Live session auto-reconnect & backoff timing
 * so transient socket closures, server timeouts, or Wi-Fi/5G handoffs
 * recover automatically without requiring manual mic re-taps.
 */
object LiveReconnectPolicy {
    const val MAX_RECONNECT_AFTER_ACTIVE = 5
    const val MAX_RECONNECT_INITIAL = 2
    const val HEALTHY_SESSION_RESET_MS = 25_000L

    private val BACKOFF_SCHEDULE_MS = longArrayOf(
        900L,
        1_800L,
        3_500L,
        6_000L,
        10_000L
    )

    fun maxAttemptsFor(wasConnectedOnce: Boolean): Int {
        return if (wasConnectedOnce) MAX_RECONNECT_AFTER_ACTIVE else MAX_RECONNECT_INITIAL
    }

    fun shouldAttemptReconnect(
        attemptNumber: Int,
        wasConnectedOnce: Boolean,
        desiredLiveActive: Boolean,
        hasMicPermission: Boolean
    ): Boolean {
        if (!desiredLiveActive || !hasMicPermission) return false
        return attemptNumber in 1..maxAttemptsFor(wasConnectedOnce)
    }

    fun computeBackoffMs(attemptNumber: Int): Long {
        if (attemptNumber <= 0) return BACKOFF_SCHEDULE_MS.first()
        val idx = (attemptNumber - 1).coerceIn(0, BACKOFF_SCHEDULE_MS.lastIndex)
        return BACKOFF_SCHEDULE_MS[idx]
    }

    fun nextAttemptCount(
        previousAttempts: Int,
        sessionDurationMs: Long
    ): Int {
        return if (sessionDurationMs >= HEALTHY_SESSION_RESET_MS) {
            1
        } else {
            previousAttempts + 1
        }
    }
}

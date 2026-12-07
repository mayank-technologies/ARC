package com.example

import com.example.ai.LiveReconnectPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveReconnectPolicyTest {

    @Test
    fun `initial handshake failure allows bounded quick retries and stops`() {
        assertEquals(2, LiveReconnectPolicy.maxAttemptsFor(wasConnectedOnce = false))
        assertTrue(LiveReconnectPolicy.shouldAttemptReconnect(1, wasConnectedOnce = false, desiredLiveActive = true, hasMicPermission = true))
        assertTrue(LiveReconnectPolicy.shouldAttemptReconnect(2, wasConnectedOnce = false, desiredLiveActive = true, hasMicPermission = true))
        assertFalse(LiveReconnectPolicy.shouldAttemptReconnect(3, wasConnectedOnce = false, desiredLiveActive = true, hasMicPermission = true))
    }

    @Test
    fun `active session drop allows up to five exponential backoff reconnect attempts`() {
        assertEquals(5, LiveReconnectPolicy.maxAttemptsFor(wasConnectedOnce = true))
        for (attempt in 1..5) {
            assertTrue(
                "Attempt $attempt should be permitted",
                LiveReconnectPolicy.shouldAttemptReconnect(attempt, wasConnectedOnce = true, desiredLiveActive = true, hasMicPermission = true)
            )
        }
        assertFalse(LiveReconnectPolicy.shouldAttemptReconnect(6, wasConnectedOnce = true, desiredLiveActive = true, hasMicPermission = true))

        val b1 = LiveReconnectPolicy.computeBackoffMs(1)
        val b2 = LiveReconnectPolicy.computeBackoffMs(2)
        val b3 = LiveReconnectPolicy.computeBackoffMs(3)
        val b4 = LiveReconnectPolicy.computeBackoffMs(4)
        val b5 = LiveReconnectPolicy.computeBackoffMs(5)
        assertTrue(b1 < b2 && b2 < b3 && b3 < b4 && b4 < b5)
        assertEquals(b5, LiveReconnectPolicy.computeBackoffMs(99))
    }

    @Test
    fun `user mute or missing mic permission immediately blocks reconnect`() {
        assertFalse(LiveReconnectPolicy.shouldAttemptReconnect(1, wasConnectedOnce = true, desiredLiveActive = false, hasMicPermission = true))
        assertFalse(LiveReconnectPolicy.shouldAttemptReconnect(1, wasConnectedOnce = true, desiredLiveActive = true, hasMicPermission = false))
        assertFalse(LiveReconnectPolicy.shouldAttemptReconnect(0, wasConnectedOnce = true, desiredLiveActive = true, hasMicPermission = true))
    }

    @Test
    fun `healthy session resets consecutive retry counter`() {
        assertEquals(4, LiveReconnectPolicy.nextAttemptCount(previousAttempts = 3, sessionDurationMs = 4_000L))
        assertEquals(1, LiveReconnectPolicy.nextAttemptCount(previousAttempts = 3, sessionDurationMs = LiveReconnectPolicy.HEALTHY_SESSION_RESET_MS))
    }
}

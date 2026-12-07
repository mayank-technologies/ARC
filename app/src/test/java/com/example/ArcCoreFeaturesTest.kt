package com.example

import com.example.core.ContextDetector
import com.example.core.DeepBassAudioDsp
import com.example.core.PendingServiceQueue
import com.example.core.SystemDiagnosticsSnapshot
import com.example.core.TurnContext
import com.example.data.local.ReminderEntity
import com.example.service.ReminderScheduler
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.DayOfWeek
import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime

class ArcCoreFeaturesTest {

    @Test
    fun `pending service queue drains atomically and prevents dropped actions`() {
        val queue = PendingServiceQueue()
        queue.enqueueAntiTheftArmed(true)
        queue.enqueueEdgeGlow(true, isSpeaking = true)

        val first = queue.drainAll()
        assertEquals(true, first.antiTheftArmed)
        assertFalse(first.stopSiren)
        assertEquals(true to true, first.edgeGlow)

        // Second drain must be empty
        val second = queue.drainAll()
        assertNull(second.screenShare)
        assertNull(second.antiTheftArmed)
        assertFalse(second.stopSiren)
        assertNull(second.edgeGlow)

        // Stop siren clears pending armed state
        queue.enqueueAntiTheftArmed(true)
        queue.enqueueStopSiren()
        val third = queue.drainAll()
        assertTrue(third.stopSiren)
        assertEquals(false, third.antiTheftArmed)
    }

    @Test
    fun `reminder recurrence skips weekends for weekdays and respects daily schedule`() {
        val zone = ZoneId.systemDefault()
        // Friday 2026-12-04 at 18:00 local time
        val fridayMorningTrigger = ZonedDateTime.of(2026, 12, 4, 9, 0, 0, 0, zone).toInstant().toEpochMilli()
        val fridayEveningNow = ZonedDateTime.of(2026, 12, 4, 18, 0, 0, 0, zone).toInstant().toEpochMilli()

        val weekdayReminder = ReminderEntity(
            id = 1L,
            title = "Standup",
            triggerAtMillis = fridayMorningTrigger,
            recurrence = "WEEKDAYS"
        )
        val nextWeekdayMs = ReminderScheduler.computeNextTriggerMillis(weekdayReminder, fridayEveningNow)
        val nextWeekdayDate = Instant.ofEpochMilli(nextWeekdayMs).atZone(zone)
        assertEquals(DayOfWeek.MONDAY, nextWeekdayDate.dayOfWeek)
        assertEquals(9, nextWeekdayDate.hour)

        val dailyReminder = weekdayReminder.copy(recurrence = "DAILY")
        val nextDailyMs = ReminderScheduler.computeNextTriggerMillis(dailyReminder, fridayEveningNow)
        val nextDailyDate = Instant.ofEpochMilli(nextDailyMs).atZone(zone)
        assertEquals(DayOfWeek.SATURDAY, nextDailyDate.dayOfWeek)

        val oneOff = weekdayReminder.copy(recurrence = "NONE")
        assertEquals(fridayMorningTrigger, ReminderScheduler.computeNextTriggerMillis(oneOff, fridayEveningNow))
    }

    @Test
    fun `context detector classifies greetings factual empathetic and errors accurately`() {
        assertEquals(TurnContext.GREETING, ContextDetector.detectContext("Namaste ARC kaise ho"))
        assertEquals(TurnContext.FACTUAL, ContextDetector.detectContext("Aaj ka mausam aur battery kitna hai"))
        assertEquals(TurnContext.EMPATHETIC, ContextDetector.detectContext("I am feeling stressed today"))
        assertEquals(TurnContext.EMPATHETIC, ContextDetector.detectContext("hello", hasError = true))
        assertEquals(TurnContext.CASUAL, ContextDetector.detectContext("Tell me something interesting"))

        val wrapped = ContextDetector.wrapTurnWithDeliveryCue(
            userMessage = "What is the plan?",
            context = TurnContext.CASUAL,
            userName = "Mayank",
            memorySummary = "Prefers tea"
        )
        assertTrue(wrapped.contains("Prefers tea"))
        assertTrue(wrapped.endsWith("What is the plan?"))
    }

    @Test
    fun `deep bass dsp handles empty tiny and max-amplitude pcm buffers safely without overflow`() {
        val empty = ByteArray(0)
        assertArrayEquals(empty, DeepBassAudioDsp.applyBaritoneWarmth(empty, DeepBassAudioDsp.FilterState()))
        assertEquals(0f, DeepBassAudioDsp.computeNormalizedEnergy(empty))

        val singleByte = byteArrayOf(0x42)
        assertArrayEquals(singleByte, DeepBassAudioDsp.applyBaritoneWarmth(singleByte, DeepBassAudioDsp.FilterState()))

        // Full-scale square wave must remain valid 16-bit PCM without wrapping sign
        val loudPcm = ByteArray(100)
        var idx = 0
        while (idx < loudPcm.size) {
            loudPcm[idx] = 0xFF.toByte()
            loudPcm[idx + 1] = 0x7F.toByte()
            idx += 2
        }
        val state = DeepBassAudioDsp.FilterState()
        val processed = DeepBassAudioDsp.applyBaritoneWarmth(loudPcm, state, 19680)
        assertEquals(loudPcm.size, processed.size)
        val lastSample = ((processed[99].toInt() shl 8) or (processed[98].toInt() and 0xFF)).toShort()
        assertTrue("Sample should stay positive without wraparound", lastSample > 0)
        state.reset()
        assertEquals(0f, state.chestLowPass)
        assertEquals(0f, state.bodyLowPass)
        assertEquals(0f, state.smoothPrev)
    }

    @Test
    fun `diagnostics snapshot builds complete hinglish status report`() {
        val snap = SystemDiagnosticsSnapshot(
            deviceModel = "Pixel 9",
            androidVersion = "15",
            cpuCores = 8,
            ramTotalMb = 8192,
            ramAvailMb = 4200,
            ramUsedPercent = 48,
            storageTotalGb = 128.0,
            storageFreeGb = 42.5,
            storageUsedPercent = 66,
            batteryPercent = 84,
            batteryTempC = 33.4f,
            isCharging = false,
            batteryHealth = "Good",
            networkLabel = "Wi-Fi",
            linkDownMbps = 120,
            thermalStatus = "Nominal"
        )
        val report = snap.toHinglishReport("Mayank")
        assertTrue(report.contains("Mayank"))
        assertTrue(report.contains("84 percent"))
        assertTrue(report.contains("Wi-Fi"))
        assertTrue(report.contains("nominal"))
    }
}

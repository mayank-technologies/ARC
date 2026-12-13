package com.example

import com.example.ai.FallbackTtsManager
import com.example.ai.FirebaseAiFailover
import com.example.core.DeepBassAudioDsp
import com.example.data.prefs.ArcPreferences
import com.example.data.prefs.ArcSettingsState
import com.example.data.prefs.MaleVoicePreset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.sin

class MaleVoiceFilterTest {

    @Test
    fun `google tts male voice codes are accepted and female voice codes are rejected`() {
        assertTrue(FallbackTtsManager.isKnownMaleVoice("en-in-x-end-local"))
        assertTrue(FallbackTtsManager.isKnownMaleVoice("en-in-x-ene-local"))
        assertTrue(FallbackTtsManager.isKnownMaleVoice("hi-in-x-hid-local"))
        assertTrue(FallbackTtsManager.isKnownMaleVoice("hi-in-x-hie-local"))
        assertTrue(FallbackTtsManager.isKnownMaleVoice("en-gb-x-gbb-local"))
        assertTrue(FallbackTtsManager.isKnownMaleVoice("en-us-x-iom-local"))
        assertTrue(FallbackTtsManager.isKnownMaleVoice("custom-voice", setOf("gender=male")))

        assertFalse(FallbackTtsManager.isKnownMaleVoice("en-in-x-ena-local"))
        assertFalse(FallbackTtsManager.isKnownMaleVoice("hi-in-x-hia-local"))
        assertFalse(FallbackTtsManager.isKnownMaleVoice("en-gb-x-gba-local"))
        assertFalse(FallbackTtsManager.isKnownMaleVoice("en-us-x-iog-local"))
        assertFalse(FallbackTtsManager.isKnownMaleVoice("custom-voice", setOf("gender=female")))
    }

    @Test
    fun `tony stark jarvis is crisp natural 1_00x default with heavy bass boost off`() {
        val defaultState = ArcSettingsState()
        assertEquals(MaleVoicePreset.BRITISH_JARVIS, defaultState.maleVoicePreset)
        assertFalse(defaultState.deepBassBoostEnabled)

        assertEquals(3, MaleVoicePreset.entries.size)
        assertEquals("Charon", MaleVoicePreset.BRITISH_JARVIS.geminiVoiceName)
        assertEquals("Orus", MaleVoicePreset.WARM_COMPANION.geminiVoiceName)
        assertEquals("Algenib", MaleVoicePreset.DEEP_BARITONE.geminiVoiceName)
        assertEquals(1.00f, MaleVoicePreset.BRITISH_JARVIS.deepBassPitchMultiplier, 0.001f)
        assertTrue(MaleVoicePreset.WARM_COMPANION.deepBassPitchMultiplier in 0.94f..0.98f)
        assertTrue(MaleVoicePreset.DEEP_BARITONE.deepBassPitchMultiplier in 0.88f..0.92f)
    }

    @Test
    fun `voice profile v4 migration switches legacy heavy v1-v3 defaults to crisp tony stark jarvis`() {
        assertEquals(
            MaleVoicePreset.BRITISH_JARVIS,
            ArcPreferences.resolveEffectiveVoicePreset("DEEP_BARITONE", storedVersion = 3)
        )
        assertEquals(
            MaleVoicePreset.BRITISH_JARVIS,
            ArcPreferences.resolveEffectiveVoicePreset(null, storedVersion = 1)
        )
        assertFalse(ArcPreferences.resolveEffectiveDeepBassEnabled(storedDeepBass = true, storedVersion = 3))
        assertFalse(ArcPreferences.resolveEffectiveDeepBassEnabled(storedDeepBass = true, storedVersion = 2))

        // Explicit v4 selections remain respected
        assertEquals(
            MaleVoicePreset.DEEP_BARITONE,
            ArcPreferences.resolveEffectiveVoicePreset("DEEP_BARITONE", storedVersion = 4)
        )
        assertEquals(
            MaleVoicePreset.WARM_COMPANION,
            ArcPreferences.resolveEffectiveVoicePreset("WARM_COMPANION", storedVersion = 4)
        )
        assertTrue(ArcPreferences.resolveEffectiveDeepBassEnabled(storedDeepBass = true, storedVersion = 4))
        assertFalse(ArcPreferences.resolveEffectiveDeepBassEnabled(storedDeepBass = null, storedVersion = 4))
    }

    @Test
    fun `jarvis natural dsp preserves native 24000hz rate and crisp consonant clarity`() {
        val rateOff = DeepBassAudioDsp.effectiveSampleRate(
            24000,
            MaleVoicePreset.DEEP_BARITONE.deepBassPitchMultiplier,
            deepBassEnabled = false
        )
        val rateJarvis = DeepBassAudioDsp.effectiveSampleRate(
            24000,
            MaleVoicePreset.BRITISH_JARVIS.deepBassPitchMultiplier,
            deepBassEnabled = true
        )
        val rateBaritone = DeepBassAudioDsp.effectiveSampleRate(
            24000,
            MaleVoicePreset.DEEP_BARITONE.deepBassPitchMultiplier,
            deepBassEnabled = true
        )

        assertEquals(24000, rateOff)
        assertEquals(24000, rateJarvis)
        assertTrue(rateBaritone in 21000..22000)

        // Ensure speech presence (2.6 kHz) remains crystal clear even when optional baritone warmth runs
        val chestTone = generateSinePcm16(freqHz = 170.0, sampleRate = rateBaritone, samples = 800, amplitude = 8000)
        val clarityTone = generateSinePcm16(freqHz = 2600.0, sampleRate = rateBaritone, samples = 800, amplitude = 8000)

        val chestOut = DeepBassAudioDsp.applyBaritoneWarmth(chestTone, DeepBassAudioDsp.FilterState(), rateBaritone)
        val clarityOut = DeepBassAudioDsp.applyBaritoneWarmth(clarityTone, DeepBassAudioDsp.FilterState(), rateBaritone)

        assertEquals(chestTone.size, chestOut.size)
        assertEquals(clarityTone.size, clarityOut.size)
        assertTrue(DeepBassAudioDsp.computeNormalizedEnergy(chestOut) >= 0.70f)
        assertTrue(
            "Consonant presence band (2.6 kHz) must stay crisp and intelligible",
            DeepBassAudioDsp.computeNormalizedEnergy(clarityOut) >= 0.70f
        )
    }

    @Test
    fun `firebase failover treats 429 and 503 as transient while surfacing app check 403 immediately`() {
        assertEquals("gemini-4-hydrogen", FirebaseAiFailover.PRIMARY_MODEL)
        assertEquals("gemini-3.5-flash-lite", FirebaseAiFailover.FALLBACK_MODEL)

        assertTrue(FirebaseAiFailover.isTransientServerMessage("HTTP 503 Service Unavailable"))
        assertTrue(FirebaseAiFailover.isTransientServerMessage("429 Resource exhausted"))
        assertTrue(FirebaseAiFailover.isTransientServerMessage("504 Deadline exceeded"))

        assertFalse(FirebaseAiFailover.isTransientServerMessage("HTTP 403 App Check token is invalid"))
        assertFalse(FirebaseAiFailover.isTransientServerMessage("HTTP 400 Invalid argument"))
        assertFalse(FirebaseAiFailover.isTransientAiFailure(IllegalStateException("HTTP 403 App Check")))

        val friendlyAppCheck = FirebaseAiFailover.formatFriendlyError(
            IllegalStateException("HTTP 403 App Check token rejected")
        )
        assertTrue(friendlyAppCheck.contains("App Check", ignoreCase = true))
        assertTrue(friendlyAppCheck.contains("Firebase Diagnostics", ignoreCase = true))

        val friendlyNotInit = FirebaseAiFailover.formatFriendlyError(
            IllegalStateException("Default FirebaseApp is not initialized in this process")
        )
        assertTrue(friendlyNotInit.contains("not initialized", ignoreCase = true))
    }

    @Test
    fun `wav parser extracts mono 16 bit pcm from mono and stereo wav buffers`() {
        val samplePcm = generateSinePcm16(freqHz = 140.0, sampleRate = 22050, samples = 120, amplitude = 6000)
        val monoWav = buildWavHeader(channels = 1, sampleRate = 22050, pcmDataSize = samplePcm.size) + samplePcm
        val parsedMono = DeepBassAudioDsp.extractMonoPcm16FromWav(monoWav)
        assertNotNull(parsedMono)
        assertEquals(22050, parsedMono!!.sampleRate)
        assertEquals(samplePcm.size, parsedMono.pcmBytes.size)

        val stereoPcm = ByteArray(samplePcm.size * 2)
        for (i in 0 until 120) {
            stereoPcm[i * 4] = samplePcm[i * 2]
            stereoPcm[i * 4 + 1] = samplePcm[i * 2 + 1]
            stereoPcm[i * 4 + 2] = samplePcm[i * 2]
            stereoPcm[i * 4 + 3] = samplePcm[i * 2 + 1]
        }
        val stereoWav = buildWavHeader(channels = 2, sampleRate = 24000, pcmDataSize = stereoPcm.size) + stereoPcm
        val parsedStereo = DeepBassAudioDsp.extractMonoPcm16FromWav(stereoWav)
        assertNotNull(parsedStereo)
        assertEquals(24000, parsedStereo!!.sampleRate)
        assertEquals(samplePcm.size, parsedStereo.pcmBytes.size)

        assertNull(DeepBassAudioDsp.extractMonoPcm16FromWav(byteArrayOf(1, 2, 3, 4)))
    }

    private fun generateSinePcm16(freqHz: Double, sampleRate: Int, samples: Int, amplitude: Int): ByteArray {
        val buf = ByteArray(samples * 2)
        for (i in 0 until samples) {
            val s = (sin(2.0 * PI * freqHz * i / sampleRate) * amplitude).toInt()
                .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
            buf[i * 2] = (s and 0xFF).toByte()
            buf[i * 2 + 1] = ((s shr 8) and 0xFF).toByte()
        }
        return buf
    }

    private fun buildWavHeader(channels: Int, sampleRate: Int, pcmDataSize: Int): ByteArray {
        val byteRate = sampleRate * channels * 2
        val bb = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        bb.put("RIFF".toByteArray(Charsets.US_ASCII))
        bb.putInt(36 + pcmDataSize)
        bb.put("WAVE".toByteArray(Charsets.US_ASCII))
        bb.put("fmt ".toByteArray(Charsets.US_ASCII))
        bb.putInt(16)
        bb.putShort(1)
        bb.putShort(channels.toShort())
        bb.putInt(sampleRate)
        bb.putInt(byteRate)
        bb.putShort((channels * 2).toShort())
        bb.putShort(16)
        bb.put("data".toByteArray(Charsets.US_ASCII))
        bb.putInt(pcmDataSize)
        return bb.array()
    }
}

package com.example

import com.example.ai.FallbackTtsManager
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
    fun `deep baritone is default preset and all male presets use heavy baritone pitch scaling`() {
        val defaultState = ArcSettingsState()
        assertEquals(MaleVoicePreset.DEEP_BARITONE, defaultState.maleVoicePreset)
        assertTrue(defaultState.deepBassBoostEnabled)

        assertEquals(3, MaleVoicePreset.entries.size)
        assertEquals("Algenib", MaleVoicePreset.DEEP_BARITONE.geminiVoiceName)
        assertEquals("Charon", MaleVoicePreset.BRITISH_JARVIS.geminiVoiceName)
        assertEquals("Orus", MaleVoicePreset.WARM_COMPANION.geminiVoiceName)
        assertTrue(MaleVoicePreset.DEEP_BARITONE.deepBassPitchMultiplier <= 0.72f)
        assertTrue(MaleVoicePreset.BRITISH_JARVIS.deepBassPitchMultiplier <= 0.78f)
        assertTrue(MaleVoicePreset.WARM_COMPANION.deepBassPitchMultiplier <= 0.82f)
        assertTrue(
            MaleVoicePreset.DEEP_BARITONE.deepBassPitchMultiplier <
                MaleVoicePreset.BRITISH_JARVIS.deepBassPitchMultiplier
        )
    }

    @Test
    fun `voice profile v2 migration promotes legacy british jarvis default to deep baritone`() {
        assertEquals(
            MaleVoicePreset.DEEP_BARITONE,
            ArcPreferences.resolveEffectiveVoicePreset("BRITISH_JARVIS", storedVersion = 1)
        )
        assertEquals(
            MaleVoicePreset.DEEP_BARITONE,
            ArcPreferences.resolveEffectiveVoicePreset(null, storedVersion = 1)
        )
        assertEquals(
            MaleVoicePreset.BRITISH_JARVIS,
            ArcPreferences.resolveEffectiveVoicePreset("BRITISH_JARVIS", storedVersion = 2)
        )
        assertEquals(
            MaleVoicePreset.WARM_COMPANION,
            ArcPreferences.resolveEffectiveVoicePreset("WARM_COMPANION", storedVersion = 2)
        )
    }

    @Test
    fun `deep bass dsp lowers playback sample rate boosts chest frequencies and avoids clipping`() {
        val rateOff = DeepBassAudioDsp.effectiveSampleRate(24000, 0.69f, deepBassEnabled = false)
        val rateBaritone = DeepBassAudioDsp.effectiveSampleRate(
            24000,
            MaleVoicePreset.DEEP_BARITONE.deepBassPitchMultiplier,
            deepBassEnabled = true
        )
        val rateJarvis = DeepBassAudioDsp.effectiveSampleRate(
            24000,
            MaleVoicePreset.BRITISH_JARVIS.deepBassPitchMultiplier,
            deepBassEnabled = true
        )

        assertEquals(24000, rateOff)
        assertTrue(rateBaritone in 15500..17500)
        assertTrue(rateJarvis in 17000..19000)
        assertTrue(rateBaritone < rateJarvis)

        // Generate 150 Hz chest tone vs 4200 Hz high tone and confirm DSP weights chest energy higher
        val bassTone = generateSinePcm16(freqHz = 150.0, sampleRate = rateBaritone, samples = 800, amplitude = 8000)
        val highTone = generateSinePcm16(freqHz = 4200.0, sampleRate = rateBaritone, samples = 800, amplitude = 8000)

        val bassOut = DeepBassAudioDsp.applyBaritoneWarmth(bassTone, DeepBassAudioDsp.FilterState(), rateBaritone)
        val highOut = DeepBassAudioDsp.applyBaritoneWarmth(highTone, DeepBassAudioDsp.FilterState(), rateBaritone)

        assertEquals(bassTone.size, bassOut.size)
        assertEquals(highTone.size, highOut.size)
        assertTrue(
            DeepBassAudioDsp.computeNormalizedEnergy(bassOut) >
                DeepBassAudioDsp.computeNormalizedEnergy(highOut)
        )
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

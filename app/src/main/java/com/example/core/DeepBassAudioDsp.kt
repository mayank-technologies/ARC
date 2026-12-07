package com.example.core

import android.media.audiofx.BassBoost
import android.media.audiofx.Equalizer
import android.util.Log
import kotlin.math.abs
import kotlin.math.roundToInt

private const val TAG = "DeepBassAudioDsp"

/**
 * Shared ultra-heavy baritone DSP & hardware audio effects chain used across:
 * 1) Gemini Live bidirectional voice playback
 * 2) Gemini 3.1 Flash TTS Male & ElevenLabs HD chat/briefing playback
 * 3) Offline Android Device Male TTS WAV playback
 *
 * Designed specifically for mobile phone micro-speakers as well as headphones:
 * - Sample-rate pitch lowering (0.69x default on Deep Baritone) for natural, artifact-free deep fundamentals.
 * - Dual-band chest-bass warmth (~165 Hz sub-chest + ~340 Hz speaker-audible chest resonance)
 *   plus subtle warm harmonic saturation so mobile speakers project unmistakable "bhari" weight.
 * - Gentle bright-edge de-harshing (>2.8 kHz) and soft peak limiting to prevent tinny treble or clipping.
 * - Hardware BassBoost (1000 max strength) + sculpted baritone Equalizer curve.
 */
object DeepBassAudioDsp {

    data class FilterState(
        var chestLowPass: Float = 0f,
        var bodyLowPass: Float = 0f,
        var smoothPrev: Float = 0f
    ) {
        fun reset() {
            chestLowPass = 0f
            bodyLowPass = 0f
            smoothPrev = 0f
        }
    }

    data class WavPcm(
        val pcmBytes: ByteArray,
        val sampleRate: Int
    )

    class AttachedAudioEffects(
        private val bassBoost: BassBoost?,
        private val equalizer: Equalizer?
    ) {
        fun release() {
            runCatching {
                bassBoost?.enabled = false
                bassBoost?.release()
            }
            runCatching {
                equalizer?.enabled = false
                equalizer?.release()
            }
        }
    }

    fun effectiveSampleRate(
        baseSampleRate: Int,
        pitchMultiplier: Float,
        deepBassEnabled: Boolean
    ): Int {
        if (!deepBassEnabled) return baseSampleRate
        val safeMult = pitchMultiplier.coerceIn(0.65f, 0.98f)
        return (baseSampleRate * safeMult).roundToInt().coerceIn(13000, baseSampleRate)
    }

    /**
     * Applies dual-band chest resonance (~165 Hz sub-chest + ~340 Hz mobile-speaker chest body),
     * warm harmonic enrichment, upper-treble smoothing, and soft headroom limiting to 16-bit LE mono PCM.
     */
    fun applyBaritoneWarmth(
        pcmBytes: ByteArray,
        state: FilterState,
        sampleRate: Int = 16560
    ): ByteArray {
        if (pcmBytes.size < 2) return pcmBytes
        val evenLimit = pcmBytes.size - (pcmBytes.size % 2)
        if (evenLimit < 2) return pcmBytes
        val out = ByteArray(pcmBytes.size)
        val safeFs = sampleRate.coerceAtLeast(8000).toFloat()

        // ~165 Hz sub-chest shelf
        val omegaChest = (2.0 * Math.PI * 165.0).toFloat()
        val alphaChest = (omegaChest / (omegaChest + safeFs)).coerceIn(0.03f, 0.25f)

        // ~340 Hz warm chest body (critical for audible weight on small phone micro-speakers)
        val omegaBody = (2.0 * Math.PI * 340.0).toFloat()
        val alphaBody = (omegaBody / (omegaBody + safeFs)).coerceIn(0.05f, 0.38f)

        var chestLp = state.chestLowPass
        var bodyLp = state.bodyLowPass
        var prev = state.smoothPrev
        var i = 0
        while (i < evenLimit) {
            val raw = ((pcmBytes[i + 1].toInt() shl 8) or (pcmBytes[i].toInt() and 0xFF)).toShort().toFloat()

            chestLp += alphaChest * (raw - chestLp)
            bodyLp += alphaBody * (raw - bodyLp)

            // Soften upper-treble harshness/tinny fizz while preserving clear consonants
            val smoothed = 0.68f * raw + 0.32f * prev
            prev = smoothed

            // Subtle warm saturation on sub-chest band creates rich 2nd/3rd harmonics audible on phone speakers
            val chestDriven = chestLp * (1.28f / (1.0f + 0.28f * (abs(chestLp) / 18000f)))
            val bodyWeight = bodyLp - chestLp * 0.35f

            val rawMix = (smoothed * 0.72f) + (chestDriven * 0.66f) + (bodyWeight * 0.44f)

            // Soft-knee limiter near full-scale so heavy bass stays clean without digital crackle
            val limited = softLimitSample(rawMix)
            val clamped = limited.roundToInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
            out[i] = (clamped and 0xFF).toByte()
            out[i + 1] = ((clamped shr 8) and 0xFF).toByte()
            i += 2
        }
        state.chestLowPass = chestLp
        state.bodyLowPass = bodyLp
        state.smoothPrev = prev
        return out
    }

    private fun softLimitSample(sample: Float): Float {
        val threshold = 27500f
        val magnitude = abs(sample)
        if (magnitude <= threshold) return sample
        val excess = magnitude - threshold
        val maxExcess = 5200f
        val compressed = threshold + (maxExcess * (excess / (excess + maxExcess)))
        return if (sample >= 0f) compressed else -compressed
    }

    fun computeNormalizedEnergy(pcmBytes: ByteArray): Float {
        if (pcmBytes.size < 2) return 0f
        var energySum = 0.0
        var i = 0
        val evenLimit = pcmBytes.size - 1
        while (i < evenLimit) {
            val sample = ((pcmBytes[i + 1].toInt() shl 8) or (pcmBytes[i].toInt() and 0xFF)).toShort()
            energySum += abs(sample.toInt())
            i += 2
        }
        val sampleCount = (evenLimit / 2).coerceAtLeast(1)
        return ((energySum / sampleCount) / 6000.0).toFloat().coerceIn(0.14f, 0.98f)
    }

    /**
     * Parses a standard RIFF WAV byte array (produced by offline TextToSpeech.synthesizeToFile)
     * into 16-bit mono PCM bytes + sample rate so offline fallback uses full DeepBassAudioDsp.
     */
    fun extractMonoPcm16FromWav(wavBytes: ByteArray): WavPcm? {
        if (wavBytes.size < 44) return null
        if (wavBytes[0] != 'R'.code.toByte() ||
            wavBytes[1] != 'I'.code.toByte() ||
            wavBytes[2] != 'F'.code.toByte() ||
            wavBytes[3] != 'F'.code.toByte() ||
            wavBytes[8] != 'W'.code.toByte() ||
            wavBytes[9] != 'A'.code.toByte() ||
            wavBytes[10] != 'V'.code.toByte() ||
            wavBytes[11] != 'E'.code.toByte()
        ) {
            return null
        }

        var audioFormat = 1
        var channels = 1
        var sampleRate = 22050
        var bitsPerSample = 16
        var dataOffset = -1
        var dataLength = 0

        var pos = 12
        while (pos + 8 <= wavBytes.size) {
            val chunkId = String(wavBytes, pos, 4, Charsets.US_ASCII)
            val chunkSize = readLeInt(wavBytes, pos + 4)
            val bodyStart = pos + 8
            if (chunkSize < 0 || bodyStart + chunkSize > wavBytes.size) break
            when (chunkId) {
                "fmt " -> if (chunkSize >= 16) {
                    audioFormat = readLeShort(wavBytes, bodyStart)
                    channels = readLeShort(wavBytes, bodyStart + 2)
                    sampleRate = readLeInt(wavBytes, bodyStart + 4)
                    bitsPerSample = readLeShort(wavBytes, bodyStart + 14)
                }
                "data" -> {
                    dataOffset = bodyStart
                    dataLength = chunkSize
                    break
                }
            }
            pos = bodyStart + chunkSize + (chunkSize and 1)
        }

        if (dataOffset < 0 || dataLength < 2 || audioFormat != 1 || bitsPerSample != 16) return null
        if (sampleRate !in 8000..48000) return null

        val rawPcm = wavBytes.copyOfRange(dataOffset, dataOffset + dataLength)
        val monoPcm = when (channels) {
            1 -> rawPcm
            2 -> downmixStereo16ToMono(rawPcm)
            else -> return null
        }
        return WavPcm(pcmBytes = monoPcm, sampleRate = sampleRate)
    }

    private fun downmixStereo16ToMono(stereoBytes: ByteArray): ByteArray {
        val frameCount = stereoBytes.size / 4
        val mono = ByteArray(frameCount * 2)
        for (f in 0 until frameCount) {
            val sIdx = f * 4
            val left = ((stereoBytes[sIdx + 1].toInt() shl 8) or (stereoBytes[sIdx].toInt() and 0xFF)).toShort().toInt()
            val right = ((stereoBytes[sIdx + 3].toInt() shl 8) or (stereoBytes[sIdx + 2].toInt() and 0xFF)).toShort().toInt()
            val avg = ((left + right) / 2).coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
            val mIdx = f * 2
            mono[mIdx] = (avg and 0xFF).toByte()
            mono[mIdx + 1] = ((avg shr 8) and 0xFF).toByte()
        }
        return mono
    }

    private fun readLeShort(bytes: ByteArray, offset: Int): Int {
        return (bytes[offset].toInt() and 0xFF) or ((bytes[offset + 1].toInt() and 0xFF) shl 8)
    }

    private fun readLeInt(bytes: ByteArray, offset: Int): Int {
        return (bytes[offset].toInt() and 0xFF) or
            ((bytes[offset + 1].toInt() and 0xFF) shl 8) or
            ((bytes[offset + 2].toInt() and 0xFF) shl 16) or
            ((bytes[offset + 3].toInt() and 0xFF) shl 24)
    }

    fun attachEffects(audioSessionId: Int): AttachedAudioEffects {
        if (audioSessionId <= 0) return AttachedAudioEffects(null, null)

        val bass = runCatching {
            BassBoost(0, audioSessionId).apply {
                if (strengthSupported) {
                    setStrength(1000.toShort())
                }
                enabled = true
            }
        }.onFailure {
            Log.d(TAG, "BassBoost unavailable on session $audioSessionId: ${it.message}")
        }.getOrNull()

        val eq = runCatching {
            Equalizer(0, audioSessionId).apply {
                val range = bandLevelRange
                val bands = numberOfBands.toInt()
                if (range != null && range.size >= 2 && bands > 0) {
                    val minLvl = range[0].toInt()
                    val maxLvl = range[1].toInt()
                    for (b in 0 until bands) {
                        val centerHz = getCenterFreq(b.toShort()) / 1000 // mHz -> Hz
                        val targetLevel = when {
                            centerHz <= 130 -> (maxLvl * 0.96f).roundToInt()
                            centerHz <= 320 -> (maxLvl * 0.84f).roundToInt()
                            centerHz <= 600 -> (maxLvl * 0.38f).roundToInt()
                            centerHz <= 1600 -> (minLvl * 0.15f).roundToInt()
                            centerHz <= 3500 -> (minLvl * 0.30f).roundToInt()
                            else -> (minLvl * 0.48f).roundToInt()
                        }.coerceIn(minLvl, maxLvl)
                        setBandLevel(b.toShort(), targetLevel.toShort())
                    }
                    enabled = true
                }
            }
        }.onFailure {
            Log.d(TAG, "Equalizer unavailable on session $audioSessionId: ${it.message}")
        }.getOrNull()

        return AttachedAudioEffects(bass, eq)
    }
}

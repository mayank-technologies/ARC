package com.example.core

import android.media.audiofx.BassBoost
import android.media.audiofx.Equalizer
import android.util.Log
import kotlin.math.abs
import kotlin.math.roundToInt

private const val TAG = "DeepBassAudioDsp"

/**
 * Optional warm-baritone DSP & hardware audio effects chain used when the user explicitly
 * enables "Deep Bass Resonance" or selects a deeper preset.
 *
 * When deepBassEnabled is false (default Tony Stark JARVIS clarity mode) or pitchMultiplier >= 0.99f,
 * audio plays at its native 1.00x sample rate with zero pitch slowdown and full consonant crispness.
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
        if (!deepBassEnabled || pitchMultiplier >= 0.99f) return baseSampleRate
        val safeMult = pitchMultiplier.coerceIn(0.86f, 1.00f)
        return (baseSampleRate * safeMult).roundToInt().coerceIn(18000, baseSampleRate)
    }

    /**
     * Shapes 16-bit LE mono PCM with light ~185 Hz warmth + crisp ~2.0 kHz vocal presence
     * when optional Deep Bass Resonance is turned on, keeping words sharp and unmuffled.
     */
    fun applyBaritoneWarmth(
        pcmBytes: ByteArray,
        state: FilterState,
        sampleRate: Int = 24000
    ): ByteArray {
        if (pcmBytes.size < 2) return pcmBytes
        val evenLimit = pcmBytes.size - (pcmBytes.size % 2)
        if (evenLimit < 2) return pcmBytes
        val out = ByteArray(pcmBytes.size)
        val safeFs = sampleRate.coerceAtLeast(8000).toFloat()

        // ~185 Hz light chest shelf
        val omegaChest = (2.0 * Math.PI * 185.0).toFloat()
        val alphaChest = (omegaChest / (omegaChest + safeFs)).coerceIn(0.03f, 0.22f)

        // ~2.0 kHz clarity presence reference
        val omegaPresence = (2.0 * Math.PI * 2000.0).toFloat()
        val alphaPresence = (omegaPresence / (omegaPresence + safeFs)).coerceIn(0.18f, 0.65f)

        var chestLp = state.chestLowPass
        var presenceLp = state.bodyLowPass
        var prev = state.smoothPrev
        var i = 0
        while (i < evenLimit) {
            val raw = ((pcmBytes[i + 1].toInt() shl 8) or (pcmBytes[i].toInt() and 0xFF)).toShort().toFloat()

            chestLp += alphaChest * (raw - chestLp)
            presenceLp += alphaPresence * (raw - presenceLp)
            prev = raw

            val presenceEdge = raw - presenceLp
            val rawMix = (raw * 0.94f) + (chestLp * 0.16f) + (presenceEdge * 0.14f)
            val limited = softLimitSample(rawMix)
            val clamped = limited.roundToInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
            out[i] = (clamped and 0xFF).toByte()
            out[i + 1] = ((clamped shr 8) and 0xFF).toByte()
            i += 2
        }
        state.chestLowPass = chestLp
        state.bodyLowPass = presenceLp
        state.smoothPrev = prev
        return out
    }

    private fun softLimitSample(sample: Float): Float {
        val threshold = 28500f
        val magnitude = abs(sample)
        if (magnitude <= threshold) return sample
        val excess = magnitude - threshold
        val maxExcess = 4200f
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
     * into 16-bit mono PCM bytes + sample rate.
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
                    setStrength(320.toShort())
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
                            centerHz <= 250 -> (maxLvl * 0.25f).roundToInt()
                            centerHz <= 1000 -> 0
                            centerHz <= 3600 -> (maxLvl * 0.22f).roundToInt()
                            else -> 0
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

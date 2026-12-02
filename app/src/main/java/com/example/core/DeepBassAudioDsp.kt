package com.example.core

import android.media.audiofx.BassBoost
import android.media.audiofx.Equalizer
import android.util.Log
import kotlin.math.abs
import kotlin.math.roundToInt

private const val TAG = "DeepBassAudioDsp"

/**
 * Shared deep-baritone DSP & hardware audio effects chain used across BOTH
 * Gemini Live bidirectional voice playback and chat/briefing TTS playback.
 *
 * Combines:
 * 1) Sample-rate pitch lowering for natural artifact-free chest baritone depth.
 * 2) Stateful 16-bit PCM low-shelf chest-bass boost + upper-harshness smoothing
 *    (guarantees audible warmth even on small phone micro-speakers).
 * 3) Android hardware BassBoost + multi-band Equalizer (~60Hz-230Hz boost).
 */
object DeepBassAudioDsp {

    data class FilterState(
        var lowPass: Float = 0f,
        var smoothPrev: Float = 0f
    ) {
        fun reset() {
            lowPass = 0f
            smoothPrev = 0f
        }
    }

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
        val safeMult = pitchMultiplier.coerceIn(0.72f, 0.98f)
        return (baseSampleRate * safeMult).roundToInt().coerceIn(14000, baseSampleRate)
    }

    /**
     * Applies a warm low-shelf chest resonance boost (~210 Hz) and subtle bright-edge smoothing
     * directly on 16-bit little-endian mono PCM audio so mobile speakers deliver heavy baritone presence.
     */
    fun applyBaritoneWarmth(
        pcmBytes: ByteArray,
        state: FilterState,
        sampleRate: Int = 20000
    ): ByteArray {
        if (pcmBytes.size < 2) return pcmBytes
        val out = ByteArray(pcmBytes.size)
        // ~210 Hz 1-pole low-pass alpha = 2*pi*fc / (2*pi*fc + fs)
        val fc = 210f
        val omega = (2.0 * Math.PI * fc).toFloat()
        val alpha = (omega / (omega + sampleRate.coerceAtLeast(8000))).coerceIn(0.03f, 0.22f)

        var lp = state.lowPass
        var prev = state.smoothPrev
        var i = 0
        val evenLimit = pcmBytes.size - 1
        while (i < evenLimit) {
            val raw = ((pcmBytes[i + 1].toInt() shl 8) or (pcmBytes[i].toInt() and 0xFF)).toShort().toFloat()
            lp += alpha * (raw - lp)
            // Soften upper-treble harshness while preserving consonant clarity
            val smoothed = 0.78f * raw + 0.22f * prev
            prev = smoothed
            // Add warm chest-bass body and keep slight headroom against digital clipping
            val shaped = (smoothed * 0.88f) + (lp * 0.62f)
            val clamped = shaped.roundToInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
            out[i] = (clamped and 0xFF).toByte()
            out[i + 1] = ((clamped shr 8) and 0xFF).toByte()
            i += 2
        }
        state.lowPass = lp
        state.smoothPrev = prev
        return out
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
        return ((energySum / sampleCount) / 6200.0).toFloat().coerceIn(0.14f, 0.98f)
    }

    fun attachEffects(audioSessionId: Int): AttachedAudioEffects {
        if (audioSessionId <= 0) return AttachedAudioEffects(null, null)

        val bass = runCatching {
            BassBoost(0, audioSessionId).apply {
                if (strengthSupported) {
                    setStrength(850.toShort())
                }
                enabled = true
            }
        }.onFailure {
            Log.d(TAG, "BassBoost unavailable on session $audioSessionId: ${it.message}")
        }.getOrNull()

        val eq = runCatching {
            Equalizer(0, audioSessionId).apply {
                val range = bandLevelRange
                val minLvl = range[0].toInt()
                val maxLvl = range[1].toInt()
                val bands = numberOfBands.toInt()
                for (b in 0 until bands) {
                    val centerHz = getCenterFreq(b.toShort()) / 1000 // mHz -> Hz
                    val targetLevel = when {
                        centerHz <= 120 -> (maxLvl * 0.78f).roundToInt()
                        centerHz <= 320 -> (maxLvl * 0.62f).roundToInt()
                        centerHz <= 1200 -> 0
                        centerHz <= 4500 -> (minLvl * 0.20f).roundToInt()
                        else -> (minLvl * 0.35f).roundToInt()
                    }.coerceIn(minLvl, maxLvl)
                    setBandLevel(b.toShort(), targetLevel.toShort())
                }
                enabled = true
            }
        }.onFailure {
            Log.d(TAG, "Equalizer unavailable on session $audioSessionId: ${it.message}")
        }.getOrNull()

        return AttachedAudioEffects(bass, eq)
    }
}

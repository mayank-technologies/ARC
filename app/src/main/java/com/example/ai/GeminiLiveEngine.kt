package com.example.ai

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.media.audiofx.Visualizer
import android.util.Log
import androidx.core.content.ContextCompat
import com.example.core.AudioRoutingController
import com.example.core.ContextDetector
import com.example.core.DeepBassAudioDsp
import com.example.data.local.ArcLocalRepository
import com.example.data.prefs.MaleVoicePreset
import com.example.data.prefs.VoicePathStatus
import com.google.firebase.Firebase
import com.google.firebase.ai.ai
import com.google.firebase.ai.type.AudioTranscriptionConfig
import com.google.firebase.ai.type.FunctionCallPart
import com.google.firebase.ai.type.FunctionResponsePart
import com.google.firebase.ai.type.GenerativeBackend
import com.google.firebase.ai.type.InlineData
import com.google.firebase.ai.type.InlineDataPart
import com.google.firebase.ai.type.LiveServerContent
import com.google.firebase.ai.type.LiveServerToolCall
import com.google.firebase.ai.type.LiveSession
import com.google.firebase.ai.type.PublicPreviewAPI
import com.google.firebase.ai.type.ResponseModality
import com.google.firebase.ai.type.SpeechConfig
import com.google.firebase.ai.type.Voice
import com.google.firebase.ai.type.content
import com.google.firebase.ai.type.liveGenerationConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs
import kotlin.math.sin

private const val TAG = "GeminiLiveEngine"

enum class VoiceEngineState {
    IDLE,
    CONNECTING,
    LISTENING,
    SPEAKING,
    PROCESSING,
    FALLBACK_LIMITED,
    ERROR
}

enum class ModelTier(val modelName: String, val label: String) {
    TIER_0_LIVE_3_1("gemini-3.1-flash-live-preview", "Tier 0: Gemini 3.1 Live HD"),
    TIER_1_NATIVE_AFFECTIVE("gemini-2.5-flash-native-audio-preview-12-2025", "Tier 1: Native Audio 2.5"),
    TIER_2_NATIVE_STANDARD("gemini-2.5-flash-native-audio-preview-09-2025", "Tier 2: Native Audio Fallback"),
    TIER_3_TEXT_TTS("gemini-4-hydrogen", "Tier 3: ElevenLabs / Fallback TTS")
}

/**
 * Core Gemini Live bidirectional voice engine with:
 * - 4-tier model fallback (Gemini 3.1 Live -> 2.5 Native Audio -> Gemini 3.1 Flash TTS Male)
 * - Male-only JARVIS presets (Charon / Orus / Algenib) defaulting to crisp 1.0x Tony Stark JARVIS
 * - Wideband speaker/headset audio routing (USAGE_MEDIA) so phone speakers sound crystal clear
 * - Context-aware conversational pacing (GREETING / FACTUAL / CASUAL / EMPATHETIC)
 * - Real-time waveform bar levels (32 bars) that never flicker/collapse during silence gaps
 * - Multimodal camera/image analysis via gemini-4-hydrogen with gemini-3.5-flash-lite failover
 */
@OptIn(PublicPreviewAPI::class)
class GeminiLiveEngine(
    private val context: Context,
    private val repository: ArcLocalRepository,
    private val toolRegistry: ArcToolRegistry,
    private val fallbackTts: FallbackTtsManager,
    private val claudeClient: ClaudeReasoningClient,
    private val audioRouting: AudioRoutingController
) {
    private val _engineState = MutableStateFlow(VoiceEngineState.IDLE)
    val engineState = _engineState.asStateFlow()

    private val _activeTier = MutableStateFlow(ModelTier.TIER_0_LIVE_3_1)
    val activeTier = _activeTier.asStateFlow()

    private val _waveformBars = MutableStateFlow(List(32) { 0.12f })
    val waveformBars = _waveformBars.asStateFlow()

    private val _speechEnergy = MutableStateFlow(0f)
    val speechEnergy = _speechEnergy.asStateFlow()

    private val _statusMessage = MutableStateFlow("Ready")
    val statusMessage = _statusMessage.asStateFlow()

    private val _voicePathStatus = MutableStateFlow(VoicePathStatus.IDLE)
    val voicePathStatus = _voicePathStatus.asStateFlow()

    private var liveSession: LiveSession? = null
    private var visualizer: Visualizer? = null
    private var waveformJob: Job? = null
    private var inputTranscriptBuffer = StringBuilder()
    private var outputTranscriptBuffer = StringBuilder()
    private var lastTranscriptTime = 0L

    private val desiredLiveActive = AtomicBoolean(false)
    private val ttsGated = AtomicBoolean(false)
    private val toolResponseMutex = Mutex()

    @Volatile
    private var liveDeepBassEnabled: Boolean = false

    @Volatile
    private var liveMalePreset: MaleVoicePreset = MaleVoicePreset.BRITISH_JARVIS

    @Volatile
    private var liveOutputEnergy: Float = 0f

    private val primaryVisionModel by lazy {
        FirebaseAiFailover.createModel(
            modelName = FirebaseAiFailover.PRIMARY_MODEL,
            thinkingLevel = com.google.firebase.ai.type.ThinkingLevel.LOW
        )
    }

    private val fallbackVisionModel by lazy {
        FirebaseAiFailover.createModel(
            modelName = FirebaseAiFailover.FALLBACK_MODEL,
            thinkingLevel = com.google.firebase.ai.type.ThinkingLevel.MINIMAL
        )
    }

    fun updateLiveBassConfig(preset: MaleVoicePreset, deepBassEnabled: Boolean) {
        liveMalePreset = preset
        liveDeepBassEnabled = deepBassEnabled
    }

    private fun hasMicPermission(): Boolean = ContextCompat.checkSelfPermission(
        context, Manifest.permission.RECORD_AUDIO
    ) == PackageManager.PERMISSION_GRANTED

    @SuppressLint("MissingPermission")
    suspend fun startLiveSession(
        userName: String,
        maleVoicePreset: MaleVoicePreset = MaleVoicePreset.BRITISH_JARVIS,
        deepBassEnabled: Boolean = false,
        scope: CoroutineScope,
        onTranscriptUpdate: (role: String, text: String) -> Unit
    ) {
        if (!hasMicPermission()) {
            desiredLiveActive.set(false)
            _engineState.value = VoiceEngineState.ERROR
            _statusMessage.value = "Microphone permission required for voice session."
            return
        }

        // Clean up any previous session cleanly before marking the new session desired
        stopLiveSession()
        desiredLiveActive.set(true)
        liveMalePreset = maleVoicePreset
        liveDeepBassEnabled = deepBassEnabled

        val selectedGeminiVoice = maleVoicePreset.geminiVoiceName
        val voiceLabel = "Male • ${maleVoicePreset.label}"

        val liveTiers = listOf(
            ModelTier.TIER_0_LIVE_3_1,
            ModelTier.TIER_1_NATIVE_AFFECTIVE,
            ModelTier.TIER_2_NATIVE_STANDARD
        )

        var wasConnectedOnce = false
        var reconnectAttempt = 0
        var finalLastError: Exception? = null

        startWaveformVisualizer(scope)

        while (currentCoroutineContext().isActive && desiredLiveActive.get() && hasMicPermission()) {
            _engineState.value = VoiceEngineState.CONNECTING
            _statusMessage.value = if (reconnectAttempt == 0) {
                "Connecting to ARC Live HD..."
            } else {
                "Reconnecting ARC Live ($reconnectAttempt/${LiveReconnectPolicy.maxAttemptsFor(wasConnectedOnce)})..."
            }

            val memories = repository.getAllMemories().map { it.factText }
            val systemPrompt = ContextDetector.buildSystemPrompt(userName, memories)

            var connectedSession: LiveSession? = null
            var chosenTier = ModelTier.TIER_0_LIVE_3_1
            var attemptError: Exception? = null

            for (tier in liveTiers) {
                if (!desiredLiveActive.get() || !currentCoroutineContext().isActive) break
                try {
                    val liveModel = Firebase.ai(backend = GenerativeBackend.googleAI()).liveModel(
                        modelName = tier.modelName,
                        generationConfig = liveGenerationConfig {
                            responseModality = ResponseModality.AUDIO
                            speechConfig = SpeechConfig(voice = Voice(selectedGeminiVoice))
                            temperature = 0.88f
                            inputAudioTranscription = AudioTranscriptionConfig()
                            outputAudioTranscription = AudioTranscriptionConfig()
                        },
                        systemInstruction = content { text(systemPrompt) },
                        tools = toolRegistry.buildTools()
                    )
                    connectedSession = withTimeout(25_000L) {
                        liveModel.connect()
                    }
                    chosenTier = tier
                    break
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "${tier.label} handshake failed: ${e.message}")
                    attemptError = e
                    finalLastError = e
                }
            }

            if (connectedSession != null && desiredLiveActive.get()) {
                wasConnectedOnce = true
                val sessionStartedAt = System.currentTimeMillis()
                liveSession = connectedSession
                _activeTier.value = chosenTier
                _voicePathStatus.value = VoicePathStatus.LIVE_HD
                _engineState.value = VoiceEngineState.LISTENING
                _statusMessage.value = "${chosenTier.label} • $voiceLabel"

                audioRouting.enterLiveVoiceMode()

                var sessionFailure: Exception? = null
                try {
                    runCustomDeepLiveConversation(
                        session = connectedSession,
                        onTranscriptUpdate = onTranscriptUpdate
                    )
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    sessionFailure = e
                    Log.w(TAG, "Live audio conversation ended with error: ${e.message}", e)
                } finally {
                    liveOutputEnergy = 0f
                    if (liveSession === connectedSession) {
                        liveSession = null
                    }
                    runCatching { connectedSession.stopReceiving() }
                    runCatching { connectedSession.close() }
                    audioRouting.exitLiveVoiceMode()
                }

                if (!desiredLiveActive.get() || !currentCoroutineContext().isActive) {
                    return
                }

                val elapsed = System.currentTimeMillis() - sessionStartedAt
                reconnectAttempt = LiveReconnectPolicy.nextAttemptCount(reconnectAttempt, elapsed)
                if (LiveReconnectPolicy.shouldAttemptReconnect(
                        attemptNumber = reconnectAttempt,
                        wasConnectedOnce = true,
                        desiredLiveActive = desiredLiveActive.get(),
                        hasMicPermission = hasMicPermission()
                    )
                ) {
                    val backoffMs = LiveReconnectPolicy.computeBackoffMs(reconnectAttempt)
                    Log.i(TAG, "Auto-reconnecting Live session (attempt $reconnectAttempt) in ${backoffMs}ms...")
                    _engineState.value = VoiceEngineState.CONNECTING
                    _statusMessage.value = "Connection interrupted — reconnecting ARC Live..."
                    delay(backoffMs)
                    continue
                } else {
                    finalLastError = sessionFailure ?: attemptError ?: IllegalStateException("Live session closed repeatedly")
                    break
                }
            } else {
                if (!desiredLiveActive.get() || !currentCoroutineContext().isActive) {
                    return
                }
                reconnectAttempt++
                if (LiveReconnectPolicy.shouldAttemptReconnect(
                        attemptNumber = reconnectAttempt,
                        wasConnectedOnce = wasConnectedOnce,
                        desiredLiveActive = desiredLiveActive.get(),
                        hasMicPermission = hasMicPermission()
                    )
                ) {
                    val backoffMs = LiveReconnectPolicy.computeBackoffMs(reconnectAttempt)
                    Log.i(TAG, "Retrying Live handshake (attempt $reconnectAttempt) in ${backoffMs}ms...")
                    _engineState.value = VoiceEngineState.CONNECTING
                    delay(backoffMs)
                    continue
                }
                finalLastError = attemptError ?: finalLastError
                break
            }
        }

        if (!desiredLiveActive.get()) {
            return
        }

        // Exhausted auto-reconnect retries -> keep Tier 3 ElevenLabs/Male TTS active cleanly
        _activeTier.value = ModelTier.TIER_3_TEXT_TTS
        _voicePathStatus.value = fallbackTts.voicePathStatus.value
        Log.w(TAG, "Live tiers unavailable (${finalLastError?.message}); Tier 3 ElevenLabs/TTS active.")
        _engineState.value = VoiceEngineState.FALLBACK_LIMITED
        _statusMessage.value = "Live unavailable — Fallback TTS active"
    }

    private data class LiveAudioChunk(
        val generation: Int,
        val pcmBytes: ByteArray,
        val baseSampleRate: Int
    )

    /**
     * Custom bidirectional Gemini Live audio pipeline replacing the SDK's unpitched player.
     * - Captures 16kHz echo-canceled mic audio via AudioRecord -> session.sendAudioRealtime()
     * - Plays received 24kHz PCM chunks through lowered-pitch AudioTrack + DeepBassAudioDsp
     *   (software chest-bass warmth + BassBoost + multi-band Equalizer)
     * - Supports instant barge-in queue flush on interruption, tool calling, and live transcripts
     */
    @SuppressLint("MissingPermission")
    private suspend fun runCustomDeepLiveConversation(
        session: LiveSession,
        onTranscriptUpdate: (role: String, text: String) -> Unit
    ) = coroutineScope {
        val audioQueue = Channel<LiveAudioChunk>(capacity = 256)
        val generation = AtomicInteger(0)
        val activeTrackRef = java.util.concurrent.atomic.AtomicReference<AudioTrack?>(null)

        val micJob = launch(Dispatchers.IO) {
            val sampleRate = 16000
            val minBuf = AudioRecord.getMinBufferSize(
                sampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            ).coerceAtLeast(2560)
            val recorder = AudioRecord(
                MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                sampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                minBuf * 2
            )
            var aec: AcousticEchoCanceler? = null
            var ns: NoiseSuppressor? = null
            if (recorder.state != AudioRecord.STATE_INITIALIZED) {
                recorder.release()
                throw IllegalStateException("AudioRecord initialization failed")
            }
            if (AcousticEchoCanceler.isAvailable()) {
                aec = runCatching {
                    AcousticEchoCanceler.create(recorder.audioSessionId)?.apply { enabled = true }
                }.getOrNull()
            }
            if (NoiseSuppressor.isAvailable()) {
                ns = runCatching {
                    NoiseSuppressor.create(recorder.audioSessionId)?.apply { enabled = true }
                }.getOrNull()
            }

            val chunkBuffer = ByteArray(1280) // 40ms @ 16kHz 16-bit mono
            try {
                recorder.startRecording()
                while (isActive && desiredLiveActive.get() && liveSession === session) {
                    val read = recorder.read(chunkBuffer, 0, chunkBuffer.size)
                    if (read > 0) {
                        // Gate mic upload while fallback TTS speaks so ARC never triggers on its own voice
                        if (fallbackTts.isSpeaking.value || ttsGated.get()) {
                            continue
                        }
                        val payload = chunkBuffer.copyOf(read)
                        if (_engineState.value == VoiceEngineState.LISTENING) {
                            liveOutputEnergy = (DeepBassAudioDsp.computeNormalizedEnergy(payload) * 0.6f)
                                .coerceIn(0.10f, 0.72f)
                        }
                        session.sendAudioRealtime(InlineData(payload, "audio/pcm"))
                    } else if (read < 0) {
                        Log.w(TAG, "AudioRecord read error code: $read")
                        delay(20L)
                    }
                }
            } finally {
                runCatching { recorder.stop() }
                runCatching { recorder.release() }
                runCatching { aec?.release() }
                runCatching { ns?.release() }
            }
        }

        val playerJob = launch(Dispatchers.IO) {
            var track: AudioTrack? = null
            var effects: DeepBassAudioDsp.AttachedAudioEffects? = null
            var currentRate = -1
            var currentBassEnabled = liveDeepBassEnabled
            var lastGen = generation.get()
            val filterState = DeepBassAudioDsp.FilterState()

            fun releasePlayer() {
                effects?.release()
                effects = null
                runCatching {
                    track?.pause()
                    track?.flush()
                    track?.stop()
                    track?.release()
                }
                track = null
                activeTrackRef.set(null)
                currentRate = -1
            }

            fun ensurePlayer(targetRate: Int, bassOn: Boolean): AudioTrack {
                val existing = track
                if (existing != null && currentRate == targetRate && currentBassEnabled == bassOn) {
                    return existing
                }
                releasePlayer()
                val minBuf = AudioTrack.getMinBufferSize(
                    targetRate,
                    AudioFormat.CHANNEL_OUT_MONO,
                    AudioFormat.ENCODING_PCM_16BIT
                ).coerceAtLeast(4800)

                val created = AudioTrack.Builder()
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build()
                    )
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(targetRate)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                            .build()
                    )
                    .setBufferSizeInBytes(minBuf * 3)
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .build()

                if (created.state != AudioTrack.STATE_INITIALIZED) {
                    runCatching { created.release() }
                    throw IllegalStateException("Live AudioTrack initialization failed at $targetRate Hz")
                }

                if (bassOn) {
                    effects = DeepBassAudioDsp.attachEffects(created.audioSessionId)
                }
                created.play()
                track = created
                activeTrackRef.set(created)
                currentRate = targetRate
                currentBassEnabled = bassOn
                filterState.reset()
                return created
            }

            try {
                for (chunk in audioQueue) {
                    val activeGen = generation.get()
                    if (chunk.generation != activeGen) {
                        continue
                    }
                    if (lastGen != activeGen) {
                        filterState.reset()
                        lastGen = activeGen
                    }
                    val bassOn = liveDeepBassEnabled
                    val preset = liveMalePreset
                    val targetRate = DeepBassAudioDsp.effectiveSampleRate(
                        baseSampleRate = chunk.baseSampleRate,
                        pitchMultiplier = preset.deepBassPitchMultiplier,
                        deepBassEnabled = bassOn
                    )
                    val player = ensurePlayer(targetRate, bassOn)
                    val outBytes = if (bassOn) {
                        DeepBassAudioDsp.applyBaritoneWarmth(chunk.pcmBytes, filterState, targetRate)
                    } else {
                        chunk.pcmBytes
                    }
                    if (chunk.generation == generation.get()) {
                        player.write(outBytes, 0, outBytes.size)
                        lastTranscriptTime = System.currentTimeMillis()
                        liveOutputEnergy = DeepBassAudioDsp.computeNormalizedEnergy(outBytes)
                    }
                }
            } finally {
                releasePlayer()
            }
        }

        val receiveJob = launch {
            session.receive().collect { message ->
                when (message) {
                    is LiveServerContent -> {
                        if (message.interrupted) {
                            generation.incrementAndGet()
                            while (audioQueue.tryReceive().isSuccess) {
                                // Drain stale buffered audio immediately for crisp barge-in
                            }
                            runCatching {
                                activeTrackRef.get()?.apply {
                                    pause()
                                    flush()
                                    play()
                                }
                            }
                            liveOutputEnergy = 0f
                            _engineState.value = VoiceEngineState.LISTENING
                        }

                        message.inputTranscription?.text?.takeIf { it.isNotBlank() }?.let { chunk ->
                            inputTranscriptBuffer.append(chunk)
                            lastTranscriptTime = System.currentTimeMillis()
                            if (_engineState.value != VoiceEngineState.SPEAKING) {
                                _engineState.value = VoiceEngineState.LISTENING
                            }
                        }

                        message.outputTranscription?.text?.takeIf { it.isNotBlank() }?.let { chunk ->
                            if (inputTranscriptBuffer.isNotBlank()) {
                                val userSay = inputTranscriptBuffer.toString().trim()
                                inputTranscriptBuffer.clear()
                                onTranscriptUpdate("USER", userSay)
                            }
                            outputTranscriptBuffer.append(chunk)
                            lastTranscriptTime = System.currentTimeMillis()
                            _engineState.value = VoiceEngineState.SPEAKING
                        }

                        val parts = message.content?.parts.orEmpty()
                        for (part in parts) {
                            if (part is InlineDataPart && part.inlineData.isNotEmpty()) {
                                val baseRate = parseLiveSampleRate(part.mimeType)
                                val currentGen = generation.get()
                                audioQueue.send(LiveAudioChunk(currentGen, part.inlineData, baseRate))
                                lastTranscriptTime = System.currentTimeMillis()
                                _engineState.value = VoiceEngineState.SPEAKING
                            }
                        }

                        if (message.turnComplete || message.generationComplete) {
                            if (inputTranscriptBuffer.isNotBlank()) {
                                val userSay = inputTranscriptBuffer.toString().trim()
                                inputTranscriptBuffer.clear()
                                onTranscriptUpdate("USER", userSay)
                            }
                            if (outputTranscriptBuffer.isNotBlank()) {
                                val arcSay = outputTranscriptBuffer.toString().trim()
                                outputTranscriptBuffer.clear()
                                onTranscriptUpdate("ARC", arcSay)
                            }
                        }
                    }

                    is LiveServerToolCall -> {
                        val calls = message.functionCalls
                        if (calls.isNotEmpty()) {
                            _engineState.value = VoiceEngineState.PROCESSING
                            // Execute tools off the receive collector so incoming audio & barge-in never stall
                            launch(Dispatchers.IO) {
                                try {
                                    val responses = calls.map { call: FunctionCallPart ->
                                        val raw = toolRegistry.executeTool(call.name, call.args)
                                        FunctionResponsePart(raw.name, raw.response, call.id)
                                    }
                                    toolResponseMutex.withLock {
                                        if (liveSession === session) {
                                            session.sendFunctionResponse(responses)
                                        }
                                    }
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (e: Exception) {
                                    Log.w(TAG, "Async tool call failed: ${e.message}")
                                } finally {
                                    if (_engineState.value == VoiceEngineState.PROCESSING) {
                                        _engineState.value = VoiceEngineState.LISTENING
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        try {
            receiveJob.join()
        } finally {
            audioQueue.close()
            micJob.cancel()
            playerJob.cancel()
            receiveJob.cancel()
        }
    }

    private fun parseLiveSampleRate(mimeType: String?): Int {
        if (mimeType.isNullOrBlank()) return 24000
        val match = Regex("""rate=(\d+)""").find(mimeType) ?: return 24000
        return match.groupValues.getOrNull(1)?.toIntOrNull()?.takeIf { it in 8000..48000 } ?: 24000
    }

    suspend fun stopLiveSession() {
        desiredLiveActive.set(false)
        waveformJob?.cancel()
        waveformJob = null
        liveOutputEnergy = 0f
        runCatching { visualizer?.release() }
        visualizer = null
        val oldSession = liveSession
        liveSession = null
        runCatching { oldSession?.stopReceiving() }
        runCatching { oldSession?.close() }
        audioRouting.exitLiveVoiceMode()
        fallbackTts.stop()
        _waveformBars.value = List(32) { 0.12f }
        _speechEnergy.value = 0f
        _engineState.value = VoiceEngineState.IDLE
        _voicePathStatus.value = VoicePathStatus.IDLE
        _statusMessage.value = "Session ended"
    }

    /**
     * Handles typed chat messages and text+TTS turns.
     * Always generates a visible text reply first (via onReplyReady) and then speaks it aloud
     * when speakResponse is true, rather than dropping typed prompts into a live audio socket.
     */
    suspend fun sendTextTurn(
        rawMessage: String,
        userName: String,
        maleVoicePreset: MaleVoicePreset = MaleVoicePreset.BRITISH_JARVIS,
        deepBassEnabled: Boolean = false,
        speakResponse: Boolean,
        scope: CoroutineScope,
        onReplyReady: (suspend (String) -> Unit)? = null
    ): Result<String> {
        val trimmed = rawMessage.trim()
        if (trimmed.isBlank()) return Result.failure(IllegalArgumentException("Empty message"))

        _engineState.value = VoiceEngineState.PROCESSING
        val memories = repository.getAllMemories().map { it.factText }
        val contextType = ContextDetector.detectContext(trimmed)
        val wrappedPrompt = ContextDetector.wrapTurnWithDeliveryCue(
            userMessage = trimmed,
            context = contextType,
            userName = userName,
            memorySummary = memories.take(8).joinToString("; ")
        )
        val systemPrompt = ContextDetector.buildSystemPrompt(userName, memories)

        return runTextPlusFallbackTts(
            wrappedPrompt = wrappedPrompt,
            systemPrompt = systemPrompt,
            rawUserMessage = trimmed,
            maleVoicePreset = maleVoicePreset,
            deepBassEnabled = deepBassEnabled,
            speakResponse = speakResponse,
            scope = scope,
            onReplyReady = onReplyReady
        )
    }

    private suspend fun runTextPlusFallbackTts(
        wrappedPrompt: String,
        systemPrompt: String,
        rawUserMessage: String,
        maleVoicePreset: MaleVoicePreset,
        deepBassEnabled: Boolean,
        speakResponse: Boolean,
        scope: CoroutineScope,
        onReplyReady: (suspend (String) -> Unit)? = null
    ): Result<String> {
        return try {
            val systemContent = content { text(systemPrompt) }
            val tools = toolRegistry.buildTools()
            val primaryChatModel = FirebaseAiFailover.createModel(
                modelName = FirebaseAiFailover.PRIMARY_MODEL,
                thinkingLevel = com.google.firebase.ai.type.ThinkingLevel.LOW,
                systemInstruction = systemContent,
                tools = tools
            )
            val fallbackChatModel = FirebaseAiFailover.createModel(
                modelName = FirebaseAiFailover.FALLBACK_MODEL,
                thinkingLevel = com.google.firebase.ai.type.ThinkingLevel.MINIMAL,
                systemInstruction = systemContent,
                tools = tools
            )

            val primaryResult = runCatching {
                withContext(Dispatchers.IO) {
                    FirebaseAiFailover.runWithFallback(primaryChatModel, fallbackChatModel) { model ->
                        val chat = model.startChat()
                        var reply = chat.sendMessage(wrappedPrompt)
                        var hops = 0
                        while (reply.functionCalls.isNotEmpty() && hops < 4) {
                            val toolResponses = reply.functionCalls.map { call ->
                                toolRegistry.handleFunctionCall(call)
                            }
                            reply = chat.sendMessage(
                                content("function") {
                                    toolResponses.forEach { part: FunctionResponsePart -> part(part) }
                                }
                            )
                            hops++
                        }
                        reply.text?.trim().orEmpty()
                    }
                }
            }

            primaryResult.exceptionOrNull()?.let { err ->
                if (err is CancellationException) throw err
                Log.w(TAG, "Gemini chat turn failed (${err.message}); checking secondary reasoning.")
            }

            val primaryText = primaryResult.getOrNull().orEmpty()
            val finalReply = if (primaryText.isNotBlank()) {
                primaryText
            } else {
                val primaryErr = primaryResult.exceptionOrNull()
                if (primaryErr != null && !FirebaseAiFailover.isTransientAiFailure(primaryErr) &&
                    com.example.BuildConfig.ANTHROPIC_API_KEY.let { it.isBlank() || it.startsWith("MY_") }
                ) {
                    _engineState.value = if (liveSession != null) VoiceEngineState.LISTENING else VoiceEngineState.ERROR
                    return Result.failure(IllegalStateException(FirebaseAiFailover.formatFriendlyError(primaryErr), primaryErr))
                }
                val fallbackRes = claudeClient.reason(rawUserMessage, systemPrompt)
                fallbackRes.exceptionOrNull()?.let { err ->
                    if (err is CancellationException) throw err
                }
                fallbackRes.getOrNull()?.first?.takeIf { it.isNotBlank() }
                    ?: return run {
                        val cause = primaryErr ?: fallbackRes.exceptionOrNull()
                            ?: IllegalStateException("Unable to reach AI right now. Please check your connection.")
                        _engineState.value = if (liveSession != null) VoiceEngineState.LISTENING else VoiceEngineState.ERROR
                        Result.failure(IllegalStateException(FirebaseAiFailover.formatFriendlyError(cause), cause))
                    }
            }

            // Deliver reply to chat UI immediately before TTS audio playback starts
            onReplyReady?.invoke(finalReply)

            if (speakResponse) {
                speakViaFallbackTtsWithGate(finalReply, maleVoicePreset, deepBassEnabled, scope)
            } else {
                _engineState.value = if (liveSession != null) VoiceEngineState.LISTENING else VoiceEngineState.IDLE
            }
            Result.success(finalReply)
        } catch (e: CancellationException) {
            _engineState.value = if (liveSession != null) VoiceEngineState.LISTENING else VoiceEngineState.IDLE
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Text/Fallback turn failed", e)
            _engineState.value = if (liveSession != null) VoiceEngineState.LISTENING else VoiceEngineState.ERROR
            Result.failure(e)
        }
    }

    /**
     * Speaks a response through FallbackTtsManager while gating live mic frames and restoring
     * wideband live audio routing afterward if a Live session is running.
     */
    suspend fun speakViaFallbackTtsWithGate(
        text: String,
        maleVoicePreset: MaleVoicePreset,
        deepBassEnabled: Boolean,
        scope: CoroutineScope
    ) {
        val hadLive = liveSession != null
        ttsGated.set(true)
        if (hadLive) {
            audioRouting.exitLiveVoiceMode()
        }
        _engineState.value = VoiceEngineState.SPEAKING
        if (waveformJob == null || waveformJob?.isActive != true) {
            startWaveformVisualizer(scope)
        }
        try {
            fallbackTts.speak(text, maleVoicePreset, deepBassEnabled, scope)
            _voicePathStatus.value = fallbackTts.voicePathStatus.value
        } finally {
            ttsGated.set(false)
            if (liveSession != null && desiredLiveActive.get()) {
                audioRouting.enterLiveVoiceMode()
                _engineState.value = VoiceEngineState.LISTENING
            } else if (desiredLiveActive.get()) {
                _engineState.value = VoiceEngineState.FALLBACK_LIMITED
            } else {
                _engineState.value = VoiceEngineState.IDLE
            }
        }
    }

    /**
     * Multimodal camera / photo vision analysis using Gemini 3.8 Flash.
     */
    suspend fun analyzeVisualFrame(
        bitmap: Bitmap,
        question: String,
        userName: String,
        maleVoicePreset: MaleVoicePreset = MaleVoicePreset.BRITISH_JARVIS,
        deepBassEnabled: Boolean = false,
        speakResult: Boolean,
        scope: CoroutineScope
    ): Result<String> {
        return try {
            _engineState.value = VoiceEngineState.PROCESSING
            val promptContent = content {
                image(bitmap)
                text(
                    "You are ARC (pronounced as the Hindi word 'आर्क' / 'aark' — never spell out A-R-C letter-by-letter, " +
                        "and in English speak it smoothly as 'aark'/'Arc' without spelling letters) assisting $userName. " +
                        "Analyze this visual input in relaxed, natural spoken English or Hinglish (no bullet lists or markdown) and respond to: $question"
                )
            }
            val response = withContext(Dispatchers.IO) {
                FirebaseAiFailover.runWithFallback(primaryVisionModel, fallbackVisionModel) { model ->
                    model.generateContent(promptContent)
                }
            }
            val text = response.text?.trim().orEmpty()
            if (text.isBlank()) {
                _engineState.value = if (liveSession != null) VoiceEngineState.LISTENING else VoiceEngineState.IDLE
                return Result.failure(IllegalStateException("Vision model returned empty output."))
            }
            if (speakResult) {
                speakViaFallbackTtsWithGate(text, maleVoicePreset, deepBassEnabled, scope)
            } else {
                _engineState.value = if (liveSession != null) VoiceEngineState.LISTENING else VoiceEngineState.IDLE
            }
            Result.success(text)
        } catch (e: CancellationException) {
            _engineState.value = if (liveSession != null) VoiceEngineState.LISTENING else VoiceEngineState.IDLE
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Visual analysis failed", e)
            _engineState.value = if (liveSession != null) VoiceEngineState.LISTENING else VoiceEngineState.ERROR
            Result.failure(IllegalStateException(FirebaseAiFailover.formatFriendlyError(e), e))
        }
    }

    /**
     * Drives smooth 32-bar waveform & real-time speechEnergy [0..1] for the CORE sphere's
     * in-out radial breathing and outer-particle flare during Live & TTS speech.
     */
    private fun startWaveformVisualizer(scope: CoroutineScope) {
        waveformJob?.cancel()
        runCatching { visualizer?.release() }
        visualizer = runCatching {
            Visualizer(0).apply {
                captureSize = Visualizer.getCaptureSizeRange()[0]
                enabled = true
            }
        }.getOrNull()

        val fftBuf = ByteArray(visualizer?.captureSize ?: 128)
        waveformJob = scope.launch(Dispatchers.Default) {
            var phase = 0f
            var speechPhase = 0f
            while (_engineState.value != VoiceEngineState.IDLE && _engineState.value != VoiceEngineState.ERROR) {
                val now = System.currentTimeMillis()
                val visLv = visualizer?.let { vis ->
                    runCatching {
                        if (vis.getWaveForm(fftBuf) == Visualizer.SUCCESS) {
                            var sum = 0f
                            for (b in fftBuf) sum += abs((b.toInt() and 0xFF) - 128)
                            (sum / (fftBuf.size * 38f)).coerceIn(0f, 1f)
                        } else 0f
                    }.getOrDefault(0f)
                } ?: 0f

                if (visLv > 0.05f) {
                    lastTranscriptTime = now
                }

                // Auto-return from SPEAKING -> LISTENING once Live speech audio & transcripts settle
                if (_engineState.value == VoiceEngineState.SPEAKING &&
                    liveSession != null &&
                    !fallbackTts.isSpeaking.value &&
                    now - lastTranscriptTime > 2400L
                ) {
                    _engineState.value = VoiceEngineState.LISTENING
                }

                val activeLevel = when (_engineState.value) {
                    VoiceEngineState.SPEAKING -> {
                        val ttsLv = fallbackTts.waveformLevel.value
                        val liveLv = liveOutputEnergy
                        // Organic syllable cadence fallback when OS Visualizer is silent on MODE_IN_COMMUNICATION
                        val cadence = (0.20f +
                            0.46f * (0.5f + 0.5f * sin(speechPhase * 1.9f)) * (0.5f + 0.5f * sin(speechPhase * 0.65f + 0.8f)) +
                            0.24f * abs(sin(speechPhase * 3.1f)))
                            .coerceIn(0.16f, 0.92f)
                        when {
                            fallbackTts.isSpeaking.value -> maxOf(ttsLv, visLv)
                            liveLv > 0.08f -> maxOf(liveLv, visLv)
                            visLv > 0.08f -> visLv
                            else -> cadence
                        }
                    }
                    VoiceEngineState.LISTENING -> maxOf(liveOutputEnergy, visLv * 0.5f, 0.16f)
                    VoiceEngineState.PROCESSING -> 0.14f
                    else -> 0.05f
                }

                _speechEnergy.value = activeLevel

                val recentSpeechBoost = if (now - lastTranscriptTime < 900L) 0.12f else 0f
                val bars = List(32) { idx ->
                    val centerWeight = 1f - abs(idx - 15.5f) / 16.5f
                    val wave = 0.5f + 0.5f * sin(phase + idx * 0.42f)
                    (0.12f + (activeLevel + recentSpeechBoost) * centerWeight * (0.45f + 0.55f * wave))
                        .coerceIn(0.12f, 1.0f)
                }
                _waveformBars.value = bars
                phase += 0.34f
                speechPhase += 0.17f
                delay(38L)
            }
            _speechEnergy.value = 0f
            _waveformBars.value = List(32) { 0.12f }
        }
    }
}

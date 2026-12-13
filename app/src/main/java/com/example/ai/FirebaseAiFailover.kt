package com.example.ai

import android.util.Log
import com.google.firebase.Firebase
import com.google.firebase.ai.GenerativeModel
import com.google.firebase.ai.ai
import com.google.firebase.ai.type.Content
import com.google.firebase.ai.type.GenerativeBackend
import com.google.firebase.ai.type.QuotaExceededException
import com.google.firebase.ai.type.RequestTimeoutException
import com.google.firebase.ai.type.ServerException
import com.google.firebase.ai.type.ThinkingLevel
import com.google.firebase.ai.type.Tool
import com.google.firebase.ai.type.generationConfig
import com.google.firebase.ai.type.thinkingConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeout

private const val TAG = "FirebaseAiFailover"

/**
 * Shared Firebase AI Logic model configuration & split-timeout failover helper:
 * - Primary: gemini-4-hydrogen with ThinkingLevel.LOW (25s budget)
 * - Fallback: gemini-3.5-flash-lite with ThinkingLevel.MINIMAL (35s budget)
 * - Failover triggers ONLY on transient availability errors (timeouts, 429, 503, 504),
 *   never masking HTTP 400, HTTP 403 App Check rejections, or coroutine cancellations.
 */
object FirebaseAiFailover {

    const val PRIMARY_MODEL = "gemini-4-hydrogen"
    const val FALLBACK_MODEL = "gemini-3.5-flash-lite"
    const val PRIMARY_TIMEOUT_MS = 25_000L
    const val FALLBACK_TIMEOUT_MS = 35_000L

    private val TRANSIENT_HTTP_STATUS_REGEX = Regex("\\b(?:429|503|504)\\b")
    private val NON_TRANSIENT_HTTP_STATUS_REGEX = Regex("\\b(?:400|401|403)\\b")
    private val TRANSIENT_PHRASES = listOf(
        "unavailable",
        "overloaded",
        "high demand",
        "resource exhausted",
        "resource_exhausted",
        "quota",
        "rate limit",
        "too many requests",
        "deadline exceeded"
    )

    fun createModel(
        modelName: String,
        thinkingLevel: ThinkingLevel,
        systemInstruction: Content? = null,
        tools: List<Tool>? = null
    ): GenerativeModel {
        return Firebase.ai(backend = GenerativeBackend.googleAI()).generativeModel(
            modelName = modelName,
            generationConfig = generationConfig {
                thinkingConfig = thinkingConfig {
                    this.thinkingLevel = thinkingLevel
                }
            },
            systemInstruction = systemInstruction,
            tools = tools
        )
    }

    fun isTransientAiFailure(e: Throwable): Boolean {
        if (e is RequestTimeoutException || e is QuotaExceededException) {
            return true
        }
        if (e is ServerException) {
            return isTransientServerMessage(e.message)
        }
        return false
    }

    internal fun isTransientServerMessage(message: String?): Boolean {
        val msg = message.orEmpty().lowercase()
        if ("app check" in msg || NON_TRANSIENT_HTTP_STATUS_REGEX.containsMatchIn(msg)) {
            return false
        }
        return TRANSIENT_HTTP_STATUS_REGEX.containsMatchIn(msg) ||
            TRANSIENT_PHRASES.any { it in msg }
    }

    suspend fun <T> runWithFallback(
        primary: GenerativeModel,
        fallback: GenerativeModel,
        block: suspend (GenerativeModel) -> T
    ): T {
        try {
            return withTimeout(PRIMARY_TIMEOUT_MS) { block(primary) }
        } catch (e: TimeoutCancellationException) {
            currentCoroutineContext().ensureActive()
            Log.w(TAG, "Primary $PRIMARY_MODEL timed out after ${PRIMARY_TIMEOUT_MS}ms; failing over to $FALLBACK_MODEL")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (!isTransientAiFailure(e)) {
                throw e
            }
            Log.w(TAG, "Primary $PRIMARY_MODEL hit transient failure (${e.message}); failing over to $FALLBACK_MODEL")
        }
        return withTimeout(FALLBACK_TIMEOUT_MS) { block(fallback) }
    }

    fun formatFriendlyError(e: Throwable): String {
        val raw = e.localizedMessage?.takeIf { it.isNotBlank() } ?: e.message.orEmpty()
        val lower = raw.lowercase()
        return when {
            "app check" in lower || "403" in lower || "permission_denied" in lower ->
                "Firebase App Check rejected this request on device. Check Settings -> Firebase Diagnostics ($raw)."
            "firebaseapp" in lower || "not initialized" in lower ->
                "Firebase is not initialized in this build ($raw)."
            e is TimeoutCancellationException ->
                "AI request timed out. Please check internet speed and try again."
            raw.isNotBlank() -> raw
            else -> "Unable to connect to Firebase AI right now."
        }
    }
}

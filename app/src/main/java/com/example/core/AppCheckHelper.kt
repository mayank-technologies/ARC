package com.example.core

import android.content.Context
import android.content.Intent
import android.util.Log
import com.example.BuildConfig
import com.google.firebase.FirebaseApp
import com.google.firebase.appcheck.FirebaseAppCheck
import com.google.firebase.appcheck.debug.DebugAppCheckProviderFactory
import com.google.firebase.appcheck.recaptcha.RecaptchaAppCheckProviderFactory

private const val TAG = "AppCheckInit"
private const val DEBUG_TOKEN_EXTRA = "FIREBASE_APPCHECK_DEBUG_TOKEN"
private const val DEBUG_STORE_PREFIX = "com.google.firebase.appcheck.debug.store."
private const val DEBUG_SECRET_KEY = "com.google.firebase.appcheck.debug.DEBUG_SECRET"
private const val RECAPTCHA_SITE_KEY_RES = "recaptcha_site_key"

data class FirebaseDiagnosticsSnapshot(
    val firebaseInitialized: Boolean,
    val projectId: String,
    val packageName: String,
    val isDebugBuild: Boolean,
    val hasRecaptchaKey: Boolean,
    val appCheckProviderLabel: String,
    val localDebugSecret: String?
)

/**
 * Configures Firebase App Check before any UI or Firebase AI Logic call.
 * Debug builds persist the launch-intent debug token synchronously with commit()
 * so DebugAppCheckProviderFactory reads it immediately without race conditions.
 */
fun configureAppCheck(context: Context, intent: Intent?) {
    try {
        if (FirebaseApp.getApps(context).isEmpty()) {
            FirebaseApp.initializeApp(context)
        }

        if (BuildConfig.DEBUG) {
            val debugToken = intent?.getStringExtra(DEBUG_TOKEN_EXTRA)
            if (!debugToken.isNullOrEmpty()) {
                val persistenceKey = FirebaseApp.getInstance().persistenceKey
                val prefs = context.getSharedPreferences(
                    "$DEBUG_STORE_PREFIX$persistenceKey",
                    Context.MODE_PRIVATE
                )
                // Synchronous commit() is required before installing DebugAppCheckProviderFactory
                prefs.edit()
                    .putString(DEBUG_SECRET_KEY, debugToken)
                    .commit()
                Log.d(TAG, "App Check debug secret configured successfully.")
            } else {
                Log.w(TAG, "No debug token found in Intent extra.")
            }

            FirebaseAppCheck.getInstance().installAppCheckProviderFactory(
                DebugAppCheckProviderFactory.getInstance()
            )
            Log.d(TAG, "DebugAppCheckProviderFactory installed.")
        } else {
            val resId = context.resources.getIdentifier(
                RECAPTCHA_SITE_KEY_RES,
                "string",
                context.packageName
            )
            if (resId != 0) {
                val siteKey = context.getString(resId)
                if (siteKey.isNotBlank()) {
                    FirebaseAppCheck.getInstance().installAppCheckProviderFactory(
                        RecaptchaAppCheckProviderFactory.getInstance(siteKey)
                    )
                    Log.d(TAG, "RecaptchaAppCheckProviderFactory installed.")
                } else {
                    Log.e(TAG, "recaptcha_site_key resource string is blank.")
                }
            } else {
                Log.e(TAG, "recaptcha_site_key string resource not found in package.")
            }
        }
    } catch (e: Exception) {
        Log.e(TAG, "Failed to initialize Firebase App Check", e)
    }
}

/**
 * Inspects live Firebase AI Logic & App Check health on device (for Settings diagnostics).
 */
fun inspectFirebaseDiagnostics(context: Context): FirebaseDiagnosticsSnapshot {
    val apps = runCatching { FirebaseApp.getApps(context) }.getOrDefault(emptyList())
    val app = apps.firstOrNull()
    val projectId = app?.options?.projectId.orEmpty().ifBlank { "Not configured" }
    val recaptchaId = context.resources.getIdentifier(RECAPTCHA_SITE_KEY_RES, "string", context.packageName)
    val hasRecaptcha = recaptchaId != 0 && runCatching { context.getString(recaptchaId).isNotBlank() }.getOrDefault(false)

    val localSecret = if (BuildConfig.DEBUG && app != null) {
        runCatching {
            val prefs = context.getSharedPreferences(
                "$DEBUG_STORE_PREFIX${app.persistenceKey}",
                Context.MODE_PRIVATE
            )
            prefs.getString(DEBUG_SECRET_KEY, null)?.takeIf { it.isNotBlank() }
        }.getOrNull()
    } else {
        null
    }

    val providerLabel = when {
        app == null -> "Firebase Not Initialized"
        BuildConfig.DEBUG -> if (localSecret != null) "Debug App Check (Token Stored)" else "Debug App Check (Pending Token)"
        hasRecaptcha -> "reCAPTCHA Enterprise (Release)"
        else -> "Release App Check Missing Site Key"
    }

    return FirebaseDiagnosticsSnapshot(
        firebaseInitialized = app != null,
        projectId = projectId,
        packageName = context.packageName,
        isDebugBuild = BuildConfig.DEBUG,
        hasRecaptchaKey = hasRecaptcha,
        appCheckProviderLabel = providerLabel,
        localDebugSecret = localSecret
    )
}

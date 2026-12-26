package com.mediadownloader

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.TimeUnit

internal object TelemetryPolicy {
    const val MIN_INTERVAL_MS = 24L * 60L * 60L * 1000L

    fun isDue(nowMs: Long, lastPingMs: Long): Boolean {
        if (lastPingMs <= 0L) return true
        if (nowMs < lastPingMs) return false
        return nowMs - lastPingMs >= MIN_INTERVAL_MS
    }
}

internal data class TelemetryPayload(
    val pkg: String,
    val versionCode: Int,
    val plan: String,
    val deviceHashPrefix: String,
    val licenseExp: Long,
    val installId: String
) {
    fun toJson(): JSONObject {
        return JSONObject()
            .put("pkg", pkg)
            .put("versionCode", versionCode)
            .put("plan", plan)
            .put("deviceHashPrefix", deviceHashPrefix)
            .put("licenseExp", licenseExp)
            .put("installId", installId)
    }
}

object TelemetryClient {
    private const val PREFS = "telemetry_manager"
    private const val KEY_LAST_PING_MS = "last_ping_ms"
    private const val KEY_INSTALL_ID = "install_id"
    private const val TIMEOUT_SECONDS = 3L
    private const val CALL_TIMEOUT_SECONDS = 5L

    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()
    private val client = OkHttpClient.Builder()
        .connectTimeout(TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .readTimeout(TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .writeTimeout(TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .callTimeout(CALL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .retryOnConnectionFailure(false)
        .build()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Any()

    fun pingIfDue(context: Context, state: LicenseState = LicenseManager.state.value) {
        val endpoint = BuildConfig.TELEMETRY_ENDPOINT.trim()
        if (endpoint.isEmpty()) return
        val appContext = context.applicationContext
        val prefs = appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        val installId = synchronized(lock) {
            if (!TelemetryPolicy.isDue(now, prefs.getLong(KEY_LAST_PING_MS, 0L))) return
            prefs.edit().putLong(KEY_LAST_PING_MS, now).apply()
            installId(prefs)
        }
        scope.launch {
            try {
                val payload = TelemetryPayload(
                    pkg = BuildConfig.APPLICATION_ID,
                    versionCode = BuildConfig.VERSION_CODE,
                    plan = state.plan,
                    deviceHashPrefix = LicenseManager.deviceHashPrefix(appContext),
                    licenseExp = state.expiresAt,
                    installId = installId
                )
                val request = Request.Builder()
                    .url(endpoint)
                    .post(payload.toJson().toString().toRequestBody(jsonMediaType))
                    .build()
                client.newCall(request).execute().use { }
            } catch (_: Exception) {
            }
        }
    }

    private fun installId(prefs: SharedPreferences): String {
        prefs.getString(KEY_INSTALL_ID, null)?.takeIf { it.isNotBlank() }?.let { return it }
        val generated = UUID.randomUUID().toString()
        prefs.edit().putString(KEY_INSTALL_ID, generated).apply()
        return generated
    }
}

package com.mediadownloader

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.provider.Settings
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class LicenseState(
    val isPro: Boolean = false,
    val hasStoredKey: Boolean = false,
    val plan: String = "free",
    val expiresAt: Long = 0L,
    val lifetime: Boolean = false,
    val deviceBound: Boolean = false,
    val message: String = "No license key activated"
)

data class LicenseActivationResult(
    val success: Boolean,
    val message: String
)

object LicenseManager {
    private const val PREFS = "license_manager"
    private const val KEY_LICENSE = "license_key"

    private var prefs: SharedPreferences? = null
    private var cachedRawKey: String? = null
    private var cachedDeviceHash: String? = null
    private var cachedState: LicenseState? = null

    private val _state = MutableStateFlow(LicenseState())
    val state: StateFlow<LicenseState> = _state.asStateFlow()

    @Synchronized
    fun initialize(context: Context): LicenseState {
        val store = preferences(context)
        val rawKey = store.getString(KEY_LICENSE, "").orEmpty()
        val device = deviceHash(context)
        val now = System.currentTimeMillis() / 1000L
        val cached = cachedState
        if (cached != null && rawKey == cachedRawKey && device == cachedDeviceHash) {
            val cacheStillValid = !cached.isPro || cached.lifetime || cached.expiresAt > now
            if (cacheStillValid) {
                val current = cached.copy(hasStoredKey = rawKey.isNotBlank())
                _state.value = current
                return current
            }
        }
        return publishEvaluation(rawKey, device, now)
    }

    @Synchronized
    fun refresh(context: Context): LicenseState = initialize(context)

    @Synchronized
    fun activate(context: Context, rawKey: String): LicenseActivationResult {
        val normalized = LicenseKeyAlgorithm.normalizeKey(rawKey)
        if (normalized.isEmpty()) {
            return LicenseActivationResult(false, "Paste a license key first")
        }
        val device = deviceHash(context)
        val now = System.currentTimeMillis() / 1000L
        val evaluated = evaluate(
            rawKey = normalized,
            device = device,
            hasStoredKey = true,
            now = now
        )
        if (!evaluated.isPro) {
            return LicenseActivationResult(false, evaluated.message)
        }
        preferences(context).edit().putString(KEY_LICENSE, normalized).apply()
        cache(normalized, device, evaluated)
        _state.value = evaluated
        return LicenseActivationResult(true, evaluated.message)
    }

    @Synchronized
    fun clear(context: Context): LicenseState {
        preferences(context).edit().remove(KEY_LICENSE).apply()
        cachedRawKey = null
        cachedDeviceHash = null
        cachedState = null
        val cleared = LicenseState(
            isPro = false,
            hasStoredKey = false,
            message = "License cleared. Free plan is active."
        )
        _state.value = cleared
        return cleared
    }

    fun expiryLabel(expiresAt: Long): String {
        if (expiresAt == 0L) return "Lifetime"
        return try {
            SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date(expiresAt * 1000L))
        } catch (_: Exception) {
            "Unknown date"
        }
    }

    fun deviceHash(context: Context): String {
        val androidId = try {
            Settings.Secure.getString(
                context.applicationContext.contentResolver,
                Settings.Secure.ANDROID_ID
            ).orEmpty()
        } catch (_: Exception) {
            ""
        }
        val seed = if (androidId.isNotBlank()) {
            "$androidId:${BuildConfig.APPLICATION_ID}"
        } else {
            "${Build.MANUFACTURER}:${Build.MODEL}:${Build.ID}:${BuildConfig.APPLICATION_ID}"
        }
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(seed.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { byte ->
            (byte.toInt() and 0xFF).toString(16).padStart(2, '0')
        }
    }

    fun deviceHashPrefix(context: Context, length: Int = 16): String {
        return deviceHash(context).take(length.coerceIn(1, 64))
    }

    private fun publishEvaluation(
        rawKey: String,
        device: String,
        now: Long
    ): LicenseState {
        val evaluated = evaluate(
            rawKey = rawKey,
            device = device,
            hasStoredKey = rawKey.isNotBlank(),
            now = now
        )
        cache(rawKey, device, evaluated)
        _state.value = evaluated
        return evaluated
    }

    private fun cache(rawKey: String, device: String, evaluated: LicenseState) {
        cachedRawKey = rawKey
        cachedDeviceHash = device
        cachedState = evaluated
    }

    private fun evaluate(
        rawKey: String,
        device: String,
        hasStoredKey: Boolean,
        now: Long
    ): LicenseState {
        if (rawKey.isBlank()) {
            return LicenseState(
                isPro = false,
                hasStoredKey = false,
                message = "No license key activated"
            )
        }
        val verification = LicenseKeyAlgorithm.verify(
            rawKey = rawKey,
            expectedPackage = BuildConfig.APPLICATION_ID,
            deviceHash = device,
            nowSeconds = now
        )
        return when (verification) {
            is LicenseVerification.Valid -> {
                val payload = verification.payload
                val expiryText = if (payload.isLifetime) {
                    "lifetime"
                } else {
                    "until ${expiryLabel(payload.exp)}"
                }
                val deviceText = if (payload.isDeviceBound) " · device-bound" else ""
                LicenseState(
                    isPro = true,
                    hasStoredKey = hasStoredKey,
                    plan = payload.plan,
                    expiresAt = payload.exp,
                    lifetime = payload.isLifetime,
                    deviceBound = payload.isDeviceBound,
                    message = "Pro license active $expiryText$deviceText"
                )
            }
            is LicenseVerification.Invalid -> {
                val payload = verification.payload
                val expiryText = payload?.takeIf { !it.isLifetime && it.exp > 0L }
                    ?.let { " on ${expiryLabel(it.exp)}" }
                    .orEmpty()
                LicenseState(
                    isPro = false,
                    hasStoredKey = hasStoredKey,
                    plan = payload?.plan ?: "free",
                    expiresAt = payload?.exp ?: 0L,
                    lifetime = payload?.isLifetime ?: false,
                    deviceBound = payload?.isDeviceBound ?: false,
                    message = if (payload != null && verification.reason == "License has expired") {
                        "License expired$expiryText"
                    } else {
                        verification.reason
                    }
                )
            }
        }
    }

    private fun preferences(context: Context): SharedPreferences {
        prefs?.let { return it }
        val store = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        prefs = store
        return store
    }
}

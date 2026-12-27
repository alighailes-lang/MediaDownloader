package com.mediadownloader

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.provider.Settings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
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
    val activatedAt: Long = 0L,
    val lastError: String = "",
    val message: String = "No license key activated"
)

data class LicenseActivationResult(
    val success: Boolean,
    val message: String
)

object LicenseManager {
    private const val PREFS = "license_manager"
    private const val KEY_LICENSE = "license_key"
    private const val KEY_ACTIVATED_AT = "activated_at"
    private const val KEY_ACTIVATED_HASH = "activated_key_hash"
    private const val KEY_LAST_ERROR = "last_error"
    private const val MAX_ERROR_LENGTH = 240
    private const val REVOCATION_CHECK_INTERVAL_MS = 24L * 60L * 60L * 1000L

    private var prefs: SharedPreferences? = null
    private var cachedRawKey: String? = null
    private var cachedDeviceHash: String? = null
    private var cachedState: LicenseState? = null
    private val revocationScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val revocationInFlight = mutableSetOf<String>()
    private var lastRevocationHash: String = ""
    private var lastRevocationAtMs: Long = 0L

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
                if (current.isPro) scheduleRevocationCheck(context, rawKey, device)
                return current
            }
        }
        return publishEvaluation(context, rawKey, device, now)
    }

    @Synchronized
    fun refresh(context: Context): LicenseState = initialize(context)

    @Synchronized
    fun activate(context: Context, rawKey: String): LicenseActivationResult {
        val normalized = LicenseKeyAlgorithm.normalizeKey(rawKey)
        if (normalized.isEmpty()) {
            val message = "Paste a license key first"
            recordLastError(context, message)
            return LicenseActivationResult(false, message)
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
            val sanitized = recordLastError(context, evaluated.message)
            return LicenseActivationResult(false, sanitized)
        }
        val store = preferences(context)
        val keyHash = LicenseKeyAlgorithm.fingerprint(normalized)
        val existingActivatedAt = if (store.getString(KEY_ACTIVATED_HASH, "") == keyHash) {
            store.getLong(KEY_ACTIVATED_AT, 0L)
        } else {
            0L
        }
        val activatedAt = if (existingActivatedAt > 0L) existingActivatedAt else now
        val activated = evaluated.copy(
            hasStoredKey = true,
            activatedAt = activatedAt,
            lastError = ""
        )
        store.edit()
            .putString(KEY_LICENSE, normalized)
            .putString(KEY_ACTIVATED_HASH, keyHash)
            .putLong(KEY_ACTIVATED_AT, activatedAt)
            .remove(KEY_LAST_ERROR)
            .apply()
        cache(normalized, device, activated)
        _state.value = activated
        scheduleRevocationCheck(context, normalized, device)
        return LicenseActivationResult(true, activated.message)
    }

    @Synchronized
    fun clear(context: Context): LicenseState {
        preferences(context).edit()
            .remove(KEY_LICENSE)
            .remove(KEY_ACTIVATED_AT)
            .remove(KEY_ACTIVATED_HASH)
            .remove(KEY_LAST_ERROR)
            .apply()
        cachedRawKey = null
        cachedDeviceHash = null
        cachedState = null
        lastRevocationHash = ""
        lastRevocationAtMs = 0L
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

    @Synchronized
    private fun publishEvaluation(
        context: Context,
        rawKey: String,
        device: String,
        now: Long
    ): LicenseState {
        val store = preferences(context)
        val activatedAt = if (rawKey.isBlank()) {
            0L
        } else {
            val storedHash = store.getString(KEY_ACTIVATED_HASH, "").orEmpty()
            if (storedHash == LicenseKeyAlgorithm.fingerprint(rawKey)) {
                store.getLong(KEY_ACTIVATED_AT, 0L)
            } else {
                0L
            }
        }
        val storedError = store.getString(KEY_LAST_ERROR, "").orEmpty()
        var evaluated = evaluate(
            rawKey = rawKey,
            device = device,
            hasStoredKey = rawKey.isNotBlank(),
            now = now,
            activatedAt = activatedAt,
            lastError = storedError
        )
        if (rawKey.isNotBlank() && !evaluated.isPro) {
            val sanitized = sanitizeError(evaluated.message)
            if (sanitized != storedError) {
                store.edit().putString(KEY_LAST_ERROR, sanitized).apply()
            }
            evaluated = evaluated.copy(lastError = sanitized)
        }
        cache(rawKey, device, evaluated)
        _state.value = evaluated
        if (evaluated.isPro) scheduleRevocationCheck(context, rawKey, device)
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
        now: Long,
        activatedAt: Long = 0L,
        lastError: String = ""
    ): LicenseState {
        if (rawKey.isBlank()) {
            return LicenseState(
                isPro = false,
                hasStoredKey = false,
                activatedAt = 0L,
                lastError = lastError,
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
                    activatedAt = activatedAt,
                    lastError = lastError,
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
                    activatedAt = activatedAt,
                    lastError = lastError,
                    message = if (payload != null && verification.reason == "License has expired") {
                        "License expired$expiryText"
                    } else {
                        verification.reason
                    }
                )
            }
        }
    }

    @Synchronized
    private fun recordLastError(context: Context, message: String): String {
        val sanitized = sanitizeError(message)
        val store = preferences(context)
        store.edit().putString(KEY_LAST_ERROR, sanitized).apply()
        val current = _state.value
        val updated = current.copy(lastError = sanitized)
        if (updated != current) {
            _state.value = updated
            cachedState = cachedState?.copy(lastError = sanitized)
        }
        return sanitized
    }

    private fun sanitizeError(message: String): String {
        return LogSanitizer.sanitize(message, includeUrls = false).trim().take(MAX_ERROR_LENGTH)
    }

    @Synchronized
    private fun scheduleRevocationCheck(context: Context, rawKey: String, device: String) {
        val endpoint = BuildConfig.REVOCATION_ENDPOINT.trim()
        if (endpoint.isEmpty() || rawKey.isBlank()) return
        val appContext = context.applicationContext
        if (!NetworkStatus.isOnline(appContext)) return
        val keyHash = LicenseKeyAlgorithm.fingerprint(rawKey)
        val now = System.currentTimeMillis()
        if (keyHash == lastRevocationHash &&
            now >= lastRevocationAtMs &&
            now - lastRevocationAtMs < REVOCATION_CHECK_INTERVAL_MS
        ) {
            return
        }
        if (!revocationInFlight.add(keyHash)) return
        lastRevocationHash = keyHash
        lastRevocationAtMs = now
        revocationScope.launch {
            try {
                val result = try {
                    LicenseRevocationClient.check(endpoint, rawKey, deviceHashPrefix(context))
                } catch (error: Exception) {
                    RevocationResult.Unavailable(error.message ?: error.javaClass.simpleName)
                }
                applyRevocationResult(appContext, rawKey, device, result)
            } finally {
                synchronized(this@LicenseManager) {
                    revocationInFlight.remove(keyHash)
                }
            }
        }
    }

    private fun applyRevocationResult(
        context: Context,
        rawKey: String,
        device: String,
        result: RevocationResult
    ): Boolean {
        val revokedNow = synchronized(this) {
            val store = preferences(context)
            val storedKey = store.getString(KEY_LICENSE, "").orEmpty()
            if (LicenseKeyAlgorithm.normalizeKey(storedKey) !=
                LicenseKeyAlgorithm.normalizeKey(rawKey)
            ) {
                return@synchronized false
            }
            if (cachedDeviceHash != null && cachedDeviceHash != device) {
                return@synchronized false
            }
            when (result) {
                RevocationResult.NotRevoked -> false
                RevocationResult.Revoked -> {
                    val current = _state.value
                    if (!current.isPro) {
                        false
                    } else {
                        val revoked = current.copy(
                            isPro = false,
                            plan = "free",
                            lastError = "License revoked",
                            message = "License revoked"
                        )
                        cache(rawKey, device, revoked)
                        _state.value = revoked
                        true
                    }
                }
                is RevocationResult.Unavailable -> {
                    recordLastError(context, result.reason)
                    false
                }
            }
        }
        if (revokedNow) ProManager.onLicenseRevoked()
        return revokedNow
    }

    private fun preferences(context: Context): SharedPreferences {
        prefs?.let { return it }
        val store = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        prefs = store
        return store
    }
}

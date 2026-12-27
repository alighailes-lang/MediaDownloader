package com.mediadownloader

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.util.concurrent.TimeUnit

internal sealed interface RevocationResult {
    data object NotRevoked : RevocationResult
    data object Revoked : RevocationResult
    data class Unavailable(val reason: String) : RevocationResult
}

internal object LicenseRevocationClient {
    private const val TIMEOUT_SECONDS = 3L
    private const val CALL_TIMEOUT_SECONDS = 5L

    private val client = OkHttpClient.Builder()
        .connectTimeout(TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .readTimeout(TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .writeTimeout(TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .callTimeout(CALL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .retryOnConnectionFailure(false)
        .build()

    fun check(endpoint: String, rawKey: String, deviceHashPrefix: String): RevocationResult {
        val keyHash = LicenseKeyAlgorithm.fingerprint(rawKey)
        if (keyHash.isEmpty()) return RevocationResult.NotRevoked
        val baseUrl = endpoint.trim().toHttpUrlOrNull()
            ?: return RevocationResult.Unavailable("License check endpoint is invalid")
        val url = baseUrl.newBuilder()
            .addQueryParameter("keyHash", keyHash)
            .addQueryParameter("deviceHashPrefix", deviceHashPrefix)
            .build()
        val request = Request.Builder()
            .url(url)
            .header("Accept", "application/json")
            .get()
            .build()
        return try {
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    RevocationResult.Unavailable("License check HTTP ${response.code}")
                } else {
                    val body = response.body?.string().orEmpty()
                    val revokedKeys = parseRevokedKeys(body)
                    if (revokedKeys == null) {
                        RevocationResult.Unavailable("License check response is invalid")
                    } else if (isKeyRevoked(revokedKeys, rawKey)) {
                        RevocationResult.Revoked
                    } else {
                        RevocationResult.NotRevoked
                    }
                }
            }
        } catch (error: Exception) {
            RevocationResult.Unavailable(error.message ?: error.javaClass.simpleName)
        }
    }

    fun parseRevokedKeys(body: String): Set<String>? {
        return try {
            val root = JSONObject(body)
            val array = root.optJSONArray("revokedKeys") ?: return null
            val keys = mutableSetOf<String>()
            for (index in 0 until array.length()) {
                val value = array.opt(index) as? String ?: continue
                val trimmed = value.trim()
                if (trimmed.isNotEmpty()) keys.add(trimmed)
            }
            keys
        } catch (_: Exception) {
            null
        }
    }

    fun isKeyRevoked(revokedKeys: Set<String>, rawKey: String): Boolean {
        val normalized = LicenseKeyAlgorithm.normalizeKey(rawKey)
        if (normalized.isEmpty()) return false
        val keyHash = LicenseKeyAlgorithm.fingerprint(normalized)
        return revokedKeys.any { entry ->
            val trimmed = entry.trim()
            trimmed == normalized || trimmed.equals(keyHash, ignoreCase = true)
        }
    }
}

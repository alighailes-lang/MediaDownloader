package com.mediadownloader

import org.json.JSONObject
import java.security.MessageDigest
import java.util.Locale

data class LicensePayload(
    val version: Int,
    val plan: String,
    val pkg: String,
    val exp: Long,
    val dev: String
) {
    val isLifetime: Boolean get() = exp == 0L
    val isDeviceBound: Boolean get() = dev.isNotEmpty()
}

sealed interface LicenseVerification {
    data class Valid(val payload: LicensePayload) : LicenseVerification
    data class Invalid(
        val reason: String,
        val payload: LicensePayload? = null
    ) : LicenseVerification
}

/**
 * Offline license format: `MDPRO1-<payloadBase64Url>.<signatureBase64Url>`.
 *
 * The payload is compact JSON (`v`, `plan`, `pkg`, `exp`, `dev`) and the signature
 * is Ed25519 over the exact UTF-8 payload bytes. Verification uses the embedded
 * public key below and the pure-Kotlin RFC 8032 verifier in [Ed25519], so no
 * Conscrypt/BouncyCastle provider or network access is required.
 */
object LicenseKeyAlgorithm {
    const val PREFIX = "MDPRO1-"
    const val VERSION = 1
    const val PLAN_PRO = "pro"
    const val PUBLIC_KEY_BASE64URL = "ScBD9_-CXuHPnIKUdoOXIiFNAvK22XY1fuQvJvzebLI"

    private const val MAX_KEY_LENGTH = 4096
    private const val BASE64URL_CHARS =
        "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"
    private val base64UrlRegex = Regex("^[A-Za-z0-9_-]+={0,2}$")
    private val devicePrefixRegex = Regex("^[0-9a-fA-F]{8,64}$")

    fun normalizeKey(rawKey: String): String {
        return rawKey.filterNot { it.isWhitespace() }
    }

    fun fingerprint(rawKey: String): String {
        val normalized = normalizeKey(rawKey)
        if (normalized.isEmpty()) return ""
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(normalized.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { byte ->
            (byte.toInt() and 0xFF).toString(16).padStart(2, '0')
        }
    }

    fun verify(
        rawKey: String,
        expectedPackage: String,
        deviceHash: String?,
        nowSeconds: Long = System.currentTimeMillis() / 1000L
    ): LicenseVerification {
        return verifyWithPublicKey(
            rawKey = rawKey,
            publicKeyBase64Url = PUBLIC_KEY_BASE64URL,
            expectedPackage = expectedPackage,
            deviceHash = deviceHash,
            nowSeconds = nowSeconds
        )
    }

    internal fun verifyWithPublicKey(
        rawKey: String,
        publicKeyBase64Url: String,
        expectedPackage: String,
        deviceHash: String?,
        nowSeconds: Long
    ): LicenseVerification {
        val normalized = normalizeKey(rawKey)
        if (normalized.isEmpty()) return LicenseVerification.Invalid("Paste a license key first")
        if (normalized.length > MAX_KEY_LENGTH) {
            return LicenseVerification.Invalid("License key is too long")
        }
        if (!normalized.startsWith(PREFIX)) {
            return LicenseVerification.Invalid("License key must start with $PREFIX")
        }
        val body = normalized.removePrefix(PREFIX)
        val parts = body.split('.')
        if (parts.size != 2 || parts[0].isEmpty() || parts[1].isEmpty()) {
            return LicenseVerification.Invalid("License key format is invalid")
        }
        val payloadBytes = decodeBase64Url(parts[0])
            ?: return LicenseVerification.Invalid("License payload is not valid Base64URL")
        val signature = decodeBase64Url(parts[1])
            ?: return LicenseVerification.Invalid("License signature is not valid Base64URL")
        if (signature.size != 64) {
            return LicenseVerification.Invalid("License signature is invalid")
        }
        val publicKey = decodeBase64Url(publicKeyBase64Url)
        if (publicKey == null || publicKey.size != 32) {
            return LicenseVerification.Invalid("License public key is invalid")
        }
        if (!Ed25519.verify(publicKey, payloadBytes, signature)) {
            return LicenseVerification.Invalid("Invalid license signature")
        }

        val json = try {
            JSONObject(String(payloadBytes, Charsets.UTF_8))
        } catch (_: Exception) {
            return LicenseVerification.Invalid("License payload is not valid JSON")
        }
        val payload = when (val parsed = parsePayload(json)) {
            is PayloadParse.Ok -> parsed.payload
            is PayloadParse.Error -> return LicenseVerification.Invalid(parsed.reason)
        }
        if (payload.pkg != expectedPackage) {
            return LicenseVerification.Invalid("License is not valid for this app package", payload)
        }
        if (payload.exp != 0L && payload.exp <= nowSeconds) {
            return LicenseVerification.Invalid("License has expired", payload)
        }
        if (payload.dev.isNotEmpty()) {
            val normalizedDevice = deviceHash?.lowercase(Locale.US).orEmpty()
            if (normalizedDevice.isEmpty() || !normalizedDevice.startsWith(payload.dev)) {
                return LicenseVerification.Invalid(
                    "License is bound to a different device",
                    payload
                )
            }
        }
        return LicenseVerification.Valid(payload)
    }

    private sealed interface PayloadParse {
        data class Ok(val payload: LicensePayload) : PayloadParse
        data class Error(val reason: String) : PayloadParse
    }

    private fun parsePayload(json: JSONObject): PayloadParse {
        val versionValue = json.opt("v")
        val version = (versionValue as? Number)?.toInt()
            ?: return PayloadParse.Error("License payload is missing a valid version")
        if (version != VERSION) {
            return PayloadParse.Error("Unsupported license version: $version")
        }
        val planValue = json.opt("plan")
        val plan = planValue as? String
            ?: return PayloadParse.Error("License payload is missing a plan")
        if (plan != PLAN_PRO) {
            return PayloadParse.Error("Unsupported license plan: $plan")
        }
        val pkgValue = json.opt("pkg")
        val pkg = pkgValue as? String
            ?: return PayloadParse.Error("License payload is missing a package name")
        if (pkg.isBlank()) {
            return PayloadParse.Error("License payload has an empty package name")
        }
        val expValue = json.opt("exp")
        val exp = (expValue as? Number)?.toLong()
            ?: return PayloadParse.Error("License payload is missing an expiry timestamp")
        if (exp < 0L) {
            return PayloadParse.Error("License payload has an invalid expiry timestamp")
        }
        val devValue = json.opt("dev")
        val dev = when (devValue) {
            null, JSONObject.NULL -> ""
            is String -> devValue.trim()
            else -> return PayloadParse.Error("License payload has an invalid device binding")
        }
        if (dev.isNotEmpty() && !devicePrefixRegex.matches(dev)) {
            return PayloadParse.Error("License payload has an invalid device binding")
        }
        return PayloadParse.Ok(
            LicensePayload(
                version = version,
                plan = plan,
                pkg = pkg,
                exp = exp,
                dev = dev.lowercase(Locale.US)
            )
        )
    }

    private fun decodeBase64Url(value: String): ByteArray? {
        if (!base64UrlRegex.matches(value)) return null
        val unpadded = value.trimEnd('=')
        val padding = value.length - unpadded.length
        if (unpadded.length % 4 == 1) return null
        if (padding > 0 && (unpadded.length + padding) % 4 != 0) return null
        val output = ByteArray(unpadded.length * 3 / 4)
        var buffer = 0
        var bits = 0
        var outIndex = 0
        for (ch in unpadded) {
            val digit = BASE64URL_CHARS.indexOf(ch)
            if (digit < 0) return null
            buffer = (buffer shl 6) or digit
            bits += 6
            if (bits >= 8) {
                bits -= 8
                output[outIndex++] = (buffer shr bits).toByte()
            }
        }
        return output.copyOf(outIndex)
    }
}

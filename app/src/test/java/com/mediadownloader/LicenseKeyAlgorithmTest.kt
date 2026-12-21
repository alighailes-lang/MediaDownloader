package com.mediadownloader

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.charset.StandardCharsets
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.interfaces.EdECPublicKey
import java.util.Base64

class LicenseKeyAlgorithmTest {
    private val packageName = "com.mediadownloader"
    private val now = 1_700_000_000L

    @Test
    fun blankKeyIsRejected() {
        val invalid = assertInvalid(LicenseKeyAlgorithm.verify("  ", packageName, null, now))
        assertEquals("Paste a license key first", invalid.reason)
    }

    @Test
    fun keyWithWrongPrefixIsRejected() {
        val invalid = assertInvalid(LicenseKeyAlgorithm.verify("PRO-abc.def", packageName, null, now))
        assertEquals("License key must start with ${LicenseKeyAlgorithm.PREFIX}", invalid.reason)
    }

    @Test
    fun keyWithMissingSignatureIsRejected() {
        val key = LicenseKeyAlgorithm.PREFIX + encode("{}".toByteArray(StandardCharsets.UTF_8))
        val invalid = assertInvalid(LicenseKeyAlgorithm.verify(key, packageName, null, now))
        assertEquals("License key format is invalid", invalid.reason)
    }

    @Test
    fun oversizedKeyIsRejected() {
        val key = LicenseKeyAlgorithm.PREFIX + "a".repeat(4096)
        val invalid = assertInvalid(LicenseKeyAlgorithm.verify(key, packageName, null, now))
        assertEquals("License key is too long", invalid.reason)
    }

    @Test
    fun malformedBase64UrlPayloadIsRejected() {
        val invalid = assertInvalid(LicenseKeyAlgorithm.verify("MDPRO1-***.AAAA", packageName, null, now))
        assertEquals("License payload is not valid Base64URL", invalid.reason)
    }

    @Test
    fun impossibleBase64UrlLengthIsRejected() {
        val invalid = assertInvalid(LicenseKeyAlgorithm.verify("MDPRO1-A.AAAA", packageName, null, now))
        assertEquals("License payload is not valid Base64URL", invalid.reason)
    }

    @Test
    fun malformedBase64UrlSignatureIsRejected() {
        val payload = encode("{}".toByteArray(StandardCharsets.UTF_8))
        val invalid = assertInvalid(
            LicenseKeyAlgorithm.verify("${LicenseKeyAlgorithm.PREFIX}$payload.***", packageName, null, now)
        )
        assertEquals("License signature is not valid Base64URL", invalid.reason)
    }

    @Test
    fun shortSignatureIsRejected() {
        val payload = encode("{}".toByteArray(StandardCharsets.UTF_8))
        val signature = encode(ByteArray(8) { 1 })
        val invalid = assertInvalid(
            LicenseKeyAlgorithm.verify(
                "${LicenseKeyAlgorithm.PREFIX}$payload.$signature",
                packageName,
                null,
                now
            )
        )
        assertEquals("License signature is invalid", invalid.reason)
    }

    @Test
    fun tamperedPayloadFailsEd25519Verification() {
        val pair = generateKeyPair()
        val original = payloadJson()
        val signature = sign(pair, original.toByteArray(StandardCharsets.UTF_8))
        val tampered = original.replace(packageName, "com.attacker")
        val tamperedBytes = tampered.toByteArray(StandardCharsets.UTF_8)
        val key = "${LicenseKeyAlgorithm.PREFIX}${encode(tamperedBytes)}.${encode(signature)}"

        val invalid = assertInvalid(
            verifyWithKey(key, pair, expectedPackage = "com.attacker")
        )
        assertEquals("Invalid license signature", invalid.reason)
        assertNull(invalid.payload)
    }

    @Test
    fun embeddedPublicKeyRejectsLicenseSignedByAnotherKey() {
        val pair = generateKeyPair()
        val key = signedKey(pair, payloadJson())
        val invalid = assertInvalid(LicenseKeyAlgorithm.verify(key, packageName, null, now))
        assertEquals("Invalid license signature", invalid.reason)
    }

    @Test
    fun validLicenseIsAccepted() {
        val pair = generateKeyPair()
        val key = signedKey(pair, payloadJson(exp = now + 3600, dev = ""))
        val result = verifyWithKey(key, pair, nowSeconds = now)
        assertTrue("Expected Valid but was $result", result is LicenseVerification.Valid)
        val payload = (result as LicenseVerification.Valid).payload
        assertEquals(1, payload.version)
        assertEquals("pro", payload.plan)
        assertEquals(packageName, payload.pkg)
        assertEquals(now + 3600, payload.exp)
        assertEquals("", payload.dev)
    }

    @Test
    fun lifetimeLicenseIsAccepted() {
        val pair = generateKeyPair()
        val key = signedKey(pair, payloadJson(exp = 0))
        val result = verifyWithKey(key, pair, nowSeconds = 4_102_444_800L)
        assertTrue("Expected Valid but was $result", result is LicenseVerification.Valid)
        assertTrue((result as LicenseVerification.Valid).payload.isLifetime)
    }

    @Test
    fun expiredLicenseIsRejected() {
        val pair = generateKeyPair()
        val key = signedKey(pair, payloadJson(exp = now))
        val invalid = assertInvalid(verifyWithKey(key, pair, nowSeconds = now))
        assertEquals("License has expired", invalid.reason)
        assertEquals(now, invalid.payload?.exp)
    }

    @Test
    fun packageMismatchIsRejected() {
        val pair = generateKeyPair()
        val key = signedKey(pair, payloadJson(pkg = "com.example.other"))
        val invalid = assertInvalid(verifyWithKey(key, pair, expectedPackage = packageName))
        assertEquals("License is not valid for this app package", invalid.reason)
        assertEquals("com.example.other", invalid.payload?.pkg)
    }

    @Test
    fun deviceBoundLicenseAcceptsMatchingPrefixOfAtLeastEightChars() {
        val pair = generateKeyPair()
        val key = signedKey(pair, payloadJson(dev = "a1b2c3d4"))
        val result = verifyWithKey(key, pair, deviceHash = "A1B2C3D4ffff0000")
        assertTrue("Expected Valid but was $result", result is LicenseVerification.Valid)
        assertEquals("a1b2c3d4", (result as LicenseVerification.Valid).payload.dev)
    }

    @Test
    fun deviceBindingShorterThanEightHexCharsIsRejected() {
        val pair = generateKeyPair()
        val key = signedKey(pair, payloadJson(dev = "a1b2c3d"))
        val invalid = assertInvalid(
            verifyWithKey(key, pair, deviceHash = "a1b2c3dffff0000")
        )
        assertEquals("License payload has an invalid device binding", invalid.reason)
        assertNull(invalid.payload)
    }

    @Test
    fun deviceBindingLongerThan64CharsIsRejected() {
        val pair = generateKeyPair()
        val key = signedKey(pair, payloadJson(dev = "a".repeat(65)))
        val invalid = assertInvalid(verifyWithKey(key, pair, deviceHash = "a".repeat(65)))
        assertEquals("License payload has an invalid device binding", invalid.reason)
    }

    @Test
    fun nonHexDeviceBindingIsRejected() {
        val pair = generateKeyPair()
        val key = signedKey(pair, payloadJson(dev = "a1b2c3dz"))
        val invalid = assertInvalid(verifyWithKey(key, pair, deviceHash = "a1b2c3dz"))
        assertEquals("License payload has an invalid device binding", invalid.reason)
    }

    @Test
    fun deviceBoundLicenseRequiresMatchingDeviceHash() {
        val pair = generateKeyPair()
        val key = signedKey(pair, payloadJson(dev = "a1b2c3d4"))

        val missing = assertInvalid(verifyWithKey(key, pair, deviceHash = null))
        assertEquals("License is bound to a different device", missing.reason)
        assertNotNull(missing.payload)

        val other = assertInvalid(verifyWithKey(key, pair, deviceHash = "ffffffffffffffff"))
        assertEquals("License is bound to a different device", other.reason)
    }

    @Test
    fun invalidJsonPayloadIsRejected() {
        val pair = generateKeyPair()
        val key = signedKey(pair, "not json")
        val invalid = assertInvalid(verifyWithKey(key, pair))
        assertEquals("License payload is not valid JSON", invalid.reason)
    }

    @Test
    fun unsupportedPayloadVersionIsRejected() {
        val pair = generateKeyPair()
        val payload = """{"v":2,"plan":"pro","pkg":"$packageName","exp":0,"dev":""}"""
        val key = signedKey(pair, payload)
        val invalid = assertInvalid(verifyWithKey(key, pair))
        assertEquals("Unsupported license version: 2", invalid.reason)
    }

    private fun assertInvalid(result: LicenseVerification): LicenseVerification.Invalid {
        assertTrue("Expected Invalid but was $result", result is LicenseVerification.Invalid)
        return result as LicenseVerification.Invalid
    }

    private fun payloadJson(
        pkg: String = packageName,
        exp: Long = now + 3600,
        dev: String = ""
    ): String = """{"v":1,"plan":"pro","pkg":"$pkg","exp":$exp,"dev":"$dev"}"""

    private fun generateKeyPair(): KeyPair =
        KeyPairGenerator.getInstance("Ed25519").generateKeyPair()

    private fun signedKey(pair: KeyPair, payloadJson: String): String {
        val payload = payloadJson.toByteArray(StandardCharsets.UTF_8)
        return "${LicenseKeyAlgorithm.PREFIX}${encode(payload)}.${encode(sign(pair, payload))}"
    }

    private fun sign(pair: KeyPair, payload: ByteArray): ByteArray {
        val signer = Signature.getInstance("Ed25519")
        signer.initSign(pair.private)
        signer.update(payload)
        return signer.sign()
    }

    private fun verifyWithKey(
        key: String,
        pair: KeyPair,
        expectedPackage: String = packageName,
        deviceHash: String? = null,
        nowSeconds: Long = now
    ): LicenseVerification = LicenseKeyAlgorithm.verifyWithPublicKey(
        rawKey = key,
        publicKeyBase64Url = publicKeyBase64Url(pair),
        expectedPackage = expectedPackage,
        deviceHash = deviceHash,
        nowSeconds = nowSeconds
    )

    private fun publicKeyBase64Url(pair: KeyPair): String {
        val point = (pair.public as EdECPublicKey).point
        val y = point.y.toByteArray()
        val raw = ByteArray(32)
        for (i in raw.indices) {
            raw[i] = if (i < y.size) y[y.size - 1 - i] else 0
        }
        if (point.isXOdd) raw[31] = (raw[31].toInt() or 0x80).toByte()
        return encode(raw)
    }

    private fun encode(bytes: ByteArray): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
}

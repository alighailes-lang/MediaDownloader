package com.mediadownloader

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TelemetryTest {
    @Test
    fun telemetryPolicyAllowsOncePerDay() {
        assertTrue(TelemetryPolicy.isDue(1_000L, 0L))
        assertTrue(TelemetryPolicy.isDue(TelemetryPolicy.MIN_INTERVAL_MS, 0L))
        assertFalse(TelemetryPolicy.isDue(TelemetryPolicy.MIN_INTERVAL_MS - 1L, 1L))
        assertTrue(TelemetryPolicy.isDue(TelemetryPolicy.MIN_INTERVAL_MS + 1L, 1L))
        assertFalse(TelemetryPolicy.isDue(500L, 1_000L))
    }

    @Test
    fun telemetryPayloadContainsExpectedFields() {
        val json = TelemetryPayload(
            pkg = "com.mediadownloader",
            versionCode = 18,
            plan = "pro",
            deviceHashPrefix = "0123456789abcdef",
            licenseExp = 1_700_000_000L,
            installId = "install-123"
        ).toJson()
        assertEquals("com.mediadownloader", json.getString("pkg"))
        assertEquals(18, json.getInt("versionCode"))
        assertEquals("pro", json.getString("plan"))
        assertEquals("0123456789abcdef", json.getString("deviceHashPrefix"))
        assertEquals(1_700_000_000L, json.getLong("licenseExp"))
        assertEquals("install-123", json.getString("installId"))
        assertEquals(
            setOf("pkg", "versionCode", "plan", "deviceHashPrefix", "licenseExp", "installId"),
            json.keys().asSequence().toSet()
        )
    }

    @Test
    fun keyFingerprintIsStableSha256OfNormalizedKey() {
        val fingerprint = LicenseKeyAlgorithm.fingerprint(" MDPRO1-abc.def\n")
        assertTrue(fingerprint.matches(Regex("[0-9a-f]{64}")))
        assertEquals(fingerprint, LicenseKeyAlgorithm.fingerprint("MDPRO1-abc.def"))
        assertEquals("", LicenseKeyAlgorithm.fingerprint("   "))
    }

    @Test
    fun revocationListParsingAndMatching() {
        val revoked = LicenseRevocationClient.parseRevokedKeys(
            """{"revokedKeys":["abc123"," MDPRO1-abc.def ","",42]}"""
        )
        assertEquals(setOf("abc123", "MDPRO1-abc.def"), revoked)
        assertNull(LicenseRevocationClient.parseRevokedKeys("""{"other":[]}"""))
        assertNull(LicenseRevocationClient.parseRevokedKeys("not json"))

        val rawKey = "MDPRO1-abc.def"
        val hash = LicenseKeyAlgorithm.fingerprint(rawKey)
        assertTrue(LicenseRevocationClient.isKeyRevoked(setOf(rawKey), rawKey))
        assertTrue(LicenseRevocationClient.isKeyRevoked(setOf(hash), rawKey))
        assertTrue(LicenseRevocationClient.isKeyRevoked(setOf(hash.uppercase()), rawKey))
        assertFalse(LicenseRevocationClient.isKeyRevoked(setOf("unrelated"), rawKey))
    }
}

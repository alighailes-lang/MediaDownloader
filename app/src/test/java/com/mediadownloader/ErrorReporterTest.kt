package com.mediadownloader

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ErrorReporterTest {
    @Test
    fun urlSanitizerClassifiesMediaAndWebpages() {
        assertEquals("photo", UrlSanitizer.classify("https://cdn.example.com/a/photo.JPG?token=abc"))
        assertEquals("video", UrlSanitizer.classify("https://www.youtube.com/watch?v=abc123"))
        assertEquals("photo", UrlSanitizer.classify("https://www.tiktok.com/@user/photo/123"))
        assertEquals("video", UrlSanitizer.classify("https://www.tiktok.com/@user/video/123"))
        assertEquals("video", UrlSanitizer.classify("https://example.com/media/clip.mp4"))
        assertEquals("webpage", UrlSanitizer.classify("https://example.com/docs/page"))
        assertEquals("unknown", UrlSanitizer.classify("ftp://example.com/a.jpg"))
        assertEquals("unknown", UrlSanitizer.classify(""))
    }

    @Test
    fun urlSanitizerStripsSecretsButKeepsSafeQuery() {
        val sanitized = UrlSanitizer.sanitize(
            "https://user:pass@www.youtube.com:443/watch?v=abc123&access_token=secret&sig=abc#frag"
        )
        assertEquals("video", sanitized.kind)
        assertEquals("https://www.youtube.com/watch?v=abc123", sanitized.url)
    }

    @Test
    fun urlSanitizerRedactsTokenLikeValuesInPathAndQuery() {
        val jwt = "eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxMjM0NTY3ODkwIn0.abcdefghijklmnop"
        val sanitized = UrlSanitizer.sanitize(
            "https://example.com/files/$jwt/report.png?x=$jwt&keep=yes"
        )
        assertEquals("photo", sanitized.kind)
        assertEquals("https://example.com/files/redacted-token/report.png?keep=yes", sanitized.url)
    }

    @Test
    fun invalidUrlsBecomeUnknownAndEmpty() {
        assertEquals(SanitizedUrl("", "unknown"), UrlSanitizer.sanitize("ftp://secret.example/a.jpg"))
        assertEquals(SanitizedUrl("", "unknown"), UrlSanitizer.sanitize("not a url"))
    }

    @Test
    fun breadcrumbTrackerKeepsLastTwentyWithTimestampsAndSanitizesDetail() {
        BreadcrumbTracker.clear()
        try {
            for (index in 1..25) {
                BreadcrumbTracker.record("action$index", "detail$index", 1_000L + index)
            }
            val snapshot = BreadcrumbTracker.snapshot()
            assertEquals(20, snapshot.size)
            assertEquals("action6", snapshot.first().action)
            assertEquals("action25", snapshot.last().action)
            assertEquals(1_025L, snapshot.last().timestampMs)

            BreadcrumbTracker.record("secret", "token=abc123 https://example.com/a?x=1")
            val last = BreadcrumbTracker.snapshot().last()
            assertFalse(last.detail.contains("abc123"))
            assertFalse(last.detail.contains("https://"))
            assertTrue(last.detail.contains("[redacted"))
        } finally {
            BreadcrumbTracker.clear()
        }
    }

    @Test
    fun errorReportEncoderIncludesSanitizedContext() {
        val report = ErrorReport(
            id = "report-1",
            createdAt = 1234L,
            type = "crash",
            source = "uncaught",
            message = "Crash with Bearer eyJhbGciOiJIUzI1NiJ9.payload.signature",
            stackTrace = "java.lang.IllegalStateException: token=abc123\n at com.mediadownloader.Main.run(Main.kt:1)",
            targetUrl = "https://example.com/watch?v=9&access_token=secret",
            breadcrumbs = listOf(Breadcrumb(1000L, "download_tap", "")),
            pkg = "com.mediadownloader",
            versionCode = 18,
            plan = "pro",
            deviceHashPrefix = "0123456789abcdef"
        )

        val json = JSONObject(ErrorReportEncoder.encode(report))
        assertEquals("report-1", json.getString("id"))
        assertEquals(1234L, json.getLong("createdAt"))
        assertEquals("crash", json.getString("type"))
        assertEquals("uncaught", json.getString("source"))
        assertEquals("com.mediadownloader", json.getString("pkg"))
        assertEquals(18, json.getInt("versionCode"))
        assertEquals("pro", json.getString("plan"))
        assertEquals("0123456789abcdef", json.getString("deviceHashPrefix"))
        assertEquals("https://example.com/watch?v=9", json.getString("url"))
        assertEquals("video", json.getString("url_kind"))
        assertFalse(json.getString("message").contains("eyJ"))
        assertFalse(json.getString("stackTrace").contains("abc123"))
        val crumbs = json.getJSONArray("breadcrumbs")
        assertEquals(1, crumbs.length())
        assertEquals("download_tap", crumbs.getJSONObject(0).getString("action"))
        assertEquals(1000L, crumbs.getJSONObject(0).getLong("ts"))
    }

    @Test
    fun errorReportEncoderEnforcesMaximumPayloadSize() {
        val report = ErrorReport(
            id = "huge-report",
            createdAt = 1234L,
            type = "error",
            source = "DownloadService",
            message = "m".repeat(100_000),
            stackTrace = "s".repeat(200_000),
            targetUrl = "https://example.com/" + "a".repeat(50_000),
            breadcrumbs = List(20) {
                Breadcrumb(1_000L + it, "action".repeat(100), "detail".repeat(100))
            },
            pkg = "com.mediadownloader",
            versionCode = 18,
            plan = "free",
            deviceHashPrefix = "0123456789abcdef"
        )

        val encoded = ErrorReportEncoder.encode(report)
        assertTrue(encoded.toByteArray(Charsets.UTF_8).size <= ErrorReportEncoder.MAX_REPORT_BYTES)
        val json = JSONObject(encoded)
        assertEquals("huge-report", json.getString("id"))
        assertEquals("error", json.getString("type"))
    }

    @Test
    fun errorReportPolicyBoundsQueueAndThrottlesFlushes() {
        assertEquals(
            listOf("1", "2", "3"),
            ErrorReportPolicy.appendBounded(listOf("1", "2"), "3", max = 3)
        )
        assertEquals(
            listOf("2", "3", "4"),
            ErrorReportPolicy.appendBounded(listOf("1", "2", "3"), "4", max = 3)
        )
        assertTrue(ErrorReportPolicy.shouldFlush(1_000L, 0L))
        assertFalse(ErrorReportPolicy.shouldFlush(1_000L + 59_999L, 1_000L))
        assertTrue(ErrorReportPolicy.shouldFlush(1_000L + 60_000L, 1_000L))
        assertFalse(ErrorReportPolicy.shouldFlush(500L, 1_000L))
    }

    @Test
    fun errorEndpointUsesConfiguredHostOrTelemetryOrigin() {
        assertEquals(
            "https://collector.example/api/errors",
            CrashAndErrorReporter.resolveEndpoint("https://collector.example", "")
        )
        assertEquals(
            "https://collector.example/v1/api/errors",
            CrashAndErrorReporter.resolveEndpoint("https://collector.example/v1/api/errors", "")
        )
        assertEquals(
            "https://api.example/api/errors",
            CrashAndErrorReporter.resolveEndpoint("", "https://api.example/api/telemetry")
        )
        assertNull(CrashAndErrorReporter.resolveEndpoint("", ""))
        assertNull(CrashAndErrorReporter.resolveEndpoint("not a url", ""))
    }
}

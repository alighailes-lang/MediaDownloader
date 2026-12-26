package com.mediadownloader

import org.junit.Assert.assertEquals
import org.junit.Test

class LogSanitizerTest {
    @Test
    fun urlsAreRedactedByDefault() {
        assertEquals(
            "Fetching [redacted-url] failed",
            LogSanitizer.sanitize("Fetching https://example.com/a?x=1 failed")
        )
    }

    @Test
    fun urlsWithIncludeUrlsKeepOnlySchemeHostPortAndPath() {
        val input = "Downloading https://user:pass@example.com:8443/files/page.html?page=2#section now"
        assertEquals(
            "Downloading https://example.com:8443/files/page.html now",
            LogSanitizer.sanitize(input, includeUrls = true)
        )
    }

    @Test
    fun sanitizeUrlNormalizesSchemeAndStripsQueryFragmentAndUserInfo() {
        assertEquals(
            "https://example.com:8443/a/b",
            LogSanitizer.sanitizeUrl("HTTPS://user:pass@example.com:8443/a/b?token=1#frag")
        )
        assertEquals("[redacted-url]", LogSanitizer.sanitizeUrl("ftp://example.com/file"))
        assertEquals("[redacted-url]", LogSanitizer.sanitizeUrl("not a url"))
        assertEquals("[redacted-url]", LogSanitizer.sanitizeUrl(""))
    }

    @Test
    fun cookieHeadersAreRedacted() {
        assertEquals(
            "cookie: [redacted]\nnext",
            LogSanitizer.sanitize("cookie: session=abc123; theme=dark\nnext")
        )
        assertEquals(
            "Set-Cookie: [redacted]",
            LogSanitizer.sanitize("Set-Cookie: sid=abc; HttpOnly")
        )
        assertEquals(
            """{"Cookie":"[redacted]","user":"bob"}""",
            LogSanitizer.sanitize("""{"Cookie":"session=abc","user":"bob"}""")
        )
    }

    @Test
    fun authorizationHeadersAndSchemesAreRedacted() {
        assertEquals(
            "Authorization: [redacted]",
            LogSanitizer.sanitize("Authorization: Bearer eyJhbGciOiJIUzI1NiJ9.payload.sig")
        )
        assertEquals(
            "Calling API with Bearer [redacted] now",
            LogSanitizer.sanitize("Calling API with Bearer eyJhbGciOiJIUzI1NiJ9.payload.sig now")
        )
        assertEquals(
            "Basic [redacted]",
            LogSanitizer.sanitize("Basic dXNlcjpwYXNz")
        )
    }

    @Test
    fun queryAndJsonSecretsAreRedacted() {
        assertEquals(
            "Request failed: access_token=[redacted]&refresh_token=[redacted]",
            LogSanitizer.sanitize("Request failed: access_token=abc123&refresh_token=def456")
        )
        assertEquals(
            """{"access_token":"[redacted]","user":"bob"}""",
            LogSanitizer.sanitize("""{"access_token":"secret-token","user":"bob"}""")
        )
    }

    @Test
    fun cookieCliOptionsAreRedacted() {
        assertEquals(
            "yt-dlp --cookies [redacted] --cookies-from-browser [redacted] --cookies=[redacted]",
            LogSanitizer.sanitize(
                "yt-dlp --cookies cookies.txt --cookies-from-browser chrome --cookies=more.txt"
            )
        )
    }

    @Test
    fun licenseKeysAndFieldsAreRedacted() {
        assertEquals(
            "license=[redacted]",
            LogSanitizer.sanitize("license: MDPRO1-eyJ2IjoxfQ.c2lnbmF0dXJl")
        )
        assertEquals(
            """{"license_key":"[redacted]"}""",
            LogSanitizer.sanitize("""{"license_key":"MDPRO1-eyJ2IjoxfQ.c2lnbmF0dXJl"}""")
        )
        assertEquals(
            "LicenseKey=[redacted]",
            LogSanitizer.sanitize("LicenseKey: secret-value")
        )
        assertEquals(
            "license=[redacted]",
            LogSanitizer.sanitize("license: MDPRO1-eyJ2IjoxfQ==.c2lnbmF0dXJl==")
        )
    }

    @Test
    fun additionalTokenAndKeyHeadersAreRedacted() {
        assertEquals(
            "X-API-Key: [redacted]",
            LogSanitizer.sanitize("X-API-Key: sk-live-abcdefghijklmnopqrstuvwxyz")
        )
        assertEquals(
            "X-Auth-Token: [redacted]",
            LogSanitizer.sanitize("X-Auth-Token: abcdef1234567890")
        )
        assertEquals(
            "token: [redacted]",
            LogSanitizer.sanitize("token: secret-token-value")
        )
        assertEquals(
            "Using [redacted-token]",
            LogSanitizer.sanitize("Using ghp_abcdefghijklmnopqrstuvwxyz123456")
        )
        assertEquals(
            "JWT [redacted-token]",
            LogSanitizer.sanitize("JWT eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxMjM0NTY3ODkwIn0.abcdefghijklmnop")
        )
    }

    @Test
    fun camelCaseAndJsonSecretFieldsAreRedacted() {
        assertEquals(
            """{"accessToken":"[redacted]","client_secret":"[redacted]","ok":true}""",
            LogSanitizer.sanitize(
                """{"accessToken":"abc123","client_secret":"shh","ok":true}"""
            )
        )
        assertEquals(
            "idToken=[redacted] auth_token=[redacted]",
            LogSanitizer.sanitize("idToken=abc123 auth_token=def456")
        )
    }
}

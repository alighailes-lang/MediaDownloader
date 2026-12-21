package com.mediadownloader

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class UrlNormalizerTest {
    @Test
    fun extractUrlsNormalizesSchemeTrimsPunctuationAndDeduplicates() {
        val text = "See HTTP://Example.com/Path?x=1, then https://example.com/a. " +
            "Also (http://example.com/b) and https://example.com/a"
        val urls = UrlNormalizer.extractUrls(text)
        assertEquals(
            listOf(
                "http://Example.com/Path?x=1",
                "https://example.com/a",
                "http://example.com/b"
            ),
            urls
        )
    }

    @Test
    fun extractUrlsIgnoresNonHttpSchemesAndPlainText() {
        assertEquals(
            emptyList<String>(),
            UrlNormalizer.extractUrls("ftp://example.com file:///tmp/a example.com")
        )
        assertEquals(emptyList<String>(), UrlNormalizer.extractUrls(""))
    }

    @Test
    fun normalizeSchemeLowercasesOnlyTheScheme() {
        assertEquals("http://Example.com/A", UrlNormalizer.normalizeScheme("HTTP://Example.com/A"))
        assertEquals("https://Example.com/A", UrlNormalizer.normalizeScheme("HtTpS://Example.com/A"))
        assertEquals("ftp://Example.com/A", UrlNormalizer.normalizeScheme("ftp://Example.com/A"))
    }

    @Test
    fun detectPlatformRecognizesKnownHostsAndSubdomains() {
        assertEquals(Platform.TIKTOK, UrlNormalizer.detectPlatform("https://www.tiktok.com/@user/video/1"))
        assertEquals(Platform.TIKTOK, UrlNormalizer.detectPlatform("https://vm.tiktok.com/abc"))
        assertEquals(Platform.YOUTUBE, UrlNormalizer.detectPlatform("https://youtu.be/abc"))
        assertEquals(Platform.YOUTUBE, UrlNormalizer.detectPlatform("https://m.youtube.com/watch?v=abc"))
        assertEquals(Platform.FACEBOOK, UrlNormalizer.detectPlatform("https://www.facebook.com/watch/?v=1"))
        assertEquals(Platform.FACEBOOK, UrlNormalizer.detectPlatform("https://fb.watch/abc/"))
        assertEquals(Platform.FACEBOOK, UrlNormalizer.detectPlatform("https://fb.com/abc"))
    }

    @Test
    fun detectPlatformUsesHostNotSubstringOrSuffixLookalikes() {
        assertEquals(Platform.OTHER, UrlNormalizer.detectPlatform("https://notyoutube.com/watch?v=abc"))
        assertEquals(Platform.OTHER, UrlNormalizer.detectPlatform("https://tiktok.com.attacker.example/"))
        assertEquals(Platform.OTHER, UrlNormalizer.detectPlatform("https://evil.example/?next=https://youtu.be/abc"))
        assertEquals(Platform.OTHER, UrlNormalizer.detectPlatform("not a url"))
        assertEquals(Platform.OTHER, UrlNormalizer.detectPlatform(""))
    }

    @Test
    fun detectPlatformHandlesMissingSchemeAndUppercaseHost() {
        assertEquals(Platform.YOUTUBE, UrlNormalizer.detectPlatform("www.youtube.com/watch?v=abc"))
        assertEquals(Platform.TIKTOK, UrlNormalizer.detectPlatform("HTTPS://WWW.TIKTOK.COM/@user/video/1"))
    }
}

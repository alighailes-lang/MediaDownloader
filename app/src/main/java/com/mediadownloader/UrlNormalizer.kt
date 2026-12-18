package com.mediadownloader

import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

data class NormalizedUrl(
    val original: String,
    val normalized: String,
    val platform: Platform,
    val videoId: String?
)

enum class Platform {
    TIKTOK, YOUTUBE, FACEBOOK, OTHER
}

object UrlNormalizer {
    private val httpClient = OkHttpClient.Builder()
        .addInterceptor { chain ->
            val request = chain.request()
            val newRequest = request.newBuilder()
                .userAgent("Mozilla/5.0 (Android 13; Mobile; rv:99.0) Gecko/99.0 Firefox/99.0")
                .build()
            chain.proceed(newRequest)
        }
        .build()

    fun extractUrls(text: String): List<String> {
        val pattern = """(?:https?://[^\s<>"'\),;]+)"""
        return text.matchAll(Regex(pattern)).map { it.group(0) }.toList()
    }

    fun normalize(url: String): NormalizedUrl {
        var lower = url.lowercase()

        when {
            lower.startsWith("https://pornhub.com/shorties/") -> {
                val id = lower.replace("https://pornhub.com/shorties/", "")
                val normalized = "https://pornhub.com/view_video.php?viewkey=$id"
                return NormalizedUrl(url, normalized, Platform.FACEBOOK, id)
            }
            lower.contains("tiktok.com") -> {
                val resolved = resolveTikTokUrl(lower)
                return NormalizedUrl(lower, resolved.normalized, resolved.platform, resolved.videoId)
            }
            lower.contains("youtube.com") || lower.contains("youtu.be") -> {
                val videoId = extractYouTubeId(lower)
                val normalized = if (lower.contains("youtu.be")) {
                    "https://www.youtube.com/watch?v=$videoId"
                } else {
                    lower
                }
                return NormalizedUrl(url, normalized, Platform.YOUTUBE, videoId)
            }
            lower.contains("fb.watch") || lower.contains("facebook.com") -> {
                val resolved = resolveFacebookUrl(lower)
                return NormalizedUrl(lower, resolved.normalized, resolved.platform, resolved.videoId)
            }
            else -> NormalizedUrl(url, lower, Platform.OTHER, null)
        }
    }

    private fun resolveTikTokUrl(url: String): NormalizedUrl {
        try {
            val request = Request.Builder()
                .url(url)
                .header("User-Agent", "Mozilla/5.0 (Android 13; Mobile; rv:99.0) Gecko/99.0 Firefox/99.0")
                .build()
            val response = httpClient.newCall(request).execute()
            val redirectUrl = response.request().url.toString()
            val videoId = extractTikTokVideoId(redirectUrl)
            val platform = if (redirectUrl.contains("vm.tiktok.com") || redirectUrl.contains("vt.tiktok.com")) {
                Platform.TIKTOK
            } else {
                Platform.OTHER
            }
            return NormalizedUrl(url, redirectUrl, platform, videoId)
        } catch (e: Exception) {
            return NormalizedUrl(url, url, Platform.OTHER, null)
        }
    }

    private fun resolveFacebookUrl(url: String): NormalizedUrl {
        try {
            val request = Request.Builder()
                .url(url)
                .header("User-Agent", "Mozilla/5.0 (Android 13; Mobile; rv:99.0) Gecko/99.0 Firefox/99.0")
                .build()
            val response = httpClient.newCall(request).execute()
            val redirectUrl = response.request().url.toString()
            val videoId = extractFacebookVideoId(redirectUrl)
            return NormalizedUrl(url, redirectUrl, Platform.FACEBOOK, videoId)
        } catch (e: Exception) {
            return NormalizedUrl(url, url, Platform.OTHER, null)
        }
    }

    private fun extractTikTokVideoId(url: String): String? {
        val pattern = """[?&]viewkey=([a-zA-Z0-9]+)"""
        return url.matchRegex(pattern)?.getOrNull(1)
    }

    private fun extractYouTubeId(url: String): String? {
        val patterns = """
            [?&]v=([a-zA-Z0-9_-]{11})
            youtu.be/([a-zA-Z0-9_-]{11})
        """.trimIndent()
        return url.matchRegex(Regex(patterns)).getOrNull(1)
    }

    private fun extractFacebookVideoId(url: String): String? {
        val pattern = """[?&]v=([a-zA-Z0-9]+)"""
        return url.matchRegex(Regex(pattern))?.getOrNull(1)
    }
}
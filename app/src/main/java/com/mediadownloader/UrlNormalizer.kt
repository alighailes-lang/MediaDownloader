package com.mediadownloader

import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.Locale
import java.util.concurrent.TimeUnit

enum class Platform {
    TIKTOK,
    YOUTUBE,
    FACEBOOK,
    OTHER
}

object UrlNormalizer {
    private const val MOBILE_USER_AGENT =
        "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/128.0.0.0 Mobile Safari/537.36"

    private val urlRegex = Regex("""(?i)\bhttps?://[^\s<>"']+""")
    private val shortiesRegex = Regex("""(?i)https?://(?:www\.)?pornhub\.com/shorties/([A-Za-z0-9]+)""")

    private val client: OkHttpClient = OkHttpClient.Builder()
        .followRedirects(true)
        .followSslRedirects(true)
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .build()

    fun extractUrls(text: String): List<String> {
        return urlRegex.findAll(text)
            .map { normalizeScheme(it.value.trimEnd('.', ',', ')', ']')) }
            .distinct()
            .toList()
    }

    fun normalizeScheme(url: String): String {
        return when {
            url.startsWith("https://", ignoreCase = true) -> "https://" + url.substring(8)
            url.startsWith("http://", ignoreCase = true) -> "http://" + url.substring(7)
            else -> url
        }
    }

    fun normalize(rawUrl: String): String {
        var url = normalizeScheme(rawUrl.trim())
        val shortiesMatch = shortiesRegex.find(url)
        if (shortiesMatch != null) {
            val id = shortiesMatch.groupValues[1]
            url = "https://www.pornhub.com/view_video.php?viewkey=$id"
        }
        val lower = url.lowercase(Locale.US)
        if (lower.contains("vt.tiktok.com") || lower.contains("vm.tiktok.com") || lower.contains("fb.watch")) {
            url = resolveRedirect(url)
        }
        return url
    }

    fun resolveRedirect(url: String): String {
        val headResult = try {
            val request = Request.Builder()
                .url(url)
                .header("User-Agent", MOBILE_USER_AGENT)
                .head()
                .build()
            client.newCall(request).execute().use { response ->
                if (response.isSuccessful) response.request.url.toString() else null
            }
        } catch (_: Exception) {
            null
        }
        if (headResult != null) return headResult

        return try {
            val getRequest = Request.Builder()
                .url(url)
                .header("User-Agent", MOBILE_USER_AGENT)
                .get()
                .build()
            client.newCall(getRequest).execute().use { response ->
                response.request.url.toString()
            }
        } catch (_: Exception) {
            url
        }
    }

    fun detectPlatform(url: String): Platform {
        val lower = url.lowercase(Locale.US)
        return when {
            lower.contains("tiktok.com") -> Platform.TIKTOK
            lower.contains("youtube.com") || lower.contains("youtu.be") -> Platform.YOUTUBE
            lower.contains("facebook.com") || lower.contains("fb.watch") || lower.contains("fb.com") -> Platform.FACEBOOK
            else -> Platform.OTHER
        }
    }
}


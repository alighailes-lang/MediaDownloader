package com.mediadownloader

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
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
        val url = normalizeScheme(rawUrl.trim())
        val lower = url.lowercase(Locale.US)
        return if (lower.contains("vt.tiktok.com") || lower.contains("vm.tiktok.com") || lower.contains("fb.watch")) {
            resolveRedirect(url)
        } else {
            url
        }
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
        val trimmed = url.trim()
        val candidate = if (trimmed.contains("://")) trimmed else "https://$trimmed"
        val host = candidate.toHttpUrlOrNull()?.host?.lowercase(Locale.US) ?: return Platform.OTHER
        return when {
            hostMatches(host, "tiktok.com") -> Platform.TIKTOK
            hostMatches(host, "youtube.com") || hostMatches(host, "youtu.be") -> Platform.YOUTUBE
            hostMatches(host, "facebook.com") || hostMatches(host, "fb.watch") ||
                hostMatches(host, "fb.com") -> Platform.FACEBOOK
            else -> Platform.OTHER
        }
    }

    private fun hostMatches(host: String, domain: String): Boolean {
        return host == domain || host.endsWith(".$domain")
    }
}


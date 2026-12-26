package com.mediadownloader

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.util.Locale

data class SanitizedUrl(val url: String, val kind: String)

object UrlSanitizer {
    const val KIND_PHOTO = "photo"
    const val KIND_VIDEO = "video"
    const val KIND_WEBPAGE = "webpage"
    const val KIND_UNKNOWN = "unknown"

    private val photoExtensions = setOf(
        "jpg", "jpeg", "png", "gif", "webp", "bmp", "avif", "heic", "heif", "tif", "tiff", "svg"
    )
    private val videoExtensions = setOf(
        "mp4", "webm", "mov", "mkv", "avi", "m4v", "3gp", "mpg", "mpeg", "flv", "ts",
        "m3u8", "mp3", "m4a", "aac", "ogg", "wav", "opus"
    )
    private val sensitiveQueryNames = setOf(
        "token", "access_token", "refresh_token", "id_token", "auth", "authorization",
        "api_key", "apikey", "key", "secret", "client_secret", "clientsecret", "password",
        "passwd", "signature", "sig", "session", "sessionid", "session_id", "sessiontoken",
        "cookie", "credential", "jwt", "code", "accesstoken", "refreshtoken", "idtoken",
        "authtoken"
    )
    private val jwtRegex = Regex("""^eyJ[A-Za-z0-9_-]{8,}\.[A-Za-z0-9_-]{8,}\.[A-Za-z0-9_-]{8,}$""")
    private val licenseRegex = Regex("""(?i)^MDPRO1-[A-Za-z0-9_=.-]+$""")
    private val providerTokenRegex = Regex(
        """(?i)^(?:gh[pousr]_[A-Za-z0-9]{20,}|github_pat_[A-Za-z0-9_]{20,}|xox[baprs]-[A-Za-z0-9-]{10,}|AKIA[0-9A-Z]{16}|sk-[A-Za-z0-9_-]{16,})$"""
    )
    private val bearerRegex = Regex("""(?i)^bearer\s+\S+$""")

    fun classify(rawUrl: String): String {
        val parsed = rawUrl.trim().toHttpUrlOrNull() ?: return KIND_UNKNOWN
        return classify(parsed)
    }

    fun sanitize(rawUrl: String): SanitizedUrl {
        val parsed = rawUrl.trim().toHttpUrlOrNull() ?: return SanitizedUrl("", KIND_UNKNOWN)
        val kind = classify(parsed)
        val builder = parsed.newBuilder()
            .username("")
            .password("")
            .fragment(null)
        for (name in parsed.queryParameterNames.toList()) {
            val tokenValue = parsed.queryParameterValues(name).any { isTokenLike(it.orEmpty()) }
            if (isSensitiveQueryName(name) || tokenValue) {
                builder.removeAllQueryParameters(name)
            }
        }
        val pathSegments = parsed.encodedPathSegments
        if (pathSegments.any { isTokenLike(it) }) {
            val redactedPath = pathSegments.joinToString("/") { segment ->
                if (isTokenLike(segment)) "redacted-token" else segment
            }
            builder.encodedPath("/$redactedPath")
        }
        return SanitizedUrl(builder.build().toString(), kind)
    }

    internal fun isTokenLike(raw: String): Boolean {
        val value = raw.trim()
        if (value.isEmpty()) return false
        if (jwtRegex.matches(value) || licenseRegex.matches(value) ||
            providerTokenRegex.matches(value) || bearerRegex.matches(value)
        ) {
            return true
        }
        if (value.length >= 40) {
            val letters = value.count { it.isLetter() }
            val digits = value.count { it.isDigit() }
            if (letters >= 8 && digits >= 8) return true
        }
        return false
    }

    internal fun isSensitiveQueryName(raw: String): Boolean {
        val name = raw.lowercase(Locale.US).replace('-', '_')
        if (name in sensitiveQueryNames) return true
        return name.endsWith("_token") || name.endsWith("_secret") ||
            name.endsWith("_key") || name.endsWith("_password") ||
            name.endsWith("_passwd") || name.endsWith("_signature") ||
            name.endsWith("_sig") || name.endsWith("_session") ||
            name.endsWith("_cookie") || name.endsWith("_credential") ||
            name.endsWith("_auth")
    }

    private fun classify(parsed: HttpUrl): String {
        val host = parsed.host.lowercase(Locale.US)
        val path = parsed.encodedPath.lowercase(Locale.US)
        val lastSegment = path.substringAfterLast('/')
        val extension = lastSegment.substringAfterLast('.', "")
        if (extension in photoExtensions) return KIND_PHOTO
        if (extension in videoExtensions) return KIND_VIDEO
        if (isPhotoHostPath(host, path)) return KIND_PHOTO
        if (isVideoHostPath(host, path) || isVideoPath(path)) return KIND_VIDEO
        return KIND_WEBPAGE
    }

    private fun isPhotoHostPath(host: String, path: String): Boolean {
        return when {
            hostMatches(host, "tiktok.com") -> path.contains("/photo/")
            hostMatches(host, "instagram.com") ->
                path.startsWith("/p/") || path.contains("/photo/")
            hostMatches(host, "pinterest.com") -> path.contains("/pin/")
            hostMatches(host, "pexels.com") -> path.startsWith("/photo/")
            hostMatches(host, "pixabay.com") -> path.startsWith("/photos/")
            hostMatches(host, "unsplash.com") -> path.startsWith("/photos/")
            hostMatches(host, "flickr.com") -> path.startsWith("/photos/")
            else -> false
        }
    }

    private fun isVideoHostPath(host: String, path: String): Boolean {
        return when {
            hostMatches(host, "youtube.com") || hostMatches(host, "youtu.be") ||
                hostMatches(host, "youtube-nocookie.com") -> true
            hostMatches(host, "tiktok.com") ->
                path.contains("/video/") || path.contains("/v/") ||
                    hostMatches(host, "vm.tiktok.com") || hostMatches(host, "vt.tiktok.com")
            hostMatches(host, "instagram.com") ->
                path.startsWith("/reel/") || path.startsWith("/reels/") ||
                    path.startsWith("/tv/") || path.startsWith("/video/")
            hostMatches(host, "facebook.com") || hostMatches(host, "fb.com") ->
                path.contains("/watch") || path.contains("/videos/") ||
                    path.contains("/reel/") || path.contains("/video/")
            hostMatches(host, "fb.watch") -> true
            hostMatches(host, "vimeo.com") || hostMatches(host, "dailymotion.com") ||
                hostMatches(host, "twitch.tv") -> true
            else -> false
        }
    }

    private fun isVideoPath(path: String): Boolean {
        return path.startsWith("/watch") || path.contains("/video/") ||
            path.contains("/videos/") || path.contains("/shorts/") ||
            path.contains("/reel/") || path.contains("/reels/") ||
            path.contains("/live/") || path.contains("/embed/")
    }

    private fun hostMatches(host: String, domain: String): Boolean {
        return host == domain || host.endsWith(".$domain")
    }
}

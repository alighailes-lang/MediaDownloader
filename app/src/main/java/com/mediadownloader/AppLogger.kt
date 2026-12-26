package com.mediadownloader

import java.io.File
import java.net.URI
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object LogSanitizer {
    private val urlRegex = Regex("""(?i)https?://[^\s<>"']+""")
    private val jsonHeaderRegex = Regex(
        """(?i)("(?:cookie|set-cookie|authorization|proxy-authorization|x-api-key|x-auth-token|x-access-token)"\s*:\s*")([^"]*)(")"""
    )
    private val headerRegex = Regex(
        """(?i)\b(cookie|set-cookie|authorization|proxy-authorization|x-api-key|x-auth-token|x-access-token)\s*[:=]\s*[^\r\n]+"""
    )
    private val cookieOptionRegex = Regex("""(?i)(--cookies(?:-from-browser)?(?:\s+|=))\S+""")
    private val jsonSecretRegex = Regex(
        """(?i)("(?:access[_-]?token|refresh[_-]?token|id[_-]?token|session(?:[_-]?(?:id|token))?|token|api[_-]?key|secret[_-]?key|private[_-]?key|client[_-]?secret|password|passwd|secret|signature|sig|auth(?:[_-]?token)?)"\s*:\s*")([^"]*)(")"""
    )
    private val keyValueSecretRegex = Regex(
        """(?i)\b(access[_-]?token|refresh[_-]?token|id[_-]?token|session(?:[_-]?(?:id|token))?|token|api[_-]?key|secret[_-]?key|private[_-]?key|client[_-]?secret|password|passwd|secret|signature|sig|auth(?:[_-]?token)?)(\s*[:=]\s*)([^&\s,;"']+)"""
    )
    private val authSchemeRegex = Regex("""(?i)\b(Bearer|Basic)\s+[A-Za-z0-9._~+/=-]+""")
    private val jwtRegex = Regex("""\beyJ[A-Za-z0-9_-]{8,}\.[A-Za-z0-9_-]{8,}\.[A-Za-z0-9_-]{8,}\b""")
    private val providerTokenRegex = Regex(
        """(?i)\b(?:gh[pousr]_[A-Za-z0-9]{20,}|github_pat_[A-Za-z0-9_]{20,}|xox[baprs]-[A-Za-z0-9-]{10,}|AKIA[0-9A-Z]{16}|sk-[A-Za-z0-9_-]{16,})\b"""
    )
    private val licenseKeyRegex = Regex("""(?i)MDPRO1-[A-Za-z0-9_=-]+(?:\.[A-Za-z0-9_=-]+)*""")
    private val licenseFieldRegex = Regex(
        """(?i)("license(?:_key|Key)?"\s*:\s*")([^"]*)(")"""
    )
    private val licenseValueRegex = Regex(
        """(?i)\b(license(?:_key|Key)?)\s*[:=]\s*[^\s,;"']+"""
    )

    fun sanitize(message: String, includeUrls: Boolean = false): String {
        var out = message
        out = licenseKeyRegex.replace(out, "[redacted-license]")
        out = licenseFieldRegex.replace(out, "$1[redacted]$3")
        out = licenseValueRegex.replace(out, "$1=[redacted]")
        out = jsonHeaderRegex.replace(out, "$1[redacted]$3")
        out = headerRegex.replace(out, "$1: [redacted]")
        out = cookieOptionRegex.replace(out, "$1[redacted]")
        out = jsonSecretRegex.replace(out, "$1[redacted]$3")
        out = keyValueSecretRegex.replace(out, "$1$2[redacted]")
        out = authSchemeRegex.replace(out, "$1 [redacted]")
        out = jwtRegex.replace(out, "[redacted-token]")
        out = providerTokenRegex.replace(out, "[redacted-token]")
        out = if (includeUrls) {
            urlRegex.replace(out) { match -> sanitizeUrl(match.value) }
        } else {
            urlRegex.replace(out, "[redacted-url]")
        }
        return out
    }

    fun sanitizeUrl(rawUrl: String): String {
        val trimmed = rawUrl.trim().trimEnd('.', ',', ')', ']', ';')
        if (trimmed.isEmpty()) return "[redacted-url]"
        return try {
            val uri = URI(trimmed)
            val scheme = uri.scheme?.lowercase(Locale.US) ?: return "[redacted-url]"
            if (scheme != "http" && scheme != "https") return "[redacted-url]"
            val host = uri.host?.takeIf { it.isNotBlank() } ?: return "[redacted-url]"
            val port = if (uri.port >= 0) ":${uri.port}" else ""
            val path = uri.rawPath.orEmpty()
            "$scheme://$host$port$path"
        } catch (_: Exception) {
            "[redacted-url]"
        }
    }
}

object AppLogger {
    private const val MAX_MEMORY_LOGS = 200
    private const val MAX_LOG_BYTES = 256L * 1024L

    private var logFile: File? = null
    private val memoryLogs = mutableListOf<String>()
    private val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)

    @Synchronized
    fun init(filesDir: File) {
        val file = File(filesDir, "errors.log")
        logFile = file
        val sanitizedMemory = memoryLogs.map { LogSanitizer.sanitize(it, includeUrls = true) }
        memoryLogs.clear()
        memoryLogs.addAll(sanitizedMemory.takeLast(MAX_MEMORY_LOGS))
        try {
            if (file.exists()) {
                val raw = file.readText(Charsets.UTF_8)
                val cleaned = raw.lines()
                    .filter { it.isNotBlank() }
                    .map { LogSanitizer.sanitize(it, includeUrls = true) }
                    .joinToString("\n")
                    .let { if (it.isEmpty()) "" else "$it\n" }
                if (cleaned != raw) file.writeText(cleaned, Charsets.UTF_8)
                trimLogFileIfNeeded(file)
            }
        } catch (_: Exception) {
        }
    }

    @Synchronized
    fun log(message: String) {
        val sanitized = LogSanitizer.sanitize(message, includeUrls = true)
        val entry = "[${fmt.format(Date())}] $sanitized"
        memoryLogs.add(entry)
        if (memoryLogs.size > MAX_MEMORY_LOGS) {
            memoryLogs.removeAt(0)
        }
        try {
            logFile?.let { file ->
                trimLogFileIfNeeded(file)
                file.appendText("$entry\n", Charsets.UTF_8)
            }
        } catch (_: Exception) {
        }
    }

    fun reportError(message: String, throwable: Throwable? = null, targetUrl: String = "") {
        val detail = buildString {
            append(message)
            val reason = throwable?.message
            if (!reason.isNullOrBlank() && reason != message) {
                append(": ")
                append(reason)
            }
        }
        log(detail)
        CrashAndErrorReporter.captureError(
            message = message,
            throwable = throwable,
            targetUrl = targetUrl,
            source = "AppLogger"
        )
    }

    private fun trimLogFileIfNeeded(file: File) {
        if (!file.exists() || file.length() <= MAX_LOG_BYTES) return
        val bytes = file.readBytes()
        val keepBytes = (MAX_LOG_BYTES / 2).toInt()
        var start = (bytes.size - keepBytes).coerceAtLeast(0)
        while (start < bytes.size && bytes[start] != '\n'.code.toByte()) start++
        if (start < bytes.size) start++
        file.writeBytes(bytes.copyOfRange(start, bytes.size))
    }

    @Synchronized
    fun getLastErrors(limit: Int = 5): List<String> {
        val fileLines = try {
            logFile?.takeIf { it.exists() }?.readLines(Charsets.UTF_8)
                ?.filter { it.isNotBlank() }
                .orEmpty()
        } catch (_: Exception) {
            emptyList()
        }
        val source = if (fileLines.isNotEmpty()) fileLines else memoryLogs
        return source.takeLast(limit.coerceAtLeast(0))
            .map { LogSanitizer.sanitize(it, includeUrls = true) }
            .reversed()
    }

    @Synchronized
    fun clear() {
        memoryLogs.clear()
        try {
            logFile?.writeText("", Charsets.UTF_8)
        } catch (_: Exception) {
        }
    }
}

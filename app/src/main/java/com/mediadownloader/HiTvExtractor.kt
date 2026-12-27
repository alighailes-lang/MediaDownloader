package com.mediadownloader

import android.content.Context
import java.util.concurrent.TimeUnit
import java.util.regex.Pattern
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

/**
 * Result of resolving a HiTV / Loklok share URL into a direct playable stream.
 *
 * @param streamUrl direct media URL (.m3u8 or .mp4) ready for yt-dlp / FFmpeg
 * @param title human-readable title extracted from the page
 * @param headers extra HTTP headers (User-Agent, Referer, etc.) required by the stream
 * @param availableQualities sorted list of available resolution heights (e.g. [480, 720, 1080])
 *                           parsed from the HLS master playlist or API quality fields
 */
data class HiTvData(
    val streamUrl: String,
    val title: String,
    val headers: Map<String, String>,
    val availableQualities: List<Int> = emptyList()
)

/**
 * Resolves HiTV / Loklok share URLs (api.huiminqu.com, h5.loklok.site/shareDrama)
 * into direct media stream URLs with the required HTTP headers so yt-dlp / FFmpeg
 * can preview or download them.
 *
 * Resolution chain:
 *   1. GET https://api.huiminqu.com/cms/web/share/detail?... → HTML page containing
 *      an <iframe src="https://h5.loklok.site/shareDrama/...">
 *   2. Extract the iframe src and fetch the Loklok player page
 *   3. Scan the player HTML for a direct .m3u8 / .mp4 stream URL
 *   4. Return [HiTvData] with the stream URL, title, and required headers
 *
 * Fails cleanly with [IllegalStateException] when the stream is DRM-protected,
 * expired, rate-limited, or requires app-only tokens.
 */
object HiTvExtractor {

    private const val USER_AGENT =
        "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/128.0.0.0 Mobile Safari/537.36"

    private val client = OkHttpClient.Builder()
        .followRedirects(true)
        .followSslRedirects(true)
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .build()

    /** True if [url] is a HiTV / Loklok share URL this extractor can resolve. */
    fun isHiTvUrl(url: String): Boolean {
        val lower = url.lowercase()
        return lower.contains("api.huiminqu.com") ||
            lower.contains("huiminqu.com") ||
            lower.contains("loklok.site/shareDrama") ||
            (lower.contains("loklok.site") && lower.contains("share"))
    }

    /**
     * Resolves a HiTV share URL into [HiTvData].
     *
     * @throws IllegalStateException with a clear user-facing message if the URL is
     *         not a HiTV URL, the stream is unavailable, DRM-protected, expired,
     *         rate-limited, or requires app-only tokens.
     */
    @Synchronized
    fun resolve(context: Context, url: String): HiTvData {
        val trimmed = url.trim()
        if (!isHiTvUrl(trimmed)) {
            throw IllegalStateException("Not a HiTV share URL: $trimmed")
        }

        val headers = mapOf(
            "User-Agent" to USER_AGENT,
            "Referer" to trimmed
        )

        // Step 1: Fetch the HiTV share page and extract the iframe player URL.
        val iframeUrl =
            extractIframeUrl(trimmed, headers)
                ?: throw IllegalStateException(
                    "HiTV share page did not contain a video player iframe"
                )

        // Step 2: Fetch the Loklok player page HTML.
        val playerHtml =
            fetchText(iframeUrl, headers + ("Referer" to trimmed))
                ?: throw IllegalStateException(
                    "HiTV player page did not load (rate-limited or blocked by server)"
                )

        // Step 3: Extract a direct .m3u8 / .mp4 stream URL from the player HTML.
        val streamUrl =
            extractStreamUrl(playerHtml)
                ?: throw IllegalStateException(
                    "HiTV stream is unavailable (DRM-protected, expired, or requires app-only token)"
                )

        val title = extractTitle(playerHtml).ifBlank { "HiTV Video" }

        // Step 4: If the stream is an HLS master playlist (.m3u8), fetch it and
        // parse variant qualities so the caller can offer resolution selection.
        val availableQualities =
            if (streamUrl.endsWith(".m3u8", ignoreCase = true)) {
                fetchText(streamUrl, headers + ("Referer" to iframeUrl))
                    ?.let { extractQualitiesFromMasterPlaylist(it) }
                    .orEmpty()
            } else {
                emptyList()
            }

        return HiTvData(
            streamUrl = streamUrl,
            title = title,
            headers = headers + ("Referer" to iframeUrl),
            availableQualities = availableQualities
        )
    }

    // ---------------------------------------------------------------------------
    // Internal helpers (testable without network access)
    // ---------------------------------------------------------------------------

    internal fun extractIframeUrlFromHtml(html: String): String? {
        val regex = Regex("""<iframe[^>]+src=["']([^"']+)["']""", Pattern.CASE_INSENSITIVE)
        return regex.find(html)?.groupValues?.get(1)?.trim()
    }

    internal fun extractStreamUrlFromHtml(html: String): String? {
        val regex = Regex(
            """https?://[^"'<>\\s]+\.(?:m3u8|mp4)(?:\?[^"'<>\\s]*)?""",
            Pattern.CASE_INSENSITIVE
        )
        return regex.find(html)?.value
    }

    internal fun extractTitleFromHtml(html: String): String {
        val regex = Regex("""<title>([^<]+)</title>""", Pattern.CASE_INSENSITIVE)
        return regex.find(html)?.groupValues?.get(1)?.trim().orEmpty()
    }

    /**
     * Parses an HLS master playlist and extracts available resolution heights
     * from `#EXT-X-STREAM-INF:RESOLUTION=WxH` lines.
     *
     * Returns heights sorted in descending order (e.g. [1080, 720, 480]).
     */
    internal fun extractQualitiesFromMasterPlaylist(m3u8Content: String): List<Int> {
        val heights = mutableSetOf<Int>()
        val resolutionRegex = Regex("""RESOLUTION=(\d+)x(\d+)""")
        for (match in resolutionRegex.findAll(m3u8Content)) {
            val height = match.groupValues[1].toIntOrNull()
            if (height != null && height > 0) {
                heights.add(height)
            }
        }
        return heights.sortedDescending()
    }

    private fun extractIframeUrl(shareUrl: String, headers: Map<String, String>): String? {
        val html = fetchText(shareUrl, headers) ?: return null
        return extractIframeUrlFromHtml(html)
    }

    private fun extractStreamUrl(html: String): String? {
        return extractStreamUrlFromHtml(html)
    }

    private fun extractTitle(html: String): String {
        return extractTitleFromHtml(html)
    }

    private fun fetchText(url: String, headers: Map<String, String>): String? {
        return try {
            val builder = Request.Builder()
                .url(url)
                .header("User-Agent", headers["User-Agent"] ?: USER_AGENT)
                .header("Referer", headers["Referer"] ?: url)
                .header("Accept", "text/html,application/xhtml+xml,application/json;q=0.9,*/*;q=0.8")
                .header("Accept-Language", "en-US,en;q=0.9")
                .get()
            client.newCall(builder.build()).execute().use { response: Response ->
                if (!response.isSuccessful) return null
                response.body?.string()
            }
        } catch (_: Exception) {
            null
        }
    }
}

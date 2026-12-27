package com.mediadownloader

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HiTvExtractorTest {

    private val shareUrl =
        "https://api.huiminqu.com/cms/web/share/detail?id=131352&category=0&episodeId=1660252&language=en&clientType=android_hitv0905"

    private val loklokShareUrl =
        "https://h5.loklok.site/shareDrama/131352?category=0&episodeId=1660252&lang=en&countryCode=DZ&clientType=android_hitv0905"

    private val htmlWithIframe = """
        <!DOCTYPE html>
        <html lang="en">
        <head><title>Spider-Man: Brand New Day</title></head>
        <body>
          <iframe src="https://h5.loklok.site/shareDrama/131352?category=0&episodeId=1660252&lang=en" style="width: 100vw; height: 100%" frameborder="0"></iframe>
        </body>
        </html>
        """.trimIndent()

    private val htmlWithStream = """
        <!DOCTYPE html>
        <html>
        <head><title>Test Video</title></head>
        <body>
          <script>
            var streamUrl = "https://cdn.example.com/video/abc123.m3u8?token=xyz";
          </script>
        </body>
        </html>
        """.trimIndent()

    // ---------------------------------------------------------------------------
    // isHiTvUrl
    // ---------------------------------------------------------------------------

    @Test
    fun isHiTvUrlRecognizesHuiminquApi() {
        assertTrue(HiTvExtractor.isHiTvUrl(shareUrl))
    }

    @Test
    fun isHiTvUrlRecognizesLoklokShareDrama() {
        assertTrue(HiTvExtractor.isHiTvUrl(loklokShareUrl))
    }

    @Test
    fun isHiTvUrlRejectsNonHiTvUrls() {
        assertFalse(HiTvExtractor.isHiTvUrl("https://www.youtube.com/watch?v=abc123"))
        assertFalse(HiTvExtractor.isHiTvUrl("https://www.tiktok.com/@user/video/1"))
        assertFalse(HiTvExtractor.isHiTvUrl("https://www.facebook.com/watch?v=1"))
        assertFalse(HiTvExtractor.isHiTvUrl("https://example.com/page"))
        assertFalse(HiTvExtractor.isHiTvUrl(""))
        assertFalse(HiTvExtractor.isHiTvUrl("not a url"))
    }

    // ---------------------------------------------------------------------------
    // extractIframeUrlFromHtml
    // ---------------------------------------------------------------------------

    @Test
    fun extractIframeUrlFromHtmlFindsIframeSrc() {
        val result = HiTvExtractor.extractIframeUrlFromHtml(htmlWithIframe)
        assertNotNull(result)
        assertEquals("https://h5.loklok.site/shareDrama/131352?category=0&episodeId=1660252&lang=en", result)
    }

    @Test
    fun extractIframeUrlFromHtmlReturnsNullWhenNoIframe() {
        val html = "<html><body><p>No iframe here</p></body></html>"
        assertNull(HiTvExtractor.extractIframeUrlFromHtml(html))
    }

    @Test
    fun extractIframeUrlFromHtmlReturnsNullForEmpty() {
        assertNull(HiTvExtractor.extractIframeUrlFromHtml(""))
    }

    // ---------------------------------------------------------------------------
    // extractStreamUrlFromHtml
    // ---------------------------------------------------------------------------

    @Test
    fun extractStreamUrlFromHtmlFindsM3u8() {
        val result = HiTvExtractor.extractStreamUrlFromHtml(htmlWithStream)
        assertNotNull(result)
        assertTrue(result!!.contains(".m3u8"))
        assertTrue(result.contains("cdn.example.com"))
    }

    @Test
    fun extractStreamUrlFromHtmlFindsMp4() {
        val html = """<video src="https://cdn.example.com/video/clip.mp4?token=abc"></video>"""
        val result = HiTvExtractor.extractStreamUrlFromHtml(html)
        assertNotNull(result)
        assertTrue(result!!.contains(".mp4"))
    }

    @Test
    fun extractStreamUrlFromHtmlReturnsNullWhenNoStream() {
        val html = "<html><body><p>No stream URL here</p></body></html>"
        assertNull(HiTvExtractor.extractStreamUrlFromHtml(html))
    }

    // ---------------------------------------------------------------------------
    // extractTitleFromHtml
    // ---------------------------------------------------------------------------

    @Test
    fun extractTitleFromHtmlExtractsTitle() {
        val result = HiTvExtractor.extractTitleFromHtml(htmlWithIframe)
        assertEquals("Spider-Man: Brand New Day", result)
    }

    @Test
    fun extractTitleFromHtmlReturnsEmptyWhenNoTitle() {
        val html = "<html><body><p>No title</p></body></html>"
        assertEquals("", HiTvExtractor.extractTitleFromHtml(html))
    }

    // ---------------------------------------------------------------------------
    // extractQualitiesFromMasterPlaylist
    // ---------------------------------------------------------------------------

    private val hlsMasterPlaylist = """
        #EXTM3U
        #EXT-X-STREAM-INF:BANDWIDTH=1500000,RESOLUTION=1920x1080
        https://cdn.example.com/video/1080.m3u8
        #EXT-X-STREAM-INF:BANDWIDTH=800000,RESOLUTION=1280x720
        https://cdn.example.com/video/720.m3u8
        #EXT-X-STREAM-INF:BANDWIDTH=400000,RESOLUTION=854x480
        https://cdn.example.com/video/480.m3u8
        #EXT-X-STREAM-INF:BANDWIDTH=200000,RESOLUTION=640x360
        https://cdn.example.com/video/360.m3u8
        """.trimIndent()

    @Test
    fun extractQualitiesFromMasterPlaylistExtractsAllResolutions() {
        val result = HiTvExtractor.extractQualitiesFromMasterPlaylist(hlsMasterPlaylist)
        assertEquals(listOf(1080, 720, 480, 360), result)
    }

    @Test
    fun extractQualitiesFromMasterPlaylistReturnsEmptyForNoVariants() {
        val html = "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=1000000\nhttps://cdn.example.com/video.m3u8\n"
        assertEquals(emptyList<Int>(), HiTvExtractor.extractQualitiesFromMasterPlaylist(html))
    }

    @Test
    fun extractQualitiesFromMasterPlaylistReturnsEmptyForInvalid() {
        assertEquals(emptyList<Int>(), HiTvExtractor.extractQualitiesFromMasterPlaylist("not a playlist"))
        assertEquals(emptyList<Int>(), HiTvExtractor.extractQualitiesFromMasterPlaylist(""))
    }

    @Test
    fun extractQualitiesFromMasterPlaylistIgnoresNonResolutionAttributes() {
        val html = """
            #EXTM3U
            #EXT-X-STREAM-INF:BANDWIDTH=1500000,CODECS="avc1.42001E,mp4a.40.2"
            https://cdn.example.com/video.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=800000,RESOLUTION=1280x720
            https://cdn.example.com/video/720.m3u8
            """.trimIndent()
        val result = HiTvExtractor.extractQualitiesFromMasterPlaylist(html)
        assertEquals(listOf(720), result)
    }

    @Test
    fun extractQualitiesFromMasterPlaylistSortsDescending() {
        val html = """
            #EXTM3U
            #EXT-X-STREAM-INF:BANDWIDTH=400000,RESOLUTION=854x480
            https://cdn.example.com/video/480.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=1500000,RESOLUTION=1920x1080
            https://cdn.example.com/video/1080.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=800000,RESOLUTION=1280x720
            https://cdn.example.com/video/720.m3u8
            """.trimIndent()
        val result = HiTvExtractor.extractQualitiesFromMasterPlaylist(html)
        assertEquals(listOf(1080, 720, 480), result)
    }

    @Test
    fun extractQualitiesFromMasterPlaylistHandlesDuplicateResolutions() {
        val html = """
            #EXTM3U
            #EXT-X-STREAM-INF:BANDWIDTH=1500000,RESOLUTION=1920x1080
            https://cdn.example.com/video/1080.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=2000000,RESOLUTION=1920x1080
            https://cdn.example.com/video/1080_alt.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=800000,RESOLUTION=1280x720
            https://cdn.example.com/video/720.m3u8
            """.trimIndent()
        val result = HiTvExtractor.extractQualitiesFromMasterPlaylist(html)
        assertEquals(listOf(1080, 720), result)
    }

    // ---------------------------------------------------------------------------
    // HiTvData.availableQualities
    // ---------------------------------------------------------------------------

    @Test
    fun hitvDataDefaultsAvailableQualitiesToEmpty() {
        val data = HiTvData(
            streamUrl = "https://cdn.example.com/video.m3u8",
            title = "Test",
            headers = mapOf("User-Agent" to "test")
        )
        assertEquals(emptyList<Int>(), data.availableQualities)
    }

    @Test
    fun hitvDataStoresAvailableQualities() {
        val data = HiTvData(
            streamUrl = "https://cdn.example.com/video.m3u8",
            title = "Test",
            headers = mapOf("User-Agent" to "test"),
            availableQualities = listOf(1080, 720, 480)
        )
        assertEquals(listOf(1080, 720, 480), data.availableQualities)
    }
}

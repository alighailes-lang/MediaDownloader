package com.mediadownloader

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.Calendar
import java.util.Locale

enum class Feature(val title: String, val description: String) {
    HD_QUALITY("HD quality", "Download above 720p, including the best available quality."),
    BATCH_QUEUE("Batch queue", "Queue multiple links or playlists."),
    TRIM("Trim", "Download only a selected part of a video."),
    SPLIT("Split video", "Split long videos into shareable parts."),
    COMPRESS("Compress", "Create smaller compressed videos."),
    AUDIO_EXTRACT("Audio extraction", "Save audio as MP3 or M4A."),
    SUBTITLES("Subtitles", "Download subtitles for supported videos."),
    WEBPAGE_CRAWL("Website crawl", "Archive linked pages from a website."),
    COOKIES("Cookies", "Use cookies for private or restricted content."),
    CONCURRENT_DOWNLOADS("Concurrent downloads", "Run up to three downloads at once.")
}

data class GateResult(
    val allowed: Boolean,
    val feature: Feature? = null,
    val message: String = ""
) {
    companion object {
        val ALLOWED = GateResult(true)
    }
}

data class BillingResult(
    val success: Boolean,
    val message: String
)

interface BillingProvider {
    suspend fun purchasePro(context: Context): BillingResult
    suspend fun restorePro(context: Context): BillingResult
}

object StubBillingProvider : BillingProvider {
    override suspend fun purchasePro(context: Context): BillingResult {
        return BillingResult(
            false,
            "Purchases are not available yet. Pro features remain locked in this build."
        )
    }

    override suspend fun restorePro(context: Context): BillingResult {
        return BillingResult(false, "No purchase provider is connected in this build.")
    }
}

object ProManager {
    const val FREE_DAILY_LIMIT = 5

    private const val PREFS = "pro_manager"
    private const val KEY_IS_PRO = "is_pro"
    private const val KEY_DAY = "daily_day"
    private const val KEY_COUNT = "daily_count"

    private var prefs: SharedPreferences? = null

    private val _isPro = MutableStateFlow(false)
    val isPro: StateFlow<Boolean> = _isPro.asStateFlow()
    val licenseState: StateFlow<LicenseState> = LicenseManager.state

    private val _downloadsToday = MutableStateFlow(0)
    val downloadsToday: StateFlow<Int> = _downloadsToday.asStateFlow()

    @Volatile
    var billingProvider: BillingProvider = StubBillingProvider

    @Synchronized
    fun initialize(context: Context) {
        val store = preferences(context)
        val license = LicenseManager.initialize(context)
        val debugOverride = BuildConfig.DEBUG && store.getBoolean(KEY_IS_PRO, false)
        _isPro.value = license.isPro || debugOverride
        refreshDailyLocked(store)
        TelemetryClient.pingIfDue(context, license)
    }

    @Synchronized
    fun refreshLicense(context: Context) {
        val store = preferences(context)
        val license = LicenseManager.refresh(context)
        val debugOverride = BuildConfig.DEBUG && store.getBoolean(KEY_IS_PRO, false)
        _isPro.value = license.isPro || debugOverride
        TelemetryClient.pingIfDue(context, license)
    }

    @Synchronized
    fun activateLicense(context: Context, rawKey: String): LicenseActivationResult {
        val result = LicenseManager.activate(context, rawKey)
        if (result.success) {
            _isPro.value = true
            TelemetryClient.pingIfDue(context, LicenseManager.state.value)
        }
        return result
    }

    @Synchronized
    internal fun onLicenseRevoked() {
        val store = prefs ?: return
        val debugOverride = BuildConfig.DEBUG && store.getBoolean(KEY_IS_PRO, false)
        _isPro.value = debugOverride
    }

    @Synchronized
    fun clearLicense(context: Context) {
        LicenseManager.clear(context)
        preferences(context).edit().remove(KEY_IS_PRO).apply()
        _isPro.value = false
    }

    @Synchronized
    fun setPro(context: Context, enabled: Boolean) {
        val store = preferences(context)
        store.edit().putBoolean(KEY_IS_PRO, enabled).apply()
        _isPro.value = enabled || LicenseManager.state.value.isPro
    }

    @Synchronized
    fun recordSuccessfulDownload(context: Context) {
        if (_isPro.value) return
        val store = preferences(context)
        refreshDailyLocked(store)
        val next = _downloadsToday.value + 1
        store.edit().putInt(KEY_COUNT, next).apply()
        _downloadsToday.value = next
    }

    @Synchronized
    fun checkRequest(
        context: Context,
        request: DownloadRequest,
        settings: AppSettings
    ): GateResult {
        initialize(context)
        if (_isPro.value) return GateResult.ALLOWED

        if (settings.concurrentDownloads > 1 && request.urls.size > 1) {
            return blocked(Feature.CONCURRENT_DOWNLOADS)
        }
        if (request.urls.size > 1) return blocked(Feature.BATCH_QUEUE)
        if (request.allowPlaylist) return blocked(Feature.BATCH_QUEUE)
        featureForQuality(request.quality)?.let { return blocked(it) }
        if (!request.trimStart.isNullOrBlank() || !request.trimEnd.isNullOrBlank()) {
            return blocked(Feature.TRIM)
        }
        if (request.compress) return blocked(Feature.COMPRESS)
        featureForMode(request.mode)?.let { return blocked(it) }
        if (settings.downloadSubtitles) return blocked(Feature.SUBTITLES)
        if (CookiesManager.isEnabled(context) && !isWebPageMode(request.mode)) {
            return blocked(Feature.COOKIES)
        }
        if (_downloadsToday.value >= FREE_DAILY_LIMIT) {
            return GateResult(
                false,
                null,
                "Free plan limit reached: $FREE_DAILY_LIMIT successful downloads per day. " +
                    "Upgrade to Pro for unlimited downloads."
            )
        }
        return GateResult.ALLOWED
    }

    private fun isWebPageMode(mode: DownloadMode): Boolean {
        return mode == DownloadMode.WEBPAGE_COMPLETE ||
            mode == DownloadMode.WEBPAGE_HTML ||
            mode == DownloadMode.WEBPAGE_CRAWL
    }

    fun featureForMode(mode: DownloadMode): Feature? {
        return when (mode) {
            DownloadMode.TIKTOK_SPLIT,
            DownloadMode.VIDEO_SPLIT -> Feature.SPLIT
            DownloadMode.YOUTUBE_MP3,
            DownloadMode.YOUTUBE_M4A,
            DownloadMode.AUDIO_MP3,
            DownloadMode.AUDIO_M4A -> Feature.AUDIO_EXTRACT
            DownloadMode.WEBPAGE_CRAWL -> Feature.WEBPAGE_CRAWL
            else -> null
        }
    }

    fun featureForQuality(quality: String): Feature? {
        val normalized = quality.trim().lowercase(Locale.US)
        val height = normalized.removeSuffix("p").toIntOrNull()
        return if (normalized == "best" || (height != null && height > 720)) {
            Feature.HD_QUALITY
        } else {
            null
        }
    }

    suspend fun purchasePro(context: Context): BillingResult {
        val result = billingProvider.purchasePro(context)
        if (result.success) setPro(context, true)
        return result
    }

    suspend fun restorePro(context: Context): BillingResult {
        val result = billingProvider.restorePro(context)
        if (result.success) setPro(context, true)
        return result
    }

    private fun blocked(feature: Feature): GateResult {
        return GateResult(
            false,
            feature,
            "${feature.title} is a Pro feature. Upgrade to Pro to continue."
        )
    }

    private fun preferences(context: Context): SharedPreferences {
        prefs?.let { return it }
        val store = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        prefs = store
        return store
    }

    private fun refreshDailyLocked(store: SharedPreferences) {
        val today = todayKey()
        val storedDay = store.getString(KEY_DAY, "")
        if (storedDay != today) {
            store.edit()
                .putString(KEY_DAY, today)
                .putInt(KEY_COUNT, 0)
                .apply()
            _downloadsToday.value = 0
        } else {
            _downloadsToday.value = store.getInt(KEY_COUNT, 0).coerceAtLeast(0)
        }
    }

    private fun todayKey(): String {
        val calendar = Calendar.getInstance()
        return String.format(
            Locale.US,
            "%04d-%02d-%02d",
            calendar.get(Calendar.YEAR),
            calendar.get(Calendar.MONTH) + 1,
            calendar.get(Calendar.DAY_OF_MONTH)
        )
    }
}

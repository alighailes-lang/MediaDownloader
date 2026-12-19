package com.mediadownloader

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID

data class DownloadUiState(
    val isRunning: Boolean = false,
    val progress: Float = 0f,
    val statusText: String = "Ready",
    val activeIndex: Int = 0,
    val totalCount: Int = 0,
    val errors: List<String> = emptyList(),
    val history: List<HistoryEntry> = emptyList()
)

data class DownloadRequest(
    val urls: List<String>,
    val mode: DownloadMode,
    val quality: String = "Best",
    val allowPlaylist: Boolean = false,
    val trimStart: String? = null,
    val trimEnd: String? = null,
    val compress: Boolean = false,
    val duplicatePolicy: DuplicatePolicy = DuplicatePolicy.RENAME,
    val crawlDepth: Int = 1,
    val crawlMaxPages: Int = 30
)

object DownloadState {
    private val _state = MutableStateFlow(DownloadUiState())
    val state: StateFlow<DownloadUiState> = _state.asStateFlow()

    fun update(transform: (DownloadUiState) -> DownloadUiState) {
        _state.update(transform)
    }

    fun setStatus(text: String) {
        update { it.copy(statusText = text) }
    }

    fun setErrors(errors: List<String>) {
        update { it.copy(errors = errors) }
    }

    fun setHistory(history: List<HistoryEntry>) {
        update { it.copy(history = history) }
    }
}

class DownloadService : Service() {
    private var serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var activeJob: Job? = null
    private var activeProcessId: String? = null
    private var lastNotifiedPercent = -1
    private var lastNotifiedAt = 0L

    override fun onCreate() {
        super.onCreate()
        createChannel()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                val request = parseRequest(intent)
                if (request == null || request.urls.isEmpty()) {
                    DownloadState.update { it.copy(isRunning = false) }
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                    return START_NOT_STICKY
                }
                if (activeJob?.isActive == true) {
                    return START_NOT_STICKY
                }
                startDownload(request)
            }
            ACTION_CANCEL -> cancelActive()
            else -> if (!DownloadState.state.value.isRunning) stopSelf()
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        val processId = activeProcessId
        activeProcessId = null
        activeJob?.cancel()
        activeJob = null
        if (processId != null) {
            try {
                DownloadEngine.cancel(processId)
            } catch (_: Exception) {
            }
        }
        if (DownloadState.state.value.isRunning) {
            DownloadState.update {
                it.copy(isRunning = false, activeIndex = 0, totalCount = 0, statusText = "Cancelled")
            }
        }
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun historyPlatform(url: String, mode: DownloadMode): String {
        return if (mode == DownloadMode.WEBPAGE_COMPLETE ||
            mode == DownloadMode.WEBPAGE_HTML ||
            mode == DownloadMode.WEBPAGE_CRAWL
        ) {
            "WebPage"
        } else {
            DownloadHistory.platformLabel(url)
        }
    }

    private fun startDownload(request: DownloadRequest) {
        val urls = request.urls
        val total = urls.size
        val initialStatus = if (total > 1) "[1/$total] Starting..." else "Starting..."
        DownloadState.update {
            it.copy(
                isRunning = true,
                progress = 0f,
                statusText = initialStatus,
                activeIndex = 1,
                totalCount = total,
                errors = it.errors
            )
        }
        lastNotifiedPercent = -1
        lastNotifiedAt = 0L
        val initialNotification = buildNotification(DownloadState.state.value)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                initialNotification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            )
        } else {
            startForeground(NOTIFICATION_ID, initialNotification)
        }

        val processId = UUID.randomUUID().toString()
        activeProcessId = processId
        activeJob = serviceScope.launch {
            var failed = 0
            var warningCount = 0
            try {
                urls.forEachIndexed { index, rawUrl ->
                    if (!isActive || activeProcessId != processId) return@launch
                    val prefix = if (total > 1) "[${index + 1}/$total] " else ""
                    DownloadState.update {
                        it.copy(activeIndex = index + 1, statusText = "${prefix}Starting...")
                    }
                    updateNotification(force = true)
                    try {
                        withContext(Dispatchers.IO) {
                            val normalized = UrlNormalizer.normalize(rawUrl)
                            when (request.mode) {
                                DownloadMode.WEBPAGE_COMPLETE -> {
                                    DownloadState.update {
                                        it.copy(statusText = "${prefix}Saving complete webpage...")
                                    }
                                    updateNotification(force = true)
                                    val result = WebPageArchiver.saveComplete(this@DownloadService, normalized)
                                    val latestErrors = if (result.failedAssets.isNotEmpty()) {
                                        AppLogger.getLastErrors(5)
                                    } else {
                                        null
                                    }
                                    val historyEntry = HistoryEntry(
                                        id = UUID.randomUUID().toString(),
                                        url = normalized,
                                        title = result.title.ifBlank { "page.html" },
                                        platform = "WebPage",
                                        timestamp = System.currentTimeMillis(),
                                        sizeBytes = result.pageSizeBytes,
                                        uri = result.pageUri.toString(),
                                        status = DownloadHistory.STATUS_COMPLETED,
                                        mode = request.mode.name
                                    )
                                    val updatedHistory = DownloadHistory.add(this@DownloadService, historyEntry)
                                    DownloadState.update { state ->
                                        state.copy(
                                            progress = (index + 1f) / total,
                                            statusText = "${prefix}Saved to Documents/MediaDownloader_WebPages (${result.summary()})",
                                            errors = latestErrors ?: state.errors,
                                            history = updatedHistory
                                        )
                                    }
                                    updateNotification(force = true)
                                }
                                DownloadMode.WEBPAGE_HTML -> {
                                    DownloadState.update {
                                        it.copy(statusText = "${prefix}Saving HTML...")
                                    }
                                    updateNotification(force = true)
                                    val pageUri = WebPageArchiver.saveHtmlOnly(this@DownloadService, normalized)
                                    val historyEntry = HistoryEntry(
                                        id = UUID.randomUUID().toString(),
                                        url = normalized,
                                        title = normalized,
                                        platform = "WebPage",
                                        timestamp = System.currentTimeMillis(),
                                        sizeBytes = 0L,
                                        uri = pageUri.toString(),
                                        status = DownloadHistory.STATUS_COMPLETED,
                                        mode = request.mode.name
                                    )
                                    val updatedHistory = DownloadHistory.add(this@DownloadService, historyEntry)
                                    DownloadState.update {
                                        it.copy(
                                            progress = (index + 1f) / total,
                                            statusText = "${prefix}HTML saved to Documents/MediaDownloader_WebPages",
                                            history = updatedHistory
                                        )
                                    }
                                    updateNotification(force = true)
                                }
                                DownloadMode.WEBPAGE_CRAWL -> {
                                    DownloadState.update {
                                        it.copy(statusText = "${prefix}Crawling website...")
                                    }
                                    updateNotification(force = true)
                                    val result = WebPageArchiver.saveCrawl(
                                        context = this@DownloadService,
                                        url = normalized,
                                        depth = request.crawlDepth,
                                        maxPages = request.crawlMaxPages
                                    ) { message ->
                                        if (activeProcessId == processId) {
                                            DownloadState.update {
                                                it.copy(statusText = "$prefix$message")
                                            }
                                            updateNotification()
                                        }
                                    }
                                    val latestErrors = if (result.failedAssets.isNotEmpty() ||
                                        result.failedPages.isNotEmpty()
                                    ) {
                                        AppLogger.getLastErrors(5)
                                    } else {
                                        null
                                    }
                                    val historyEntry = HistoryEntry(
                                        id = UUID.randomUUID().toString(),
                                        url = normalized,
                                        title = result.title.ifBlank { "WebPage Archive" },
                                        platform = "WebPage",
                                        timestamp = System.currentTimeMillis(),
                                        sizeBytes = result.pageSizeBytes,
                                        uri = result.pageUri.toString(),
                                        status = DownloadHistory.STATUS_COMPLETED,
                                        mode = request.mode.name
                                    )
                                    val updatedHistory = DownloadHistory.add(this@DownloadService, historyEntry)
                                    DownloadState.update { state ->
                                        state.copy(
                                            progress = (index + 1f) / total,
                                            statusText = "${prefix}Saved to Documents/MediaDownloader_WebPages (${result.summary()})",
                                            errors = latestErrors ?: state.errors,
                                            history = updatedHistory
                                        )
                                    }
                                    updateNotification(force = true)
                                }
                                else -> {
                                    val result = DownloadEngine.download(
                                        context = this@DownloadService,
                                        url = normalized,
                                        mode = request.mode,
                                        processId = processId,
                                        quality = request.quality,
                                        allowPlaylist = request.allowPlaylist,
                                        trimStart = request.trimStart,
                                        trimEnd = request.trimEnd,
                                        compress = request.compress,
                                        duplicatePolicy = request.duplicatePolicy
                                    ) { p, line ->
                                        if (activeProcessId == processId) {
                                            DownloadState.update {
                                                it.copy(
                                                    progress = (index + p) / total,
                                                    statusText = "$prefix${line.take(80)}"
                                                )
                                            }
                                            updateNotification()
                                        }
                                    }
                                    val platform = historyPlatform(normalized, request.mode)
                                    val entries = if (result.outputs.isNotEmpty()) {
                                        result.outputs.map { output ->
                                            HistoryEntry(
                                                id = UUID.randomUUID().toString(),
                                                url = normalized,
                                                title = output.displayName.ifBlank { result.title },
                                                platform = platform,
                                                timestamp = System.currentTimeMillis(),
                                                sizeBytes = output.sizeBytes,
                                                uri = output.uri.toString(),
                                                status = DownloadHistory.STATUS_COMPLETED,
                                                mode = request.mode.name
                                            )
                                        }
                                    } else if (result.skipped > 0) {
                                        listOf(
                                            HistoryEntry(
                                                id = UUID.randomUUID().toString(),
                                                url = normalized,
                                                title = result.title,
                                                platform = platform,
                                                timestamp = System.currentTimeMillis(),
                                                sizeBytes = 0L,
                                                uri = "",
                                                status = DownloadHistory.STATUS_SKIPPED,
                                                mode = request.mode.name
                                            )
                                        )
                                    } else {
                                        emptyList()
                                    }
                                    val updatedHistory = if (entries.isNotEmpty()) {
                                        DownloadHistory.addAll(this@DownloadService, entries)
                                    } else {
                                        null
                                    }
                                    if (result.warnings.isNotEmpty()) {
                                        warningCount++
                                        val latestErrors = withContext(Dispatchers.IO) {
                                            AppLogger.getLastErrors(5)
                                        }
                                        DownloadState.update { it.copy(errors = latestErrors) }
                                    }
                                    val doneText = when {
                                        result.outputs.isEmpty() && result.skipped > 0 -> "Skipped duplicate"
                                        result.warnings.isNotEmpty() -> result.warnings.joinToString("; ")
                                        request.mode == DownloadMode.THUMBNAIL -> "Thumbnail saved!"
                                        else -> "Download completed!"
                                    }
                                    DownloadState.update { state ->
                                        state.copy(
                                            progress = (index + 1f) / total,
                                            statusText = "$prefix$doneText",
                                            history = updatedHistory ?: state.history
                                        )
                                    }
                                    updateNotification(force = true)
                                }
                            }
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        if (!isActive || activeProcessId != processId) return@launch
                        failed++
                        val msg = e.message ?: "Unknown error"
                        val latestErrors = withContext(Dispatchers.IO) {
                            AppLogger.log("$rawUrl: $msg")
                            val failedEntry = HistoryEntry(
                                id = UUID.randomUUID().toString(),
                                url = rawUrl,
                                title = rawUrl,
                                platform = historyPlatform(rawUrl, request.mode),
                                timestamp = System.currentTimeMillis(),
                                sizeBytes = 0L,
                                uri = "",
                                status = DownloadHistory.STATUS_FAILED,
                                mode = request.mode.name
                            )
                            val updatedHistory = DownloadHistory.add(this@DownloadService, failedEntry)
                            DownloadState.update { it.copy(history = updatedHistory) }
                            AppLogger.getLastErrors(5)
                        }
                        DownloadState.update {
                            it.copy(
                                errors = latestErrors,
                                statusText = "${prefix}Error: $msg"
                            )
                        }
                        updateNotification(force = true)
                    }
                }
                if (activeProcessId == processId) {
                    DownloadState.update { state ->
                        when {
                            failed == 0 -> state.copy(
                                progress = 1f,
                                statusText = when {
                                    total <= 1 -> state.statusText
                                    warningCount > 0 -> "All $total downloads finished with $warningCount warning(s)"
                                    else -> "All $total downloads completed!"
                                }
                            )
                            total > 1 -> state.copy(
                                progress = 1f,
                                statusText = "Finished with $failed error(s)"
                            )
                            else -> state
                        }
                    }
                    updateNotification(force = true)
                }
            } finally {
                if (activeProcessId == processId) {
                    DownloadState.update {
                        it.copy(isRunning = false, activeIndex = 0, totalCount = 0)
                    }
                    activeJob = null
                    activeProcessId = null
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                }
            }
        }
    }

    private fun cancelActive() {
        val processId = activeProcessId
        activeProcessId = null
        activeJob?.cancel()
        activeJob = null
        if (processId != null) {
            Thread {
                try {
                    DownloadEngine.cancel(processId)
                } catch (_: Exception) {
                }
            }.start()
        }
        DownloadState.update {
            it.copy(isRunning = false, statusText = "Cancelled", activeIndex = 0, totalCount = 0)
        }
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Downloads",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Download progress and cancellation controls"
                setShowBadge(false)
            }
            val manager = getSystemService(NotificationManager::class.java)
            manager?.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(state: DownloadUiState): Notification {
        val percent = (state.progress.coerceIn(0f, 1f) * 100).toInt()
        val title = if (state.totalCount > 0) {
            "Media Downloader [${state.activeIndex.coerceIn(1, state.totalCount)}/${state.totalCount}]"
        } else {
            "Media Downloader"
        }
        val text = "$percent% - ${state.statusText.ifBlank { "Downloading..." }}"
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val openPendingIntent = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val cancelIntent = Intent(this, DownloadService::class.java).setAction(ACTION_CANCEL)
        val cancelPendingIntent = PendingIntent.getService(
            this,
            1,
            cancelIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_download)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setProgress(100, percent, false)
            .setContentIntent(openPendingIntent)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Cancel", cancelPendingIntent)
            .build()
    }

    @Synchronized
    private fun updateNotification(force: Boolean = false) {
        val state = DownloadState.state.value
        if (!state.isRunning) return
        val percent = (state.progress.coerceIn(0f, 1f) * 100).toInt()
        val now = SystemClock.elapsedRealtime()
        if (!force && percent == lastNotifiedPercent && now - lastNotifiedAt < 1000L) return
        lastNotifiedPercent = percent
        lastNotifiedAt = now
        val manager = getSystemService(NotificationManager::class.java)
        manager?.notify(NOTIFICATION_ID, buildNotification(state))
    }

    private fun parseRequest(intent: Intent): DownloadRequest? {
        val urls = intent.getStringArrayListExtra(EXTRA_URLS)
            ?.filter { it.isNotBlank() }
            .orEmpty()
        if (urls.isEmpty()) return null
        val modeName = intent.getStringExtra(EXTRA_MODE)
        val mode = DownloadMode.entries.firstOrNull { it.name == modeName } ?: return null
        return DownloadRequest(
            urls = urls,
            mode = mode,
            quality = intent.getStringExtra(EXTRA_QUALITY) ?: "Best",
            allowPlaylist = intent.getBooleanExtra(EXTRA_ALLOW_PLAYLIST, false),
            trimStart = intent.getStringExtra(EXTRA_TRIM_START),
            trimEnd = intent.getStringExtra(EXTRA_TRIM_END),
            compress = intent.getBooleanExtra(EXTRA_COMPRESS, false),
            duplicatePolicy = intent.getStringExtra(EXTRA_DUPLICATE_POLICY)
                ?.let { name -> DuplicatePolicy.entries.firstOrNull { it.name == name } }
                ?: DuplicatePolicy.RENAME,
            crawlDepth = intent.getIntExtra(EXTRA_CRAWL_DEPTH, 1),
            crawlMaxPages = intent.getIntExtra(EXTRA_CRAWL_MAX_PAGES, 30)
        )
    }

    companion object {
        const val CHANNEL_ID = "downloads_channel"
        const val NOTIFICATION_ID = 1001

        private const val ACTION_START = "com.mediadownloader.action.START_DOWNLOAD"
        private const val ACTION_CANCEL = "com.mediadownloader.action.CANCEL_DOWNLOAD"
        private const val EXTRA_URLS = "extra_urls"
        private const val EXTRA_MODE = "extra_mode"
        private const val EXTRA_QUALITY = "extra_quality"
        private const val EXTRA_ALLOW_PLAYLIST = "extra_allow_playlist"
        private const val EXTRA_TRIM_START = "extra_trim_start"
        private const val EXTRA_TRIM_END = "extra_trim_end"
        private const val EXTRA_COMPRESS = "extra_compress"
        private const val EXTRA_DUPLICATE_POLICY = "extra_duplicate_policy"
        private const val EXTRA_CRAWL_DEPTH = "extra_crawl_depth"
        private const val EXTRA_CRAWL_MAX_PAGES = "extra_crawl_max_pages"

        fun start(context: Context, request: DownloadRequest) {
            val intent = Intent(context.applicationContext, DownloadService::class.java).apply {
                action = ACTION_START
                putStringArrayListExtra(EXTRA_URLS, ArrayList(request.urls))
                putExtra(EXTRA_MODE, request.mode.name)
                putExtra(EXTRA_QUALITY, request.quality)
                putExtra(EXTRA_ALLOW_PLAYLIST, request.allowPlaylist)
                putExtra(EXTRA_TRIM_START, request.trimStart)
                putExtra(EXTRA_TRIM_END, request.trimEnd)
                putExtra(EXTRA_COMPRESS, request.compress)
                putExtra(EXTRA_DUPLICATE_POLICY, request.duplicatePolicy.name)
                putExtra(EXTRA_CRAWL_DEPTH, request.crawlDepth)
                putExtra(EXTRA_CRAWL_MAX_PAGES, request.crawlMaxPages)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun cancel(context: Context) {
            val intent = Intent(context.applicationContext, DownloadService::class.java).apply {
                action = ACTION_CANCEL
            }
            try {
                context.startService(intent)
            } catch (_: Exception) {
                DownloadState.update {
                    it.copy(isRunning = false, statusText = "Cancelled", activeIndex = 0, totalCount = 0)
                }
            }
        }
    }
}

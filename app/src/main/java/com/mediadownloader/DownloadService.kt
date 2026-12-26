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
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

data class DownloadUiState(
    val isRunning: Boolean = false,
    val progress: Float = 0f,
    val statusText: String = "Ready",
    val activeIndex: Int = 0,
    val totalCount: Int = 0,
    val errors: List<String> = emptyList(),
    val history: List<HistoryEntry> = emptyList(),
    val queue: List<QueueItem> = emptyList()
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
    @Volatile
    private var activeBatchId: String? = null
    private val itemJobs = ConcurrentHashMap<String, Job>()
    private var lastNotifiedPercent = -1
    private var lastNotifiedAt = 0L
    private val crawlProgressRegex = Regex("""^\[(\d+)/(\d+)]""")

    override fun onCreate() {
        super.onCreate()
        CrashAndErrorReporter.init(applicationContext)
        serviceScope.launch(Dispatchers.Default) {
            ProManager.initialize(applicationContext)
        }
        createChannel()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                startForegroundCompat(buildNotification(DownloadState.state.value))
                val request = parseRequest(intent)
                if (request == null || request.urls.isEmpty()) {
                    DownloadState.update { it.copy(isRunning = false) }
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                    return START_NOT_STICKY
                }
                if (activeJob?.isActive == true) {
                    updateNotification(force = true)
                    return START_NOT_STICKY
                }
                val job = serviceScope.launch { startDownload(request) }
                activeJob = job
                job.invokeOnCompletion { if (activeJob === job) activeJob = null }
            }
            ACTION_CANCEL -> cancelAll()
            ACTION_CANCEL_ITEM -> {
                val itemId = intent.getStringExtra(EXTRA_ITEM_ID)
                if (itemId != null) cancelItem(itemId)
                if (activeJob?.isActive != true) {
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                }
            }
            else -> if (!DownloadState.state.value.isRunning) stopSelf()
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        val pendingIds = DownloadState.state.value.queue
            .filter { !QueueItem.isTerminal(it.status) }
            .map { it.id }
        activeBatchId = null
        activeJob?.cancel()
        activeJob = null
        itemJobs.clear()
        pendingIds.forEach { id ->
            try {
                DownloadEngine.cancel(id)
            } catch (_: Exception) {
            }
        }
        if (DownloadState.state.value.isRunning) {
            DownloadState.update {
                it.copy(
                    isRunning = false,
                    activeIndex = 0,
                    totalCount = 0,
                    statusText = "Cancelled",
                    queue = it.queue.map { item ->
                        if (QueueItem.isTerminal(item.status)) item
                        else item.copy(status = QueueItem.STATUS_CANCELLED, progress = 1f, error = "Cancelled")
                    }
                )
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

    private fun overallProgress(queue: List<QueueItem>): Float {
        if (queue.isEmpty()) return 0f
        val sum = queue.sumOf { item ->
            if (QueueItem.isTerminal(item.status)) 1.0
            else item.progress.toDouble().coerceIn(0.0, 1.0)
        }
        return (sum / queue.size).toFloat().coerceIn(0f, 1f)
    }

    private fun updateQueueItem(id: String, transform: (QueueItem) -> QueueItem) {
        DownloadState.update { state ->
            val updated = state.queue.map { item -> if (item.id == id) transform(item) else item }
            val finished = updated.count { QueueItem.isTerminal(it.status) }
            state.copy(
                queue = updated,
                progress = overallProgress(updated),
                activeIndex = if (updated.isEmpty()) 0 else finished.coerceAtLeast(1)
            )
        }
    }

    private fun finishQueueItem(id: String, status: String, error: String = "") {
        updateQueueItem(id) { item ->
            if (item.status == QueueItem.STATUS_CANCELLED && status != QueueItem.STATUS_CANCELLED) {
                item
            } else {
                item.copy(status = status, progress = 1f, error = error)
            }
        }
    }

    private fun completeItem(batchId: String, itemId: String, countDownload: Boolean = true) {
        if (activeBatchId != batchId) return
        val current = DownloadState.state.value.queue.firstOrNull { it.id == itemId }
        if (current?.status != QueueItem.STATUS_RUNNING) return
        finishQueueItem(itemId, QueueItem.STATUS_COMPLETED)
        if (countDownload) {
            ProManager.recordSuccessfulDownload(this)
        }
    }

    private fun parseExcludePaths(raw: String): List<String> {
        return raw.split(',')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
    }

    private fun finalizeBatch(batchId: String, total: Int, warnings: Int) {
        if (activeBatchId != batchId) return
        DownloadState.update { state ->
            val failed = state.queue.count { it.status == QueueItem.STATUS_FAILED }
            val cancelled = state.queue.count { it.status == QueueItem.STATUS_CANCELLED }
            val allFinished = state.queue.all { QueueItem.isTerminal(it.status) }
            val text = when {
                !allFinished -> state.statusText
                cancelled > 0 && cancelled == state.queue.size -> "Cancelled"
                failed > 0 && total > 1 -> "Finished with $failed error(s)"
                cancelled > 0 -> "Finished with $cancelled cancelled"
                total <= 1 -> state.statusText
                warnings > 0 -> "All $total downloads finished with $warnings warning(s)"
                else -> "All $total downloads completed!"
            }
            state.copy(progress = 1f, statusText = text)
        }
        updateNotification(force = true)
    }

    private suspend fun startDownload(request: DownloadRequest) {
        val storedSettings = AppSettings.load(this)
        if (storedSettings.wifiOnly && !NetworkStatus.isWifiConnected(this)) {
            DownloadState.update {
                it.copy(
                    isRunning = false,
                    statusText = "Wi-Fi required. Connect to Wi-Fi or disable Wi-Fi only in Settings.",
                    queue = emptyList()
                )
            }
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return
        }
        if (!StorageHelper.hasDownloadSpace()) {
            DownloadState.update {
                it.copy(
                    isRunning = false,
                    statusText = "Not enough free space (150 MB required)",
                    queue = emptyList()
                )
            }
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return
        }
        val (gate, settings) = withContext(Dispatchers.Default) {
            ProManager.refreshLicense(this@DownloadService)
            val effectiveSettings = storedSettings.forPlan(ProManager.isPro.value)
            ProManager.checkRequest(this@DownloadService, request, effectiveSettings) to effectiveSettings
        }
        if (!gate.allowed) {
            BreadcrumbTracker.record("pro_gate_hit", gate.feature?.name ?: "daily_limit")
            DownloadState.update {
                it.copy(
                    isRunning = false,
                    statusText = gate.message,
                    queue = emptyList()
                )
            }
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return
        }

        val urls = request.urls
        CrashAndErrorReporter.setTargetUrl(urls.firstOrNull().orEmpty())
        val total = urls.size
        val items = urls.map { url -> QueueItem(id = UUID.randomUUID().toString(), url = url) }
        val batchId = UUID.randomUUID().toString()
        activeBatchId = batchId
        val initialStatus = if (total > 1) "[1/$total] Starting..." else "Starting..."
        DownloadState.update {
            it.copy(
                isRunning = true,
                progress = 0f,
                statusText = initialStatus,
                activeIndex = 1,
                totalCount = total,
                errors = it.errors,
                queue = items
            )
        }
        lastNotifiedPercent = -1
        lastNotifiedAt = 0L
        val initialNotification = buildNotification(DownloadState.state.value)
        startForegroundCompat(initialNotification)

        val concurrency = settings.concurrentDownloads.coerceIn(1, 3)
        val semaphore = Semaphore(concurrency)
        val warningCount = AtomicInteger(0)
        try {
            supervisorScope {
                val jobs = items.mapIndexed { index, item ->
                    val job = launch(start = CoroutineStart.LAZY) {
                        semaphore.withPermit {
                            if (activeBatchId != batchId) return@withPermit
                            val current = DownloadState.state.value.queue
                                .firstOrNull { it.id == item.id }
                            if (current == null || current.status != QueueItem.STATUS_PENDING) {
                                return@withPermit
                            }
                            processItem(
                                batchId = batchId,
                                request = request,
                                settings = settings,
                                item = item,
                                index = index,
                                total = total,
                                warningCount = warningCount
                            )
                        }
                    }
                    itemJobs[item.id] = job
                    job.invokeOnCompletion { itemJobs.remove(item.id) }
                    job
                }
                jobs.forEach { it.start() }
                jobs.joinAll()
            }
            if (activeBatchId == batchId) {
                finalizeBatch(batchId, total, warningCount.get())
            }
        } finally {
            if (activeBatchId == batchId) {
                DownloadState.update {
                    it.copy(isRunning = false, activeIndex = 0, totalCount = 0)
                }
                activeJob = null
                activeBatchId = null
                itemJobs.clear()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
    }

    private suspend fun processItem(
        batchId: String,
        request: DownloadRequest,
        settings: AppSettings,
        item: QueueItem,
        index: Int,
        total: Int,
        warningCount: AtomicInteger
    ) {
        val prefix = if (total > 1) "[${index + 1}/$total] " else ""
        val processId = item.id
        CrashAndErrorReporter.setTargetUrl(item.url)
        updateQueueItem(item.id) { if (it.status == QueueItem.STATUS_PENDING) it.copy(status = QueueItem.STATUS_RUNNING, progress = 0.01f) else it }
        if (activeBatchId != batchId) return
        DownloadState.update { it.copy(statusText = "${prefix}Starting...") }
        updateNotification(force = true)

        try {
            withContext(Dispatchers.IO) {
                val normalized = UrlNormalizer.normalize(item.url)
                when (request.mode) {
                    DownloadMode.WEBPAGE_COMPLETE -> {
                        if (activeBatchId == batchId) {
                            DownloadState.update { it.copy(statusText = "${prefix}Saving complete webpage...") }
                            updateNotification(force = true)
                        }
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
                        if (activeBatchId == batchId) {
                            DownloadState.update { state ->
                                state.copy(
                                    statusText = "${prefix}Saved to Documents/MediaDownloader_WebPages (${result.summary()})",
                                    errors = latestErrors ?: state.errors,
                                    history = updatedHistory
                                )
                            }
                            completeItem(batchId, item.id)
                            updateNotification(force = true)
                        }
                    }
                    DownloadMode.WEBPAGE_HTML -> {
                        if (activeBatchId == batchId) {
                            DownloadState.update { it.copy(statusText = "${prefix}Saving HTML...") }
                            updateNotification(force = true)
                        }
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
                        if (activeBatchId == batchId) {
                            DownloadState.update {
                                it.copy(
                                    statusText = "${prefix}HTML saved to Documents/MediaDownloader_WebPages",
                                    history = updatedHistory
                                )
                            }
                            completeItem(batchId, item.id)
                            updateNotification(force = true)
                        }
                    }
                    DownloadMode.WEBPAGE_CRAWL -> {
                        if (activeBatchId == batchId) {
                            DownloadState.update { it.copy(statusText = "${prefix}Crawling website...") }
                            updateNotification(force = true)
                        }
                        val result = WebPageArchiver.saveCrawl(
                            context = this@DownloadService,
                            url = normalized,
                            depth = request.crawlDepth,
                            maxPages = request.crawlMaxPages,
                            excludePaths = parseExcludePaths(settings.crawlExcludePaths)
                        ) { message ->
                            if (activeBatchId == batchId &&
                                DownloadState.state.value.queue.any {
                                    it.id == item.id && it.status == QueueItem.STATUS_RUNNING
                                }
                            ) {
                                val match = crawlProgressRegex.find(message)
                                if (match != null) {
                                    val current = match.groupValues[1].toFloatOrNull() ?: 0f
                                    val max = match.groupValues[2].toFloatOrNull() ?: 1f
                                    val fraction = if (max > 0f) {
                                        (current / max).coerceIn(0f, 0.95f)
                                    } else {
                                        0.01f
                                    }
                                    updateQueueItem(item.id) { queueItem ->
                                        if (queueItem.status == QueueItem.STATUS_RUNNING) {
                                            queueItem.copy(progress = fraction)
                                        } else {
                                            queueItem
                                        }
                                    }
                                }
                                DownloadState.update { it.copy(statusText = "$prefix$message") }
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
                        if (activeBatchId == batchId) {
                            DownloadState.update { state ->
                                state.copy(
                                    statusText = "${prefix}Saved to Documents/MediaDownloader_WebPages (${result.summary()})",
                                    errors = latestErrors ?: state.errors,
                                    history = updatedHistory
                                )
                            }
                            completeItem(batchId, item.id)
                            updateNotification(force = true)
                        }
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
                            duplicatePolicy = request.duplicatePolicy,
                            downloadSubtitles = settings.downloadSubtitles,
                            subtitleLangs = settings.subtitleLangs,
                            embedAudioMetadata = settings.embedAudioMetadata
                        ) { p, line ->
                            if (activeBatchId == batchId) {
                                updateQueueItem(item.id) { queueItem ->
                                    if (queueItem.status == QueueItem.STATUS_RUNNING) {
                                        queueItem.copy(progress = p.coerceIn(0f, 1f))
                                    } else {
                                        queueItem
                                    }
                                }
                                DownloadState.update {
                                    it.copy(statusText = "$prefix${line.take(80)}")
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
                            warningCount.incrementAndGet()
                            val latestErrors = withContext(Dispatchers.IO) {
                                AppLogger.getLastErrors(5)
                            }
                            if (activeBatchId == batchId) {
                                DownloadState.update { it.copy(errors = latestErrors) }
                            }
                        }
                        val doneText = when {
                            result.outputs.isEmpty() && result.skipped > 0 -> "Skipped duplicate"
                            result.warnings.isNotEmpty() -> result.warnings.joinToString("; ")
                            request.mode == DownloadMode.THUMBNAIL -> "Thumbnail saved!"
                            else -> "Download completed!"
                        }
                        if (activeBatchId == batchId) {
                            DownloadState.update { state ->
                                state.copy(
                                    statusText = "$prefix$doneText",
                                    history = updatedHistory ?: state.history
                                )
                            }
                            completeItem(
                                batchId = batchId,
                                itemId = item.id,
                                countDownload = result.outputs.isNotEmpty()
                            )
                            updateNotification(force = true)
                        }
                    }
                }
            }
        } catch (e: CancellationException) {
            if (activeBatchId == batchId) {
                finishQueueItem(item.id, QueueItem.STATUS_CANCELLED, "Cancelled")
            }
            throw e
        } catch (e: Exception) {
            if (activeBatchId != batchId) return
            val cancelled = DownloadState.state.value.queue
                .firstOrNull { it.id == item.id }
                ?.status == QueueItem.STATUS_CANCELLED
            if (cancelled) return
            val msg = LogSanitizer.sanitize(e.message ?: "Unknown error", includeUrls = true)
            val latestErrors = withContext(Dispatchers.IO) {
                AppLogger.log(
                    "${LogSanitizer.sanitizeUrl(item.url)}: " +
                        LogSanitizer.sanitize(msg, includeUrls = true)
                )
                CrashAndErrorReporter.captureError(
                    message = msg,
                    throwable = e,
                    targetUrl = item.url,
                    source = "DownloadService"
                )
                val failedEntry = HistoryEntry(
                    id = UUID.randomUUID().toString(),
                    url = item.url,
                    title = item.url,
                    platform = historyPlatform(item.url, request.mode),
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
            if (activeBatchId != batchId) return
            DownloadState.update {
                it.copy(
                    errors = latestErrors,
                    statusText = "${prefix}Error: $msg"
                )
            }
            finishQueueItem(item.id, QueueItem.STATUS_FAILED, msg)
            updateNotification(force = true)
        }
    }

    private fun cancelItem(itemId: String) {
        val target = DownloadState.state.value.queue.firstOrNull { it.id == itemId } ?: return
        if (QueueItem.isTerminal(target.status)) return
        itemJobs[itemId]?.cancel()
        try {
            DownloadEngine.cancel(itemId)
        } catch (_: Exception) {
        }
        finishQueueItem(itemId, QueueItem.STATUS_CANCELLED, "Cancelled")
        val allDone = DownloadState.state.value.queue.all { QueueItem.isTerminal(it.status) }
        if (allDone) {
            DownloadState.update { it.copy(statusText = "Cancelled") }
        }
        updateNotification(force = true)
    }

    private fun cancelAll() {
        activeBatchId = null
        val pendingIds = DownloadState.state.value.queue
            .filter { !QueueItem.isTerminal(it.status) }
            .map { it.id }
        val jobs = itemJobs.values.toList()
        itemJobs.clear()
        activeJob?.cancel()
        activeJob = null
        jobs.forEach { it.cancel() }
        pendingIds.forEach { id ->
            try {
                DownloadEngine.cancel(id)
            } catch (_: Exception) {
            }
        }
        DownloadState.update { state ->
            state.copy(
                isRunning = false,
                statusText = "Cancelled",
                activeIndex = 0,
                totalCount = 0,
                queue = state.queue.map { item ->
                    if (QueueItem.isTerminal(item.status)) item
                    else item.copy(status = QueueItem.STATUS_CANCELLED, progress = 1f, error = "Cancelled")
                }
            )
        }
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun startForegroundCompat(notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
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
        private const val ACTION_CANCEL_ITEM = "com.mediadownloader.action.CANCEL_ITEM"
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
        private const val EXTRA_ITEM_ID = "extra_item_id"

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

        fun cancelItem(context: Context, itemId: String) {
            val intent = Intent(context.applicationContext, DownloadService::class.java).apply {
                action = ACTION_CANCEL_ITEM
                putExtra(EXTRA_ITEM_ID, itemId)
            }
            try {
                context.startService(intent)
            } catch (_: Exception) {
                DownloadState.update { state ->
                    state.copy(
                        queue = state.queue.map { item ->
                            if (item.id == itemId && !QueueItem.isTerminal(item.status)) {
                                item.copy(
                                    status = QueueItem.STATUS_CANCELLED,
                                    progress = 1f,
                                    error = "Cancelled"
                                )
                            } else {
                                item
                            }
                        }
                    )
                }
            }
        }
    }
}

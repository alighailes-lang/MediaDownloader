package com.mediadownloader

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import android.net.Uri
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun MediaDownloaderScreen(initialUrl: String = "") {
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val scope = rememberCoroutineScope()

    var urlText by remember { mutableStateOf(initialUrl) }
    var selectedPlatform by remember { mutableStateOf("Auto") }
    var selectedMode by remember { mutableStateOf(DownloadMode.TIKTOK_BEST) }
    var selectedQuality by remember { mutableStateOf("720p") }
    var playlistEnabled by remember { mutableStateOf(false) }
    var trimStart by remember { mutableStateOf("") }
    var trimEnd by remember { mutableStateOf("") }
    var compressEnabled by remember { mutableStateOf(false) }
    var duplicatePolicy by remember { mutableStateOf(DuplicatePolicy.RENAME) }
    var crawlDepth by remember { mutableStateOf(1) }
    var crawlMaxPages by remember { mutableStateOf(30) }
    var showCookiesDialog by remember { mutableStateOf(false) }
    var cookiesEnabled by remember { mutableStateOf(false) }
    var cookiesSize by remember { mutableStateOf(0L) }
    var cookiesText by remember { mutableStateOf("") }
    var cookiesMessage by remember { mutableStateOf("") }
    var previewInfo by remember { mutableStateOf<PreviewInfo?>(null) }
    var previewStatus by remember { mutableStateOf("") }
    var previewLoading by remember { mutableStateOf(false) }
    var previewProcessId by remember { mutableStateOf<String?>(null) }
    var previewJob by remember { mutableStateOf<Job?>(null) }
    var settings by remember { mutableStateOf(AppSettings()) }
    var settingsLoaded by remember { mutableStateOf(false) }
    var showSettings by remember { mutableStateOf(false) }
    var showLegal by remember { mutableStateOf(false) }
    var showUpgrade by remember { mutableStateOf(false) }
    var upgradeFeature by remember { mutableStateOf<Feature?>(null) }
    var upgradeMessage by remember { mutableStateOf("") }
    var showHistory by remember { mutableStateOf(false) }
    var zippingEntryId by remember { mutableStateOf<String?>(null) }
    var deleteTarget by remember { mutableStateOf<HistoryEntry?>(null) }
    val uiState by DownloadState.state.collectAsState()
    val isPro by ProManager.isPro.collectAsState()
    val licenseState by ProManager.licenseState.collectAsState()
    val downloadsToday by ProManager.downloadsToday.collectAsState()
    val isRunning = uiState.isRunning
    val progress = uiState.progress
    val statusText = uiState.statusText
    val errors = uiState.errors
    val history = uiState.history
    val queue = uiState.queue

    val showUpgradeDialog: (Feature?, String) -> Unit = { feature, message ->
        if (feature != null || message.isNotBlank()) {
            BreadcrumbTracker.record("pro_gate_hit", feature?.name ?: "daily_limit")
        }
        upgradeFeature = feature
        upgradeMessage = message
        showUpgrade = true
    }

    val startDownloadRequest: (DownloadRequest) -> Unit = { request ->
        scope.launch {
            val gate = withContext(Dispatchers.Default) {
                ProManager.checkRequest(context, request, settings.forPlan(isPro))
            }
            if (gate.allowed) {
                DownloadService.start(context, request)
            } else {
                showUpgradeDialog(gate.feature, gate.message)
            }
        }
    }

    val refreshCookies: () -> Unit = {
        scope.launch {
            val (enabled, size) = withContext(Dispatchers.IO) {
                CookiesManager.isEnabled(context) to CookiesManager.sizeBytes(context)
            }
            cookiesEnabled = enabled
            cookiesSize = size
        }
    }

    val cookiesImporter = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            scope.launch {
                try {
                    val content = withContext(Dispatchers.IO) {
                        context.contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }.orEmpty()
                    }
                    if (content.isBlank()) {
                        cookiesMessage = "Selected file is empty"
                    } else {
                        withContext(Dispatchers.IO) {
                            CookiesManager.save(context, content)
                        }
                        cookiesText = ""
                        cookiesMessage = "Cookies imported"
                        refreshCookies()
                    }
                } catch (e: Exception) {
                    AppLogger.reportError("Cookies import failed", e)
                    cookiesMessage = "Import failed: ${e.message ?: "unknown error"}"
                }
            }
        }
    }

    val startPreview: () -> Unit = {
        val raw = urlText.trim()
        if (raw.isBlank()) {
            previewStatus = "Enter a URL first"
        } else if (!isPro && cookiesEnabled) {
            showUpgradeDialog(
                Feature.COOKIES,
                "Cookies are a Pro feature. Upgrade to Pro to use saved cookies for previews."
            )
        } else {
            val urls = UrlNormalizer.extractUrls(raw)
            if (urls.isEmpty()) {
                previewStatus = "Enter a valid http(s) URL to preview"
            } else if (urls.size != 1) {
                previewStatus = "Preview supports one URL at a time"
            } else {
                previewJob?.cancel()
                previewProcessId?.let { DownloadEngine.cancel(it) }
                val pid = "preview-${System.nanoTime()}"
                previewProcessId = pid
                previewLoading = true
                previewStatus = "Loading preview..."
                previewInfo = null
                previewJob = scope.launch {
                    try {
                        val info = withContext(Dispatchers.IO) {
                            DownloadEngine.preview(context, urls.first(), pid)
                        }
                        if (previewProcessId == pid) {
                            previewInfo = info
                            previewStatus = ""
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        if (previewProcessId == pid) {
                            previewInfo = null
                            previewStatus = "Preview failed: ${e.message ?: "unknown error"}"
                            AppLogger.reportError("Preview failed", e, raw)
                        }
                    } finally {
                        if (previewProcessId == pid) {
                            previewLoading = false
                            previewProcessId = null
                        }
                    }
                }
            }
        }
    }

    val deleteHistoryEntry: (HistoryEntry, Boolean) -> Unit = { entry, deleteMedia ->
        deleteTarget = null
        scope.launch {
            val updated = withContext(Dispatchers.IO) {
                DownloadHistory.delete(context, entry.id, deleteMedia)
            }
            DownloadState.setHistory(updated)
        }
    }

    LaunchedEffect(initialUrl) {
        if (initialUrl.isNotBlank()) urlText = initialUrl
    }

    LaunchedEffect(Unit) {
        BreadcrumbTracker.record("screen_open", "main")
        withContext(Dispatchers.Default) { ProManager.initialize(context) }
        val lastErrors = withContext(Dispatchers.IO) { AppLogger.getLastErrors(5) }
        if (!DownloadState.state.value.isRunning) {
            DownloadState.setErrors(lastErrors)
        }
        val savedHistory = withContext(Dispatchers.IO) { DownloadHistory.getAll(context) }
        DownloadState.setHistory(savedHistory)
        val loaded = withContext(Dispatchers.IO) { AppSettings.load(context) }
        settings = loaded
        settingsLoaded = true
        refreshCookies()
    }

    LaunchedEffect(urlText) {
        CrashAndErrorReporter.setTargetUrl(urlText)
        if (previewProcessId != null) {
            previewProcessId?.let { DownloadEngine.cancel(it) }
            previewProcessId = null
            previewJob?.cancel()
            previewJob = null
            previewLoading = false
            previewInfo = null
            previewStatus = ""
        }
    }

    LaunchedEffect(urlText, settings.autoPreview, isRunning) {
        if (!settings.autoPreview || isRunning) return@LaunchedEffect
        val raw = urlText.trim()
        if (raw.isBlank()) return@LaunchedEffect
        val urls = UrlNormalizer.extractUrls(raw)
        if (urls.size != 1) return@LaunchedEffect
        delay(900)
        startPreview()
    }

    val currentPreviewPid by rememberUpdatedState(previewProcessId)
    val currentPreviewJob by rememberUpdatedState(previewJob)
    DisposableEffect(Unit) {
        onDispose {
            currentPreviewPid?.let { DownloadEngine.cancel(it) }
            currentPreviewJob?.cancel()
        }
    }

    val effectivePlatform = remember(selectedPlatform, urlText) {
        if (selectedPlatform != "Auto") selectedPlatform
        else when (UrlNormalizer.detectPlatform(urlText)) {
            Platform.TIKTOK -> "TikTok"
            Platform.FACEBOOK -> "Facebook"
            Platform.YOUTUBE -> "YouTube"
            else -> "Generic"
        }
    }

    val modeOptions: List<Pair<String, DownloadMode>> = remember(effectivePlatform) {
        when (effectivePlatform) {
            "TikTok" -> listOf(
                "Best Video" to DownloadMode.TIKTOK_BEST,
                "Split Video (90s+)" to DownloadMode.TIKTOK_SPLIT,
                "Audio MP3" to DownloadMode.AUDIO_MP3,
                "Audio M4A" to DownloadMode.AUDIO_M4A,
                "Thumbnail" to DownloadMode.THUMBNAIL
            )
            "YouTube" -> listOf(
                "Best Video" to DownloadMode.YOUTUBE_BEST,
                "Split Video (90s+)" to DownloadMode.VIDEO_SPLIT,
                "Audio MP3" to DownloadMode.AUDIO_MP3,
                "Audio M4A" to DownloadMode.AUDIO_M4A,
                "Thumbnail" to DownloadMode.THUMBNAIL
            )
            "Facebook" -> listOf(
                "Best Video" to DownloadMode.FACEBOOK_BEST,
                "Split Video (90s+)" to DownloadMode.VIDEO_SPLIT,
                "Audio MP3" to DownloadMode.AUDIO_MP3,
                "Audio M4A" to DownloadMode.AUDIO_M4A,
                "Thumbnail" to DownloadMode.THUMBNAIL
            )
            "WebPage" -> listOf(
                "Complete (HTML+Assets)" to DownloadMode.WEBPAGE_COMPLETE,
                "HTML Only" to DownloadMode.WEBPAGE_HTML,
                "Crawl (Links)" to DownloadMode.WEBPAGE_CRAWL
            )
            else -> listOf(
                "Best Video" to DownloadMode.YOUTUBE_BEST,
                "Split Video (90s+)" to DownloadMode.VIDEO_SPLIT,
                "Audio MP3" to DownloadMode.AUDIO_MP3,
                "Audio M4A" to DownloadMode.AUDIO_M4A,
                "Thumbnail" to DownloadMode.THUMBNAIL
            )
        }
    }

    LaunchedEffect(modeOptions) {
        if (modeOptions.none { it.second == selectedMode }) {
            selectedMode = modeOptions.first().second
        }
    }

    val isVideoMode = selectedMode == DownloadMode.TIKTOK_BEST ||
        selectedMode == DownloadMode.TIKTOK_SPLIT ||
        selectedMode == DownloadMode.VIDEO_SPLIT ||
        selectedMode == DownloadMode.YOUTUBE_BEST ||
        selectedMode == DownloadMode.FACEBOOK_BEST

    val trimmedUrl = urlText.trim()
    val previewUrls = remember(trimmedUrl) { UrlNormalizer.extractUrls(trimmedUrl) }
    val previewUrlState = when {
        trimmedUrl.isBlank() -> PreviewUrlState.Empty
        previewUrls.isEmpty() -> PreviewUrlState.Invalid
        previewUrls.size > 1 -> PreviewUrlState.Multiple
        else -> PreviewUrlState.Ready
    }
    val previewHelperText = when (previewUrlState) {
        PreviewUrlState.Empty -> "Paste a link to enable preview and download."
        PreviewUrlState.Invalid -> "Preview needs a valid http(s) URL."
        PreviewUrlState.Multiple -> "Preview supports one URL at a time."
        PreviewUrlState.Ready -> when {
            previewLoading -> "Fetching preview details..."
            previewInfo != null -> "Preview loaded for this link."
            else -> "Valid link · ready to preview."
        }
    }
    val previewReady = previewUrlState == PreviewUrlState.Ready
    val remainingFreeDownloads = (ProManager.FREE_DAILY_LIMIT - downloadsToday).coerceAtLeast(0)
    val planSummary = when {
        isPro && licenseState.isPro && licenseState.lifetime -> "Pro plan · lifetime license"
        isPro && licenseState.isPro && licenseState.expiresAt > 0L ->
            "Pro plan · expires ${LicenseManager.expiryLabel(licenseState.expiresAt)}"
        isPro -> "Pro plan · unlimited downloads"
        else -> "Free plan · $remainingFreeDownloads of ${ProManager.FREE_DAILY_LIMIT} downloads left today"
    }

    LaunchedEffect(isPro, settingsLoaded, modeOptions) {
        if (!settingsLoaded || isPro) return@LaunchedEffect
        val safeMode = modeOptions.firstOrNull {
            ProManager.featureForMode(it.second) == null
        }?.second
        if (safeMode != null && ProManager.featureForMode(selectedMode) != null) {
            selectedMode = safeMode
        }
        if (ProManager.featureForQuality(selectedQuality) != null) {
            selectedQuality = "720p"
        }
        playlistEnabled = false
        trimStart = ""
        trimEnd = ""
        compressEnabled = false
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .statusBarsPadding()
            .navigationBarsPadding()
            .imePadding()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "Media Downloader",
                    style = MaterialTheme.typography.headlineSmall
                )
                Text(
                    text = planSummary,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (isPro) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    }
                )
            }
            if (isPro) ProBadge()
        }

        SectionCard("Link & quick actions") {
            OutlinedTextField(
                value = urlText,
                onValueChange = { urlText = it },
                label = { Text("Paste URL or shared text") },
                placeholder = { Text("https://...") },
                modifier = Modifier.fillMaxWidth(),
                minLines = 2,
                maxLines = 3
            )
            Text(
                text = previewHelperText,
                style = MaterialTheme.typography.labelSmall,
                color = when (previewUrlState) {
                    PreviewUrlState.Ready -> MaterialTheme.colorScheme.primary
                    PreviewUrlState.Empty -> MaterialTheme.colorScheme.onSurfaceVariant
                    else -> MaterialTheme.colorScheme.error
                }
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedButton(
                    onClick = {
                        val clip = clipboard.getText()?.text
                        BreadcrumbTracker.record("url_paste", if (clip.isNullOrBlank()) "empty" else "clipboard")
                        if (!clip.isNullOrBlank()) urlText = clip
                    },
                    modifier = Modifier.weight(1f)
                ) {
                    Text("Paste")
                }
                OutlinedButton(
                    onClick = {
                        BreadcrumbTracker.record("url_clear")
                        urlText = ""
                        DownloadState.update {
                            if (it.isRunning) it else it.copy(progress = 0f, statusText = "Ready")
                        }
                    },
                    modifier = Modifier.weight(1f)
                ) {
                    Text("Clear")
                }
            }

            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                FilledTonalButton(
                    onClick = {
                        BreadcrumbTracker.record("preview_tap")
                        startPreview()
                    },
                    enabled = previewReady && !previewLoading && !isRunning
                ) {
                    Text(if (previewLoading) "Loading..." else "Preview")
                }
                OutlinedButton(
                    onClick = {
                        BreadcrumbTracker.record("screen_open", "settings")
                        showSettings = true
                    }
                ) {
                    Text("Settings")
                }
                OutlinedButton(
                    onClick = {
                        BreadcrumbTracker.record("screen_open", if (isPro) "license" else "upgrade")
                        showUpgradeDialog(null, "")
                    }
                ) {
                    Text(if (isPro) "License" else "Upgrade")
                }
                OutlinedButton(
                    onClick = {
                        if (!isPro && !cookiesEnabled) {
                            showUpgradeDialog(Feature.COOKIES, "")
                        } else {
                            BreadcrumbTracker.record("screen_open", "cookies")
                            showCookiesDialog = true
                        }
                    }
                ) {
                    val suffix = when {
                        cookiesSize <= 0L -> ""
                        cookiesEnabled -> " (on)"
                        else -> " (off)"
                    }
                    ProLabel("Cookies$suffix", !isPro)
                }
                OutlinedButton(
                    onClick = {
                        BreadcrumbTracker.record("screen_open", "about")
                        showLegal = true
                    }
                ) {
                    Text("About / Diagnostics")
                }
            }

            if (previewStatus.isNotBlank()) {
                Text(
                    text = previewStatus,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (previewLoading) {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    } else {
                        MaterialTheme.colorScheme.error
                    }
                )
            }

            previewInfo?.let { info ->
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.surface
                    )
                ) {
                    Column(
                        modifier = Modifier.padding(10.dp),
                        verticalArrangement = Arrangement.spacedBy(2.dp)
                    ) {
                        Text(
                            text = info.title,
                            style = MaterialTheme.typography.titleSmall
                        )
                        val meta = buildList {
                            info.durationSeconds?.let { add(formatDuration(it)) }
                            if (info.uploader.isNotBlank()) add(info.uploader)
                            if (info.site.isNotBlank()) add(info.site)
                        }.joinToString(" • ")
                        if (meta.isNotBlank()) {
                            Text(
                                text = meta,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        if (info.heights.isNotEmpty()) {
                            Text(
                                text = "Available: " + info.heights.joinToString(", ") { "${it}p" },
                                style = MaterialTheme.typography.bodySmall
                            )
                        }
                    }
                }
            }
        }

        SectionCard("Platform & mode") {
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                listOf("Auto", "TikTok", "YouTube", "Facebook", "WebPage").forEach { label ->
                    FilterChip(
                        selected = selectedPlatform == label,
                        onClick = {
                            selectedPlatform = label
                            BreadcrumbTracker.record("platform_selected", label)
                        },
                        label = { Text(label) }
                    )
                }
            }

            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                modeOptions.forEach { (label, mode) ->
                    val modeFeature = ProManager.featureForMode(mode)
                    val locked = modeFeature != null && !isPro
                    FilterChip(
                        selected = selectedMode == mode,
                        onClick = {
                            if (locked) {
                                showUpgradeDialog(modeFeature, "")
                            } else {
                                selectedMode = mode
                                BreadcrumbTracker.record("mode_selected", mode.name)
                            }
                        },
                        label = { ProLabel(label, locked) }
                    )
                }
            }

            if (selectedMode == DownloadMode.WEBPAGE_CRAWL) {
                Text(
                    text = "Crawl depth",
                    style = MaterialTheme.typography.labelMedium
                )
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    listOf(1, 2, 3).forEach { depth ->
                        FilterChip(
                            selected = crawlDepth == depth,
                            onClick = {
                                crawlDepth = depth
                                BreadcrumbTracker.record("crawl_depth_selected", depth.toString())
                            },
                            label = { Text("$depth") }
                        )
                    }
                }
                Text(
                    text = "Max pages",
                    style = MaterialTheme.typography.labelMedium
                )
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    listOf(10, 20, 30, 50).forEach { pages ->
                        FilterChip(
                            selected = crawlMaxPages == pages,
                            onClick = {
                                crawlMaxPages = pages
                                BreadcrumbTracker.record("crawl_max_pages_selected", pages.toString())
                            },
                            label = { Text("$pages") }
                        )
                    }
                }
            }
        }

        if (isVideoMode) {
            SectionCard("Quality") {
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    listOf("Best", "1080p", "720p", "480p").forEach { quality ->
                        val qualityFeature = ProManager.featureForQuality(quality)
                        val locked = qualityFeature != null && !isPro
                        FilterChip(
                            selected = selectedQuality == quality,
                            onClick = {
                                if (locked) {
                                    showUpgradeDialog(qualityFeature, "")
                                } else {
                                    selectedQuality = quality
                                    BreadcrumbTracker.record("quality_selected", quality)
                                }
                            },
                            label = { ProLabel(quality, locked) }
                        )
                    }
                }
            }

            SectionCard("Trim & compression") {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Text(
                        text = "Trim (optional)",
                        style = MaterialTheme.typography.labelMedium
                    )
                    if (!isPro) {
                        ProBadge(
                            modifier = Modifier.clickable {
                                showUpgradeDialog(Feature.TRIM, "")
                            }
                        )
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Box(modifier = Modifier.weight(1f)) {
                        OutlinedTextField(
                            value = trimStart,
                            onValueChange = {
                                if (isPro) {
                                    trimStart = it
                                    BreadcrumbTracker.record("trim_start_changed")
                                }
                            },
                            label = { Text("Start") },
                            placeholder = { Text("00:00:10") },
                            singleLine = true,
                            readOnly = !isPro,
                            modifier = Modifier.fillMaxWidth()
                        )
                        if (!isPro) {
                            Box(
                                modifier = Modifier
                                    .matchParentSize()
                                    .clickable { showUpgradeDialog(Feature.TRIM, "") }
                            )
                        }
                    }
                    Box(modifier = Modifier.weight(1f)) {
                        OutlinedTextField(
                            value = trimEnd,
                            onValueChange = {
                                if (isPro) {
                                    trimEnd = it
                                    BreadcrumbTracker.record("trim_end_changed")
                                }
                            },
                            label = { Text("End") },
                            placeholder = { Text("00:01:00") },
                            singleLine = true,
                            readOnly = !isPro,
                            modifier = Modifier.fillMaxWidth()
                        )
                        if (!isPro) {
                            Box(
                                modifier = Modifier
                                    .matchParentSize()
                                    .clickable { showUpgradeDialog(Feature.TRIM, "") }
                            )
                        }
                    }
                }
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    val compressLocked = !isPro
                    FilterChip(
                        selected = compressEnabled && isPro,
                        onClick = {
                            if (compressLocked) {
                                showUpgradeDialog(Feature.COMPRESS, "")
                            } else {
                                compressEnabled = !compressEnabled
                                BreadcrumbTracker.record(
                                    "compress_toggled",
                                    if (compressEnabled) "on" else "off"
                                )
                            }
                        },
                        label = { ProLabel("Compress", compressLocked) }
                    )
                }
            }
        }

        SectionCard("Download options") {
            if (effectivePlatform == "YouTube") {
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    val playlistLocked = !isPro
                    FilterChip(
                        selected = playlistEnabled && isPro,
                        onClick = {
                            if (playlistLocked) {
                                showUpgradeDialog(Feature.BATCH_QUEUE, "")
                            } else {
                                playlistEnabled = !playlistEnabled
                                BreadcrumbTracker.record(
                                    "playlist_toggled",
                                    if (playlistEnabled) "on" else "off"
                                )
                            }
                        },
                        label = { ProLabel("Playlist", playlistLocked) }
                    )
                }
            }

            Text(
                text = "If file already exists",
                style = MaterialTheme.typography.labelMedium
            )
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                listOf(
                    DuplicatePolicy.RENAME to "Rename",
                    DuplicatePolicy.SKIP to "Skip",
                    DuplicatePolicy.OVERWRITE to "Overwrite"
                ).forEach { (policy, label) ->
                    FilterChip(
                        selected = duplicatePolicy == policy,
                        onClick = {
                            duplicatePolicy = policy
                            BreadcrumbTracker.record("conflict_policy_selected", policy.name)
                        },
                        label = { Text(label) }
                    )
                }
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Button(
                onClick = {
                    BreadcrumbTracker.record("download_tap")
                    val raw = urlText.trim()
                    if (raw.isBlank()) {
                        DownloadState.setStatus("Please enter a URL first")
                        return@Button
                    }
                    if (settings.wifiOnly && !NetworkStatus.isWifiConnected(context)) {
                        DownloadState.setStatus("Wi-Fi required. Connect to Wi-Fi or disable Wi-Fi only in Settings.")
                        return@Button
                    }
                    if (!StorageHelper.hasDownloadSpace()) {
                        DownloadState.setStatus("Not enough free space (150 MB required)")
                        return@Button
                    }
                    val urls = UrlNormalizer.extractUrls(raw)
                    if (urls.isEmpty()) {
                        DownloadState.setStatus("Please enter a valid http(s) URL")
                        return@Button
                    }
                    startDownloadRequest(
                        DownloadRequest(
                            urls = urls,
                            mode = selectedMode,
                            quality = selectedQuality,
                            allowPlaylist = playlistEnabled && effectivePlatform == "YouTube",
                            trimStart = trimStart.trim(),
                            trimEnd = trimEnd.trim(),
                            compress = compressEnabled,
                            duplicatePolicy = duplicatePolicy,
                            crawlDepth = crawlDepth,
                            crawlMaxPages = crawlMaxPages
                        )
                    )
                },
                enabled = !isRunning,
                modifier = Modifier.weight(1f)
            ) {
                Text("Download")
            }

            OutlinedButton(
                onClick = {
                    DownloadService.cancel(context)
                },
                enabled = isRunning,
                modifier = Modifier.weight(1f)
            ) {
                Text("Cancel")
            }
        }

        if (isRunning || progress > 0f) {
            LinearProgressIndicator(
                progress = { progress },
                modifier = Modifier.fillMaxWidth()
            )
            Text(
                text = "${(progress * 100).toInt()}% - $statusText",
                style = MaterialTheme.typography.bodyMedium
            )
        } else {
            Text(
                text = statusText,
                style = MaterialTheme.typography.bodyMedium
            )
        }

        if (queue.isNotEmpty()) {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    val finishedCount = queue.count { QueueItem.isTerminal(it.status) }
                    Text(
                        text = "Download Queue ($finishedCount/${queue.size})",
                        style = MaterialTheme.typography.titleSmall
                    )
                    queue.forEach { item ->
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = item.url,
                                        style = MaterialTheme.typography.bodySmall,
                                        maxLines = 1
                                    )
                                    val statusLabel = when (item.status) {
                                        QueueItem.STATUS_PENDING -> "Pending"
                                        QueueItem.STATUS_RUNNING -> "Running"
                                        QueueItem.STATUS_COMPLETED -> "Completed"
                                        QueueItem.STATUS_FAILED -> "Failed"
                                        QueueItem.STATUS_CANCELLED -> "Cancelled"
                                        else -> item.status
                                    }
                                    Text(
                                        text = statusLabel,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = when (item.status) {
                                            QueueItem.STATUS_FAILED -> MaterialTheme.colorScheme.error
                                            else -> MaterialTheme.colorScheme.onSurfaceVariant
                                        }
                                    )
                                }
                                if (!QueueItem.isTerminal(item.status)) {
                                    TextButton(
                                        onClick = {
                                            DownloadService.cancelItem(context, item.id)
                                        }
                                    ) {
                                        Text("Cancel")
                                    }
                                }
                            }
                            if (item.status == QueueItem.STATUS_RUNNING) {
                                LinearProgressIndicator(
                                    progress = { item.progress.coerceIn(0f, 1f) },
                                    modifier = Modifier.fillMaxWidth()
                                )
                                Text(
                                    text = "${(item.progress.coerceIn(0f, 1f) * 100).toInt()}%",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            if (item.error.isNotBlank() && item.status == QueueItem.STATUS_FAILED) {
                                Text(
                                    text = item.error,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.error
                                )
                            }
                        }
                    }
                }
            }
        }

        OutlinedButton(
            onClick = {
                BreadcrumbTracker.record("update_ytdlp_tap")
                scope.launch {
                    DownloadState.setStatus("Updating yt-dlp...")
                    try {
                        withContext(Dispatchers.IO) {
                            DownloadEngine.updateYoutubeDL(context)
                        }
                        BreadcrumbTracker.record("update_ytdlp_success")
                        DownloadState.setStatus("yt-dlp updated")
                    } catch (e: Exception) {
                        val msg = e.message ?: "Update failed"
                        BreadcrumbTracker.record("update_ytdlp_error")
                        val latestErrors = withContext(Dispatchers.IO) {
                            AppLogger.reportError("Update yt-dlp failed", e, urlText)
                            AppLogger.getLastErrors(5)
                        }
                        DownloadState.setErrors(latestErrors)
                        DownloadState.setStatus("Update error: $msg")
                    }
                }
            },
            enabled = !isRunning,
            modifier = Modifier.fillMaxWidth()
        ) {
            Text("Update yt-dlp")
        }

        if (errors.isNotEmpty()) {
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                text = "Recent Errors:",
                style = MaterialTheme.typography.titleSmall
            )
            errors.forEach { err ->
                Text(
                    text = "• $err",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error
                )
            }
        }

        Spacer(modifier = Modifier.height(8.dp))
        OutlinedButton(
            onClick = { showHistory = !showHistory },
            modifier = Modifier.fillMaxWidth()
        ) {
            Text(if (showHistory) "Hide History (${history.size})" else "Show History (${history.size})")
        }

        if (showHistory) {
            if (history.isEmpty()) {
                Text(
                    text = "No history yet",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            } else {
                history.forEach { entry ->
                    Card(modifier = Modifier.fillMaxWidth()) {
                        Column(
                            modifier = Modifier.padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Text(
                                text = entry.title.ifBlank { entry.url },
                                style = MaterialTheme.typography.titleSmall,
                                maxLines = 2
                            )
                            val statusLabel = when (entry.status) {
                                DownloadHistory.STATUS_COMPLETED -> "Completed"
                                DownloadHistory.STATUS_FAILED -> "Failed"
                                DownloadHistory.STATUS_SKIPPED -> "Skipped"
                                else -> entry.status
                            }
                            val meta = buildList {
                                if (entry.platform.isNotBlank()) add(entry.platform)
                                add(statusLabel)
                                if (entry.sizeBytes > 0L) add(formatSize(entry.sizeBytes))
                                add(formatTimestamp(entry.timestamp))
                            }.joinToString(" • ")
                            Text(
                                text = meta,
                                style = MaterialTheme.typography.bodySmall,
                                color = if (entry.status == DownloadHistory.STATUS_FAILED) {
                                    MaterialTheme.colorScheme.error
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                }
                            )
                            FlowRow(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                if (entry.uri.isNotBlank()) {
                                    TextButton(onClick = { DownloadHistory.openEntry(context, entry) }) {
                                        Text("Open")
                                    }
                                    TextButton(onClick = { DownloadHistory.shareEntry(context, entry) }) {
                                        Text("Share")
                                    }
                                }
                                if (entry.platform == "WebPage" &&
                                    entry.uri.isNotBlank() &&
                                    entry.status == DownloadHistory.STATUS_COMPLETED
                                ) {
                                    TextButton(
                                        onClick = { OfflineViewerActivity.start(context, entry.uri) }
                                    ) {
                                        Text("View Offline")
                                    }
                                    TextButton(
                                        onClick = {
                                            if (zippingEntryId == null) {
                                                zippingEntryId = entry.id
                                                scope.launch {
                                                    try {
                                                        val zipUri = withContext(Dispatchers.IO) {
                                                            WebPageArchiver.exportZip(
                                                                context,
                                                                Uri.parse(entry.uri)
                                                            )
                                                        }
                                                        val zipTitle = "${entry.title.ifBlank { "archive" }}.zip"
                                                        val shared = DownloadHistory.shareEntry(
                                                            context,
                                                            entry.copy(uri = zipUri.toString(), title = zipTitle)
                                                        )
                                                        if (!shared) {
                                                            DownloadState.setStatus(
                                                                "ZIP saved to Documents/MediaDownloader_WebPages"
                                                            )
                                                        }
                                                    } catch (e: Exception) {
                                                        AppLogger.reportError("ZIP export failed", e, entry.url)
                                                        DownloadState.setStatus(
                                                            "ZIP export failed: ${e.message ?: "unknown error"}"
                                                        )
                                                    } finally {
                                                        zippingEntryId = null
                                                    }
                                                }
                                            }
                                        },
                                        enabled = zippingEntryId == null
                                    ) {
                                        Text(if (zippingEntryId == entry.id) "Exporting..." else "Export ZIP")
                                    }
                                }
                                if (entry.status == DownloadHistory.STATUS_FAILED) {
                                    TextButton(
                                        onClick = {
                                            val raw = entry.url.trim()
                                            if (raw.isNotBlank()) {
                                                val mode = DownloadMode.entries.firstOrNull { it.name == entry.mode }
                                                    ?: selectedMode
                                                startDownloadRequest(
                                                    DownloadRequest(
                                                        urls = listOf(raw),
                                                        mode = mode,
                                                        quality = selectedQuality,
                                                        allowPlaylist = false,
                                                        trimStart = trimStart.trim(),
                                                        trimEnd = trimEnd.trim(),
                                                        compress = compressEnabled,
                                                        duplicatePolicy = duplicatePolicy,
                                                        crawlDepth = crawlDepth,
                                                        crawlMaxPages = crawlMaxPages
                                                    )
                                                )
                                            }
                                        },
                                        enabled = !isRunning
                                    ) {
                                        Text("Retry")
                                    }
                                }
                                TextButton(onClick = { deleteTarget = entry }) {
                                    Text("Delete")
                                }
                            }
                        }
                    }
                }
                TextButton(
                    onClick = {
                        scope.launch {
                            withContext(Dispatchers.IO) { DownloadHistory.clear(context) }
                            DownloadState.setHistory(emptyList())
                        }
                    },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("Clear history")
                }
            }
        }
    }

    if (showCookiesDialog) {
        AlertDialog(
            onDismissRequest = { showCookiesDialog = false },
            title = { Text("Cookies") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = "Paste cookies.txt content or import a .txt file. Used for downloads and previews only when enabled. Cookies are a Pro feature.",
                        style = MaterialTheme.typography.bodySmall
                    )
                    Text(
                        text = if (cookiesSize > 0L) {
                            "Saved: ${formatSize(cookiesSize)}"
                        } else {
                            "No cookies saved"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Box(modifier = Modifier.fillMaxWidth()) {
                        OutlinedTextField(
                            value = cookiesText,
                            onValueChange = { if (isPro) cookiesText = it },
                            label = { ProLabel("cookies.txt content", !isPro) },
                            readOnly = !isPro,
                            modifier = Modifier.fillMaxWidth(),
                            minLines = 4,
                            maxLines = 8
                        )
                        if (!isPro) {
                            Box(
                                modifier = Modifier
                                    .matchParentSize()
                                    .clickable { showUpgradeDialog(Feature.COOKIES, "") }
                            )
                        }
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "Enable cookies",
                            modifier = Modifier.weight(1f),
                            style = MaterialTheme.typography.bodyMedium
                        )
                        Switch(
                            checked = cookiesEnabled,
                            onCheckedChange = { checked ->
                                if (!isPro && checked) {
                                    showUpgradeDialog(Feature.COOKIES, "")
                                } else {
                                    scope.launch {
                                        withContext(Dispatchers.IO) {
                                            CookiesManager.setEnabled(context, checked)
                                        }
                                        refreshCookies()
                                    }
                                }
                            },
                            enabled = cookiesSize > 0L && (isPro || cookiesEnabled)
                        )
                    }
                    if (cookiesMessage.isNotBlank()) {
                        Text(
                            text = cookiesMessage,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            },
            confirmButton = {
                Row {
                    TextButton(
                        onClick = {
                            if (!isPro) {
                                showUpgradeDialog(Feature.COOKIES, "")
                            } else {
                                val content = cookiesText
                                scope.launch {
                                    try {
                                        withContext(Dispatchers.IO) {
                                            CookiesManager.save(context, content)
                                        }
                                        cookiesText = ""
                                        cookiesMessage = "Cookies saved"
                                        refreshCookies()
                                    } catch (e: Exception) {
                                        AppLogger.reportError("Cookies save failed", e)
                                        cookiesMessage = "Save failed: ${e.message ?: "unknown error"}"
                                    }
                                }
                            }
                        },
                        enabled = !isPro || cookiesText.isNotBlank()
                    ) {
                        Text("Save")
                    }
                    TextButton(onClick = { showCookiesDialog = false }) {
                        Text("Close")
                    }
                }
            },
            dismissButton = {
                Row {
                    TextButton(
                        onClick = {
                            if (!isPro) {
                                showUpgradeDialog(Feature.COOKIES, "")
                            } else {
                                cookiesImporter.launch(arrayOf("text/plain", "*/*"))
                            }
                        }
                    ) {
                        Text("Import .txt")
                    }
                    TextButton(
                        onClick = {
                            scope.launch {
                                withContext(Dispatchers.IO) { CookiesManager.clear(context) }
                                cookiesText = ""
                                cookiesMessage = "Cookies cleared"
                                refreshCookies()
                            }
                        }
                    ) {
                        Text("Clear")
                    }
                }
            }
        )
    }

    deleteTarget?.let { target ->
        AlertDialog(
            onDismissRequest = { deleteTarget = null },
            title = { Text("Delete history entry?") },
            text = {
                val base = "Remove \"${target.title.ifBlank { target.url }}\" from history."
                Text(
                    if (target.uri.isNotBlank()) "$base You can also delete the saved file." else base
                )
            },
            confirmButton = {
                Row {
                    if (target.uri.isNotBlank()) {
                        TextButton(onClick = { deleteHistoryEntry(target, true) }) {
                            Text("Delete file too")
                        }
                    }
                    TextButton(onClick = { deleteHistoryEntry(target, false) }) {
                        Text("Remove entry")
                    }
                }
            },
            dismissButton = {
                TextButton(onClick = { deleteTarget = null }) {
                    Text("Cancel")
                }
            }
        )
    }

    if (showLegal) {
        LegalInfoDialog(onDismiss = { showLegal = false })
    }

    if (showUpgrade) {
        UpgradeDialog(
            feature = upgradeFeature,
            message = upgradeMessage,
            onDismiss = {
                showUpgrade = false
                upgradeFeature = null
                upgradeMessage = ""
            }
        )
    }

    if (showSettings) {
        SettingsDialog(
            initial = settings,
            isRunning = isRunning,
            isPro = isPro,
            onRequestUpgrade = { feature ->
                showSettings = false
                showUpgradeDialog(feature, "")
            },
            onDismiss = { showSettings = false },
            onSave = { updated ->
                settings = updated
                showSettings = false
                AppSettings.save(context, updated)
                if (!updated.errorReportingEnabled) {
                    CrashAndErrorReporter.clearQueue(context)
                    CrashAndErrorReporter.clearTargetUrl()
                    BreadcrumbTracker.clear()
                } else {
                    CrashAndErrorReporter.flushIfNeeded(context)
                }
            }
        )
    }
}

private enum class PreviewUrlState {
    Empty,
    Invalid,
    Multiple,
    Ready
}

@Composable
private fun SectionCard(
    title: String,
    content: @Composable ColumnScope.() -> Unit
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.30f)
        )
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleSmall
            )
            content()
        }
    }
}

private fun formatDuration(seconds: Long): String {
    val total = seconds.coerceAtLeast(0L)
    val hours = total / 3600
    val minutes = (total % 3600) / 60
    val secs = total % 60
    return if (hours > 0) {
        String.format(Locale.US, "%d:%02d:%02d", hours, minutes, secs)
    } else {
        String.format(Locale.US, "%02d:%02d", minutes, secs)
    }
}

private fun formatSize(bytes: Long): String {
    if (bytes <= 0L) return "—"
    val kb = 1024.0
    val mb = kb * 1024.0
    val gb = mb * 1024.0
    return when {
        bytes >= gb -> String.format(Locale.US, "%.2f GB", bytes / gb)
        bytes >= mb -> String.format(Locale.US, "%.1f MB", bytes / mb)
        bytes >= kb -> String.format(Locale.US, "%.1f KB", bytes / kb)
        else -> "$bytes B"
    }
}

private fun formatTimestamp(timestamp: Long): String {
    return try {
        SimpleDateFormat("MMM d, HH:mm", Locale.getDefault()).format(Date(timestamp))
    } catch (_: Exception) {
        ""
    }
}

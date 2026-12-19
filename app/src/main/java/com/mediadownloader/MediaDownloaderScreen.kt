package com.mediadownloader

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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun MediaDownloaderScreen(initialUrl: String = "") {
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val scope = rememberCoroutineScope()

    var urlText by remember { mutableStateOf(initialUrl) }
    var selectedPlatform by remember { mutableStateOf("Auto") }
    var selectedMode by remember { mutableStateOf(DownloadMode.TIKTOK_BEST) }
    var selectedQuality by remember { mutableStateOf("Best") }
    var playlistEnabled by remember { mutableStateOf(false) }
    var trimStart by remember { mutableStateOf("") }
    var trimEnd by remember { mutableStateOf("") }
    var compressEnabled by remember { mutableStateOf(false) }
    var isRunning by remember { mutableStateOf(false) }
    var progress by remember { mutableFloatStateOf(0f) }
    var statusText by remember { mutableStateOf("Ready") }
    var currentProcessId by remember { mutableStateOf<String?>(null) }
    var activeJob by remember { mutableStateOf<Job?>(null) }
    var errors by remember { mutableStateOf(emptyList<String>()) }

    LaunchedEffect(initialUrl) {
        if (initialUrl.isNotBlank()) urlText = initialUrl
    }

    LaunchedEffect(Unit) {
        errors = withContext(Dispatchers.IO) { AppLogger.getLastErrors(5) }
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
                "Thumbnail" to DownloadMode.THUMBNAIL
            )
            "YouTube" -> listOf(
                "Best Video" to DownloadMode.YOUTUBE_BEST,
                "Audio MP3" to DownloadMode.YOUTUBE_MP3,
                "Audio M4A" to DownloadMode.YOUTUBE_M4A,
                "Thumbnail" to DownloadMode.THUMBNAIL
            )
            "Facebook" -> listOf(
                "Best Video" to DownloadMode.FACEBOOK_BEST,
                "Thumbnail" to DownloadMode.THUMBNAIL
            )
            "WebPage" -> listOf(
                "Complete (HTML+Assets)" to DownloadMode.WEBPAGE_COMPLETE,
                "HTML Only" to DownloadMode.WEBPAGE_HTML
            )
            else -> listOf(
                "Best Video" to DownloadMode.YOUTUBE_BEST,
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
        selectedMode == DownloadMode.YOUTUBE_BEST ||
        selectedMode == DownloadMode.FACEBOOK_BEST

    DisposableEffect(Unit) {
        onDispose {
            if (activeJob?.isActive == true) {
                currentProcessId?.let { DownloadEngine.cancel(it) }
                activeJob?.cancel()
            }
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .statusBarsPadding()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text(
            text = "Media Downloader",
            style = MaterialTheme.typography.headlineMedium
        )

        OutlinedTextField(
            value = urlText,
            onValueChange = { urlText = it },
            label = { Text("Paste URL or shared text") },
            modifier = Modifier.fillMaxWidth(),
            singleLine = false,
            maxLines = 3
        )

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            OutlinedButton(
                onClick = {
                    val clip = clipboard.getText()?.text
                    if (!clip.isNullOrBlank()) urlText = clip
                },
                modifier = Modifier.weight(1f)
            ) {
                Text("Paste")
            }
            OutlinedButton(
                onClick = {
                    urlText = ""
                    statusText = "Ready"
                    progress = 0f
                },
                modifier = Modifier.weight(1f)
            ) {
                Text("Clear")
            }
        }

        Text(
            text = "Platform",
            style = MaterialTheme.typography.labelLarge
        )
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            listOf("Auto", "TikTok", "YouTube", "Facebook", "WebPage").forEach { label ->
                FilterChip(
                    selected = selectedPlatform == label,
                    onClick = { selectedPlatform = label },
                    label = { Text(label) }
                )
            }
        }

        Text(
            text = "Quality / Mode",
            style = MaterialTheme.typography.labelLarge
        )
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            modeOptions.forEach { (label, mode) ->
                FilterChip(
                    selected = selectedMode == mode,
                    onClick = { selectedMode = mode },
                    label = { Text(label) }
                )
            }
        }

        if (isVideoMode) {
            Text(
                text = "Quality",
                style = MaterialTheme.typography.labelLarge
            )
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                listOf("Best", "1080p", "720p", "480p").forEach { quality ->
                    FilterChip(
                        selected = selectedQuality == quality,
                        onClick = { selectedQuality = quality },
                        label = { Text(quality) }
                    )
                }
            }
            Text(
                text = "Trim (optional)",
                style = MaterialTheme.typography.labelLarge
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedTextField(
                    value = trimStart,
                    onValueChange = { trimStart = it },
                    label = { Text("Start") },
                    placeholder = { Text("00:00:10") },
                    singleLine = true,
                    modifier = Modifier.weight(1f)
                )
                OutlinedTextField(
                    value = trimEnd,
                    onValueChange = { trimEnd = it },
                    label = { Text("End") },
                    placeholder = { Text("00:01:00") },
                    singleLine = true,
                    modifier = Modifier.weight(1f)
                )
            }
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                FilterChip(
                    selected = compressEnabled,
                    onClick = { compressEnabled = !compressEnabled },
                    label = { Text("Compress") }
                )
            }
        }

        if (effectivePlatform == "YouTube") {
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                FilterChip(
                    selected = playlistEnabled,
                    onClick = { playlistEnabled = !playlistEnabled },
                    label = { Text("Playlist") }
                )
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Button(
                onClick = {
                    val raw = urlText.trim()
                    if (raw.isBlank()) {
                        statusText = "Please enter a URL first"
                        return@Button
                    }
                    if (!StorageHelper.hasEnoughSpace(context.cacheDir)) {
                        statusText = "Not enough free space (500 MB required)"
                        return@Button
                    }
                    val urls = UrlNormalizer.extractUrls(raw).ifEmpty { listOf(raw) }
                    val processId = UUID.randomUUID().toString()
                    val modeToRun = selectedMode
                    val qualityToRun = selectedQuality
                    val playlistToRun = playlistEnabled && effectivePlatform == "YouTube"
                    val trimStartToRun = trimStart.trim()
                    val trimEndToRun = trimEnd.trim()
                    val compressToRun = compressEnabled
                    currentProcessId = processId
                    isRunning = true
                    progress = 0f
                    statusText = if (urls.size > 1) "[1/${urls.size}] Starting..." else "Starting..."

                    val job = scope.launch {
                        var failed = 0
                        try {
                            urls.forEachIndexed { index, rawUrl ->
                                if (!isActive || currentProcessId != processId) return@launch
                                val prefix = if (urls.size > 1) "[${index + 1}/${urls.size}] " else ""
                                withContext(Dispatchers.Main) {
                                    if (currentProcessId == processId) statusText = "${prefix}Starting..."
                                }
                                try {
                                    withContext(Dispatchers.IO) {
                                        val normalized = UrlNormalizer.normalize(rawUrl)
                                        when (modeToRun) {
                                            DownloadMode.WEBPAGE_COMPLETE -> {
                                                withContext(Dispatchers.Main) {
                                                    if (currentProcessId == processId) statusText = "${prefix}Saving complete webpage..."
                                                }
                                                WebPageArchiver.saveComplete(context, normalized)
                                                withContext(Dispatchers.Main) {
                                                    if (currentProcessId == processId) {
                                                        progress = (index + 1f) / urls.size
                                                        statusText = "${prefix}Saved to Documents/MediaDownloader_WebPages"
                                                    }
                                                }
                                            }
                                            DownloadMode.WEBPAGE_HTML -> {
                                                withContext(Dispatchers.Main) {
                                                    if (currentProcessId == processId) statusText = "${prefix}Saving HTML..."
                                                }
                                                WebPageArchiver.saveHtmlOnly(context, normalized)
                                                withContext(Dispatchers.Main) {
                                                    if (currentProcessId == processId) {
                                                        progress = (index + 1f) / urls.size
                                                        statusText = "${prefix}HTML saved to Documents/MediaDownloader_WebPages"
                                                    }
                                                }
                                            }
                                            else -> {
                                                DownloadEngine.download(
                                                    context = context,
                                                    url = normalized,
                                                    mode = modeToRun,
                                                    processId = processId,
                                                    quality = qualityToRun,
                                                    allowPlaylist = playlistToRun,
                                                    trimStart = trimStartToRun,
                                                    trimEnd = trimEndToRun,
                                                    compress = compressToRun
                                                ) { p, line ->
                                                    scope.launch(Dispatchers.Main) {
                                                        if (currentProcessId == processId) {
                                                            progress = (index + p) / urls.size
                                                            statusText = "$prefix${line.take(80)}"
                                                        }
                                                    }
                                                }
                                                withContext(Dispatchers.Main) {
                                                    if (currentProcessId == processId) {
                                                        progress = (index + 1f) / urls.size
                                                        statusText = "${prefix}${if (modeToRun == DownloadMode.THUMBNAIL) "Thumbnail saved!" else "Download completed!"}"
                                                    }
                                                }
                                            }
                                        }
                                    }
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (e: Exception) {
                                    if (!isActive || currentProcessId != processId) return@launch
                                    failed++
                                    val msg = e.message ?: "Unknown error"
                                    errors = withContext(Dispatchers.IO) {
                                        AppLogger.log("$rawUrl: $msg")
                                        AppLogger.getLastErrors(5)
                                    }
                                    withContext(Dispatchers.Main) {
                                        if (currentProcessId == processId) statusText = "${prefix}Error: $msg"
                                    }
                                }
                            }
                            withContext(Dispatchers.Main) {
                                if (currentProcessId == processId) {
                                    if (failed == 0) {
                                        progress = 1f
                                        if (urls.size > 1) statusText = "All ${urls.size} downloads completed!"
                                    } else if (urls.size > 1) {
                                        progress = 1f
                                        statusText = "Finished with $failed error(s)"
                                    }
                                }
                            }
                        } finally {
                            if (currentProcessId == processId) {
                                isRunning = false
                                activeJob = null
                                currentProcessId = null
                            }
                        }
                    }
                    activeJob = job
                },
                enabled = !isRunning,
                modifier = Modifier.weight(1f)
            ) {
                Text("Download")
            }

            OutlinedButton(
                onClick = {
                    currentProcessId?.let { DownloadEngine.cancel(it) }
                    activeJob?.cancel()
                    activeJob = null
                    isRunning = false
                    currentProcessId = null
                    statusText = "Cancelled"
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

        OutlinedButton(
            onClick = {
                scope.launch {
                    statusText = "Updating yt-dlp..."
                    try {
                        withContext(Dispatchers.IO) {
                            DownloadEngine.updateYoutubeDL(context)
                        }
                        statusText = "yt-dlp updated"
                    } catch (e: Exception) {
                        val msg = e.message ?: "Update failed"
                        errors = withContext(Dispatchers.IO) {
                            AppLogger.log(msg)
                            AppLogger.getLastErrors(5)
                        }
                        statusText = "Update error: $msg"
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
    }
}

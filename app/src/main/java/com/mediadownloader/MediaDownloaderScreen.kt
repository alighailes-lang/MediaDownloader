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
            else -> "YouTube"
        }
    }

    val modeOptions: List<Pair<String, DownloadMode>> = remember(effectivePlatform) {
        when (effectivePlatform) {
            "TikTok" -> listOf(
                "Best Video" to DownloadMode.TIKTOK_BEST,
                "Split Video (90s+)" to DownloadMode.TIKTOK_SPLIT
            )
            "YouTube" -> listOf(
                "Best Video" to DownloadMode.YOUTUBE_BEST,
                "Audio MP3" to DownloadMode.YOUTUBE_MP3,
                "Audio M4A" to DownloadMode.YOUTUBE_M4A
            )
            "Facebook" -> listOf(
                "Best Video" to DownloadMode.FACEBOOK_BEST
            )
            "WebPage" -> listOf(
                "Complete (HTML+Assets)" to DownloadMode.WEBPAGE_COMPLETE,
                "HTML Only" to DownloadMode.WEBPAGE_HTML
            )
            else -> listOf(
                "Best Video" to DownloadMode.YOUTUBE_BEST
            )
        }
    }

    LaunchedEffect(modeOptions) {
        if (modeOptions.none { it.second == selectedMode }) {
            selectedMode = modeOptions.first().second
        }
    }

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
                    val processId = UUID.randomUUID().toString()
                    val modeToRun = selectedMode
                    currentProcessId = processId
                    isRunning = true
                    progress = 0f
                    statusText = "Starting..."

                    val job = scope.launch {
                        try {
                            withContext(Dispatchers.IO) {
                                val extracted = UrlNormalizer.extractUrls(raw).firstOrNull() ?: raw
                                val normalized = UrlNormalizer.normalize(extracted)

                                when (modeToRun) {
                                    DownloadMode.WEBPAGE_COMPLETE -> {
                                        withContext(Dispatchers.Main) {
                                            if (currentProcessId == processId) statusText = "Saving complete webpage..."
                                        }
                                        WebPageArchiver.saveComplete(context, normalized)
                                        withContext(Dispatchers.Main) {
                                            if (currentProcessId == processId) {
                                                progress = 1f
                                                statusText = "Saved to Documents/MediaDownloader_WebPages"
                                            }
                                        }
                                    }
                                    DownloadMode.WEBPAGE_HTML -> {
                                        withContext(Dispatchers.Main) {
                                            if (currentProcessId == processId) statusText = "Saving HTML..."
                                        }
                                        WebPageArchiver.saveHtmlOnly(context, normalized)
                                        withContext(Dispatchers.Main) {
                                            if (currentProcessId == processId) {
                                                progress = 1f
                                                statusText = "HTML saved to Documents/MediaDownloader_WebPages"
                                            }
                                        }
                                    }
                                    else -> {
                                        DownloadEngine.download(
                                            context = context,
                                            url = normalized,
                                            mode = modeToRun,
                                            processId = processId
                                        ) { p, line ->
                                            scope.launch(Dispatchers.Main) {
                                                if (currentProcessId == processId) {
                                                    progress = p
                                                    statusText = line.take(80)
                                                }
                                            }
                                        }
                                        withContext(Dispatchers.Main) {
                                            if (currentProcessId == processId) {
                                                progress = 1f
                                                statusText = "Download completed!"
                                            }
                                        }
                                    }
                                }
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            if (currentProcessId == processId) {
                                val msg = e.message ?: "Unknown error"
                                errors = withContext(Dispatchers.IO) {
                                    AppLogger.log(msg)
                                    AppLogger.getLastErrors(5)
                                }
                                statusText = "Error: $msg"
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

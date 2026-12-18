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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MediaDownloaderScreen(initialUrl: String = "") {
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val scope = rememberCoroutineScope()

    var urlText by remember { mutableStateOf(initialUrl) }
    var selectedPlatform by remember { mutableStateOf("Auto") }
    var isRunning by remember { mutableStateOf(false) }
    var progress by remember { mutableFloatStateOf(0f) }
    var statusText by remember { mutableStateOf("Ready") }
    var currentProcessId by remember { mutableStateOf<String?>(null) }
    var errors by remember { mutableStateOf(emptyList<String>()) }

    LaunchedEffect(initialUrl) {
        if (initialUrl.isNotBlank()) urlText = initialUrl
    }

    LaunchedEffect(Unit) {
        errors = AppLogger.getLastErrors(5)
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

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            listOf("Auto", "TikTok", "YouTube", "WebPage").forEach { label ->
                FilterChip(
                    selected = selectedPlatform == label,
                    onClick = { selectedPlatform = label },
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
                    val processId = UUID.randomUUID().toString()
                    currentProcessId = processId
                    isRunning = true
                    progress = 0f
                    statusText = "Starting..."

                    scope.launch {
                        try {
                            withContext(Dispatchers.IO) {
                                val extracted = UrlNormalizer.extractUrls(raw).firstOrNull() ?: raw
                                val normalized = UrlNormalizer.normalize(extracted)

                                if (selectedPlatform == "WebPage") {
                                    withContext(Dispatchers.Main) {
                                        statusText = "Saving webpage..."
                                    }
                                    WebPageArchiver.saveComplete(normalized)
                                    withContext(Dispatchers.Main) {
                                        progress = 1f
                                        statusText = "Saved to Documents/MediaDownloader_WebPages"
                                    }
                                } else {
                                    val mode = when (selectedPlatform) {
                                        "TikTok" -> DownloadMode.TIKTOK_BEST
                                        "YouTube" -> DownloadMode.YOUTUBE_BEST
                                        else -> when (UrlNormalizer.detectPlatform(normalized)) {
                                            Platform.TIKTOK -> DownloadMode.TIKTOK_BEST
                                            Platform.FACEBOOK -> DownloadMode.FACEBOOK_BEST
                                            else -> DownloadMode.YOUTUBE_BEST
                                        }
                                    }
                                    DownloadEngine.download(
                                        context = context,
                                        url = normalized,
                                        mode = mode,
                                        processId = processId
                                    ) { p, line ->
                                        scope.launch(Dispatchers.Main) {
                                            progress = p
                                            statusText = line.take(80)
                                        }
                                    }
                                    withContext(Dispatchers.Main) {
                                        progress = 1f
                                        statusText = "Download completed!"
                                    }
                                }
                            }
                        } catch (e: Exception) {
                            val msg = e.message ?: "Unknown error"
                            AppLogger.log(msg)
                            errors = AppLogger.getLastErrors(5)
                            statusText = "Error: $msg"
                        } finally {
                            isRunning = false
                            currentProcessId = null
                        }
                    }
                },
                enabled = !isRunning,
                modifier = Modifier.weight(1f)
            ) {
                Text("Download")
            }

            OutlinedButton(
                onClick = {
                    currentProcessId?.let { DownloadEngine.cancel(it) }
                    isRunning = false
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
                        AppLogger.log(msg)
                        errors = AppLogger.getLastErrors(5)
                        statusText = "Update error: $msg"
                    }
                }
            },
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

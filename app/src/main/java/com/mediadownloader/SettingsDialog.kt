package com.mediadownloader

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SettingsDialog(
    initial: AppSettings,
    isRunning: Boolean,
    isPro: Boolean,
    onRequestUpgrade: (Feature) -> Unit,
    onDismiss: () -> Unit,
    onSave: (AppSettings) -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var wifiOnly by remember(initial) { mutableStateOf(initial.wifiOnly) }
    var autoPreview by remember(initial) { mutableStateOf(initial.autoPreview) }
    var concurrentDownloads by remember(initial) { mutableStateOf(initial.concurrentDownloads) }
    var downloadSubtitles by remember(initial) { mutableStateOf(initial.downloadSubtitles) }
    var subtitleLangs by remember(initial) { mutableStateOf(initial.subtitleLangs) }
    var embedAudioMetadata by remember(initial) { mutableStateOf(initial.embedAudioMetadata) }
    var crawlExcludePaths by remember(initial) { mutableStateOf(initial.crawlExcludePaths) }
    var errorReportingEnabled by remember(initial) { mutableStateOf(initial.errorReportingEnabled) }
    var clearingCache by remember { mutableStateOf(false) }
    var cacheMessage by remember { mutableStateOf("") }
    var freeSpace by remember { mutableStateOf(StorageHelper.availableDownloadBytes()) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Settings") },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 560.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "Plan: ${if (isPro) "Pro" else "Free"}",
                        modifier = Modifier.weight(1f),
                        style = MaterialTheme.typography.titleSmall
                    )
                    if (isPro) ProBadge()
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "Wi-Fi only",
                        modifier = Modifier.weight(1f),
                        style = MaterialTheme.typography.bodyMedium
                    )
                    Switch(checked = wifiOnly, onCheckedChange = { wifiOnly = it })
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "Auto preview",
                        modifier = Modifier.weight(1f),
                        style = MaterialTheme.typography.bodyMedium
                    )
                    Switch(checked = autoPreview, onCheckedChange = { autoPreview = it })
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Share error reports",
                            style = MaterialTheme.typography.bodyMedium
                        )
                        Text(
                            text = "Sanitized crash reports and action breadcrumbs; queued offline.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(
                        checked = errorReportingEnabled,
                        onCheckedChange = { errorReportingEnabled = it }
                    )
                }

                Text("Concurrent downloads", style = MaterialTheme.typography.labelLarge)
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    val selectedConcurrency = if (isPro) concurrentDownloads else 1
                    listOf(1, 2, 3).forEach { count ->
                        val locked = count > 1 && !isPro
                        FilterChip(
                            selected = selectedConcurrency == count,
                            onClick = {
                                if (locked) {
                                    onRequestUpgrade(Feature.CONCURRENT_DOWNLOADS)
                                } else {
                                    concurrentDownloads = count
                                }
                            },
                            label = { ProLabel("$count", locked) }
                        )
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "Download subtitles",
                        modifier = Modifier.weight(1f),
                        style = MaterialTheme.typography.bodyMedium
                    )
                    if (!isPro) ProBadge()
                    Switch(
                        checked = downloadSubtitles && isPro,
                        onCheckedChange = {
                            if (isPro) {
                                downloadSubtitles = it
                            } else {
                                onRequestUpgrade(Feature.SUBTITLES)
                            }
                        }
                    )
                }
                OutlinedTextField(
                    value = subtitleLangs,
                    onValueChange = { if (isPro) subtitleLangs = it },
                    label = { Text("Subtitle languages") },
                    placeholder = { Text("ar,en") },
                    singleLine = true,
                    readOnly = !isPro,
                    enabled = downloadSubtitles && isPro,
                    modifier = Modifier.fillMaxWidth()
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "Embed audio metadata",
                        modifier = Modifier.weight(1f),
                        style = MaterialTheme.typography.bodyMedium
                    )
                    Switch(
                        checked = embedAudioMetadata,
                        onCheckedChange = { embedAudioMetadata = it }
                    )
                }

                Box(modifier = Modifier.fillMaxWidth()) {
                    OutlinedTextField(
                        value = crawlExcludePaths,
                        onValueChange = { if (isPro) crawlExcludePaths = it },
                        label = { ProLabel("Crawl exclude paths", !isPro) },
                        placeholder = { Text("/login,/ads") },
                        singleLine = false,
                        maxLines = 2,
                        readOnly = !isPro,
                        modifier = Modifier.fillMaxWidth()
                    )
                    if (!isPro) {
                        Box(
                            modifier = Modifier
                                .matchParentSize()
                                .clickable { onRequestUpgrade(Feature.WEBPAGE_CRAWL) }
                        )
                    }
                }

                if (BuildConfig.DEBUG) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Pro mode (debug)",
                                style = MaterialTheme.typography.bodyMedium
                            )
                            Text(
                                text = "Debug builds only",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Switch(
                            checked = isPro,
                            onCheckedChange = { ProManager.setPro(context, it) }
                        )
                    }
                }

                Text(
                    text = "Free storage: ${formatBytes(freeSpace)}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                OutlinedButton(
                    onClick = {
                        clearingCache = true
                        scope.launch {
                            val (freed, available) = withContext(Dispatchers.IO) {
                                val cleared = CacheCleaner.clearTempCache(context)
                                cleared to StorageHelper.availableDownloadBytes()
                            }
                            freeSpace = available
                            cacheMessage = if (freed > 0L) {
                                "Freed ${formatBytes(freed)}"
                            } else {
                                "No temporary files to clear"
                            }
                            clearingCache = false
                        }
                    },
                    enabled = !isRunning && !clearingCache,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(if (clearingCache) "Clearing..." else "Clear Temp Cache")
                }
                if (cacheMessage.isNotBlank()) {
                    Text(
                        text = cacheMessage,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    onSave(
                        AppSettings(
                            wifiOnly = wifiOnly,
                            autoPreview = autoPreview,
                            concurrentDownloads = if (isPro) {
                                concurrentDownloads.coerceIn(1, 3)
                            } else {
                                1
                            },
                            downloadSubtitles = isPro && downloadSubtitles,
                            subtitleLangs = subtitleLangs.trim().ifBlank { "ar,en" },
                            embedAudioMetadata = embedAudioMetadata,
                            crawlExcludePaths = crawlExcludePaths.trim(),
                            errorReportingEnabled = errorReportingEnabled
                        )
                    )
                }
            ) {
                Text("Save")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancel")
            }
        }
    )
}

private fun formatBytes(bytes: Long): String {
    if (bytes <= 0L) return "0 B"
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

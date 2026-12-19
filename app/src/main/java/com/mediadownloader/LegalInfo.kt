package com.mediadownloader

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.pm.PackageInfoCompat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object LegalInfo {
    const val USAGE_DISCLAIMER =
        "Use this app only for content you have the right to download and in compliance with " +
            "applicable laws, copyright rules, and each website's terms of service. The developers " +
            "do not host or distribute content and are not responsible for how you use the app."

    const val PRIVACY_NOTE =
        "No account or cloud sync is required. Settings, download history, logs, and optional " +
            "cookies are stored locally on this device. Pro status and daily free usage are also " +
            "stored locally; purchases are not processed unless a billing provider is connected. " +
            "Cookies are sent only to sites when you enable cookies for a request. Cookie contents " +
            "and authorization headers are never written to logs, history, or diagnostics exports."

    const val ATTRIBUTIONS =
        "yt-dlp - Unlicense\n" +
            "FFmpeg - LGPL/GPL (depending on build)\n" +
            "youtubedl-android and bundled FFmpeg integration - GPL-3.0\n" +
            "AndroidX and Jetpack Compose - Apache License 2.0\n" +
            "OkHttp and Okio - Apache License 2.0\n" +
            "jsoup - MIT License\n" +
            "Full license texts and source references are available from the respective projects."
}

object DiagnosticsExporter {
    fun buildReport(context: Context, includeUrls: Boolean = false, limit: Int = 50): String {
        val packageInfo = try {
            context.packageManager.getPackageInfo(context.packageName, 0)
        } catch (_: Exception) {
            null
        }
        val versionName = packageInfo?.versionName ?: "unknown"
        val versionCode = packageInfo?.let { PackageInfoCompat.getLongVersionCode(it) } ?: 0L
        val errors = AppLogger.getLastErrors(limit)
        val timestamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
        return buildString {
            appendLine("MediaDownloader diagnostics")
            appendLine("Version: $versionName ($versionCode)")
            appendLine("Generated: $timestamp")
            appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL}")
            appendLine("Android: ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})")
            appendLine(
                if (includeUrls) {
                    "URLs: included (credentials and query strings removed)"
                } else {
                    "URLs: excluded"
                }
            )
            appendLine("Cookies and authorization headers: excluded")
            appendLine("Recent errors (${errors.size}):")
            if (errors.isEmpty()) {
                appendLine("None")
            } else {
                errors.forEach { error ->
                    appendLine("- ${LogSanitizer.sanitize(error, includeUrls = includeUrls)}")
                }
            }
        }.trimEnd()
    }

    fun copyReport(context: Context, includeUrls: Boolean = false): Boolean {
        return try {
            val report = buildReport(context, includeUrls)
            val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                ?: return false
            clipboard.setPrimaryClip(ClipData.newPlainText("MediaDownloader diagnostics", report))
            true
        } catch (_: Exception) {
            false
        }
    }
}

@Composable
fun LegalInfoDialog(onDismiss: () -> Unit) {
    val context = LocalContext.current
    var includeUrls by remember { mutableStateOf(false) }
    var statusMessage by remember { mutableStateOf("") }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("About, Licenses & Disclaimer") },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 560.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text("Usage disclaimer", style = MaterialTheme.typography.titleSmall)
                Text(LegalInfo.USAGE_DISCLAIMER, style = MaterialTheme.typography.bodySmall)

                Text("Privacy", style = MaterialTheme.typography.titleSmall)
                Text(LegalInfo.PRIVACY_NOTE, style = MaterialTheme.typography.bodySmall)

                Text("Open-source attributions", style = MaterialTheme.typography.titleSmall)
                Text(LegalInfo.ATTRIBUTIONS, style = MaterialTheme.typography.bodySmall)

                Text("Diagnostics export", style = MaterialTheme.typography.titleSmall)
                Text(
                    "Copy recent sanitized error summaries for support. Cookie contents and " +
                        "authorization headers are always removed.",
                    style = MaterialTheme.typography.bodySmall
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "Include URLs",
                        modifier = Modifier.weight(1f),
                        style = MaterialTheme.typography.bodyMedium
                    )
                    Switch(
                        checked = includeUrls,
                        onCheckedChange = {
                            includeUrls = it
                            statusMessage = ""
                        }
                    )
                }
                OutlinedButton(
                    onClick = {
                        val copied = DiagnosticsExporter.copyReport(context, includeUrls)
                        statusMessage = when {
                            !copied -> "Unable to copy diagnostics"
                            includeUrls -> "Diagnostics copied (URLs included, query strings removed)."
                            else -> "Diagnostics copied (URLs excluded)."
                        }
                    },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("Copy diagnostics")
                }
                if (statusMessage.isNotBlank()) {
                    Text(
                        text = statusMessage,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text("Close")
            }
        }
    )
}

package com.mediadownloader

import androidx.compose.foundation.BorderStyle
import androidx.foundation.semantics.isFocusTarget
import androidx.foundation.interaction.PressedInteraction
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.MeasurePolicy
import androidx.compose.ui.layout.contentPadding
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.*,
    androidx.compose.ui.text.input.*
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.textUnitSp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
fun MediaDownloaderScreen(
    initialUrl: String? = null,
    onUrlSelected: (String) -> Unit = {},
    progressCallback: (String) -> Unit = {},
    errorCallback: (String) -> Unit = {},
    updateCallback: () -> Unit = {}
) {
    var urlInput by remember { mutableStateOf(initialUrl ?? "") }
    var mode by remember { mutableStateOf(DownloadMode.YOUTUBE_BEST) }
    var status by remember { mutableStateOf("") }
    var progress by remember { mutableStateOf(0f) }
    var isCanceling by remember { mutableStateOf(false) }
    var showErrors by remember { mutableStateOf(false) }
    var errorList by remember { mutableStateOf<List<String>>(emptyList()) }

    val context = LocalContext.current
    val painter = rememberPainterResource(R.drawable.ic_launcher_foreground)

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterStart
    ) {
        Spacer(modifier = Modifier.height(16.dp))

        Text(
            text = "MediaDownloader",
            style = MaterialTheme.typography.h4,
            modifier = Modifier.align(Alignment.Start)
        )

        Spacer(modifier = Modifier.height(8.dp))

        OutlinedTextField(
            value = urlInput,
            onValueChange = { urlInput = it },
            label = { Text("URL") },
            leadingIcon = { Icon(Icons.Default.Link, contentDescription = null) },
            trailingIcon = {
                if (urlInput.isNotEmpty()) {
                    Button(
                        onClick = { urlInput = "" },
                        modifier = Modifier.padding(4.dp),
                        content = { Text("Clear") }
                    )
                } else {
                    Button(
                        onClick = { /* paste from clipboard */ },
                        modifier = Modifier.padding(4.dp),
                        content = { Text("Paste") }
                    )
                }
            },
            modifier = Modifier
                .fillMaxWidth(0.8f)
                .border(BorderStroke(1.dp, MaterialTheme.colorScheme.outline))
                .clip(shape = MaterialTheme.shapes.medium)
        )

        Spacer(modifier = Modifier.height(8.dp))

        Row(
            modifier = Modifier.fillMaxWidth(0.8f),
            horizontalArrangement = Arrangement.Center,
            verticalAlignment = Alignment.CenterVertically
        ) {
            OutlinedButton(
                onClick = { /* handle TikTok */ },
                modifier = Modifier.width(120.dp),
                content = { Text("TikTok") }
            )
            OutlinedButton(
                onClick = { /* handle YouTube */ },
                modifier = Modifier.width(120.dp),
                content = { Text("YouTube") }
            )
            OutlinedButton(
                onClick = { /* handle Facebook */ },
                modifier = Modifier.width(120.dp),
                content = { Text("Facebook") }
            )
        }

        Spacer(modifier = Modifier.height(8.dp))

        OutlinedButton(
            onClick = { downloadUrl(urlInput, mode) },
            modifier = Modifier.fillMaxWidth(0.8f),
            content = { Text("Download") }
        )

        if (isCanceling) {
            Button(
                onClick = { isCanceling = false; cancelDownload() },
                modifier = Modifier.fillMaxWidth(0.8f),
                content = { Text("Cancelling...") }
            )
        }

        Spacer(modifier = Modifier.height(8.dp))

        if (progress > 0) {
            Column(
                modifier = Modifier.fillMaxWidth(0.8f),
                verticalArrangement = Arrangement.Center
            ) {
                Text(
                    text = "Progress: ${progress.formatPercent()}",
                    style = MaterialTheme.typography.body1
                )
                CircularProgressBarRangeIndeterminate(
                    progressCap = ProgressBarRangeIndeterminateProgressCap.Round,
                    modifier = Modifier.width(48.dp).height(48.dp)
                )
            }
        }

        Spacer(modifier = Modifier.height(8.dp))

        if (showErrors) {
            OutlinedTextField(
                value = "",
                onValueChange = {},
                label = { Text("Last 5 Errors") },
                readOnly = true,
                maxLines = 3,
                modifier = Modifier
                    .fillMaxWidth(0.8f)
                    .border(BorderStroke(1.dp, Color.Red))
                    .clip(shape = MaterialTheme.shapes.medium)
            )
        }

        Spacer(modifier = Modifier.height(16.dp))

        OutlinedButton(
            onClick = { updateCallback() },
            modifier = Modifier.fillMaxWidth(0.8f),
            content = { Text("Update yt-dlp") }
        )

        Spacer(modifier = Modifier.height(16.dp))
    }
}

private fun downloadUrl(url: String, mode: DownloadMode) {
    // Background download logic
    withContext(Dispatchers.IO) {
        // Simulate download
        // In real implementation, use DownloadEngine
    }
}

private fun cancelDownload() {
    // Cancel download logic
}
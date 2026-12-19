package com.mediadownloader

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch

@Composable
fun ProBadge(modifier: Modifier = Modifier) {
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(4.dp),
        color = MaterialTheme.colorScheme.primaryContainer
    ) {
        Text(
            text = "PRO",
            modifier = Modifier.padding(horizontal = 4.dp, vertical = 1.dp),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onPrimaryContainer
        )
    }
}

@Composable
fun ProLabel(text: String, locked: Boolean) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        Text(text)
        if (locked) ProBadge()
    }
}

@Composable
fun UpgradeDialog(
    feature: Feature? = null,
    message: String = "",
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val isPro by ProManager.isPro.collectAsState()
    var working by remember { mutableStateOf(false) }
    var statusMessage by remember { mutableStateOf("") }

    LaunchedEffect(isPro) {
        if (isPro) onDismiss()
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Upgrade to Pro") },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 520.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                if (message.isNotBlank()) {
                    Text(message, style = MaterialTheme.typography.bodyMedium)
                }
                feature?.let {
                    Text(
                        text = "${it.title}: ${it.description}",
                        style = MaterialTheme.typography.bodyMedium
                    )
                }
                Text("Pro includes:", style = MaterialTheme.typography.titleSmall)
                Feature.entries.forEach { proFeature ->
                    Text(
                        text = "• ${proFeature.title}",
                        style = MaterialTheme.typography.bodySmall
                    )
                }
                Text(
                    text = "Free plan: 720p maximum, one link at a time, and " +
                        "${ProManager.FREE_DAILY_LIMIT} successful downloads per day.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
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
            TextButton(
                onClick = {
                    if (working) return@TextButton
                    working = true
                    scope.launch {
                        val result = ProManager.purchasePro(context)
                        statusMessage = result.message
                        working = false
                    }
                },
                enabled = !working
            ) {
                Text(if (working) "Please wait..." else "Upgrade")
            }
        },
        dismissButton = {
            Row {
                TextButton(
                    onClick = {
                        if (working) return@TextButton
                        working = true
                        scope.launch {
                            val result = ProManager.restorePro(context)
                            statusMessage = result.message
                            working = false
                        }
                    },
                    enabled = !working
                ) {
                    Text("Restore")
                }
                TextButton(onClick = onDismiss) {
                    Text("Not now")
                }
            }
        }
    )
}

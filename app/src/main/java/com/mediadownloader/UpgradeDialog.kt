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
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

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
    val licenseState by ProManager.licenseState.collectAsState()
    val deviceHashPrefix = remember(context) { LicenseManager.deviceHashPrefix(context) }
    var licenseInput by remember { mutableStateOf("") }
    var working by remember { mutableStateOf(false) }
    var statusMessage by remember { mutableStateOf("") }
    var statusIsError by remember { mutableStateOf(false) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Upgrade to Pro") },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 560.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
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

                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f)
                    )
                ) {
                    Column(
                        modifier = Modifier.padding(10.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(
                                text = "License status",
                                style = MaterialTheme.typography.titleSmall
                            )
                            if (licenseState.isPro) ProBadge()
                        }
                        Text(
                            text = if (licenseState.hasStoredKey || licenseState.isPro) {
                                licenseState.message
                            } else {
                                "Free plan — enter a license key to unlock Pro."
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = when {
                                licenseState.isPro -> MaterialTheme.colorScheme.primary
                                licenseState.hasStoredKey -> MaterialTheme.colorScheme.error
                                else -> MaterialTheme.colorScheme.onSurfaceVariant
                            }
                        )
                        if (licenseState.hasStoredKey || licenseState.isPro) {
                            val expiryText = when {
                                licenseState.lifetime -> "Lifetime"
                                licenseState.expiresAt > 0L -> LicenseManager.expiryLabel(licenseState.expiresAt)
                                else -> "Unknown"
                            }
                            Text(
                                text = "Expires: $expiryText",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Text(
                            text = "Device: $deviceHashPrefix",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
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

                OutlinedTextField(
                    value = licenseInput,
                    onValueChange = { licenseInput = it },
                    label = { Text("License key") },
                    placeholder = { Text("MDPRO1-...") },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = false,
                    maxLines = 4,
                    enabled = !working
                )
                if (statusMessage.isNotBlank()) {
                    Text(
                        text = statusMessage,
                        style = MaterialTheme.typography.bodySmall,
                        color = if (statusIsError) {
                            MaterialTheme.colorScheme.error
                        } else {
                            MaterialTheme.colorScheme.primary
                        }
                    )
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    if (working) return@TextButton
                    val key = licenseInput.trim()
                    if (key.isBlank()) {
                        statusMessage = "Paste a license key first"
                        statusIsError = true
                        return@TextButton
                    }
                    working = true
                    scope.launch {
                        val result = withContext(Dispatchers.Default) {
                            ProManager.activateLicense(context, key)
                        }
                        statusMessage = if (result.success) {
                            "License activated."
                        } else {
                            result.message
                        }
                        statusIsError = !result.success
                        if (result.success) licenseInput = ""
                        working = false
                    }
                },
                enabled = !working
            ) {
                Text(if (working) "Checking..." else "Activate")
            }
        },
        dismissButton = {
            Row {
                if (licenseState.hasStoredKey || licenseState.isPro) {
                    TextButton(
                        onClick = {
                            if (working) return@TextButton
                            ProManager.clearLicense(context)
                            licenseInput = ""
                            statusMessage = "License cleared"
                            statusIsError = false
                        },
                        enabled = !working
                    ) {
                        Text("Clear")
                    }
                }
                TextButton(onClick = onDismiss) {
                    Text("Close")
                }
            }
        }
    )
}

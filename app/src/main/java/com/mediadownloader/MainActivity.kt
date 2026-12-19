package com.mediadownloader

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.core.content.ContextCompat

class MainActivity : ComponentActivity() {
    private val incomingText = mutableStateOf("")

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AppLogger.init(filesDir)
        incomingText.value = extractSharedText(intent)

        val perms = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
                PackageManager.PERMISSION_GRANTED
            ) {
                perms.add(Manifest.permission.POST_NOTIFICATIONS)
            }
        } else {
            if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.Q &&
                ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE) !=
                PackageManager.PERMISSION_GRANTED
            ) {
                perms.add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
            }
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_EXTERNAL_STORAGE) !=
                PackageManager.PERMISSION_GRANTED
            ) {
                perms.add(Manifest.permission.READ_EXTERNAL_STORAGE)
            }
        }
        if (perms.isNotEmpty()) {
            permissionLauncher.launch(perms.toTypedArray())
        }

        setContent {
            MediaDownloaderTheme {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.background
                ) {
                    MediaDownloaderScreen(initialUrl = incomingText.value)
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        incomingText.value = extractSharedText(intent)
    }

    private fun extractSharedText(intent: Intent?): String {
        if (intent == null || intent.type?.startsWith("text/plain") != true) return ""
        return when (intent.action) {
            Intent.ACTION_SEND -> intent.getStringExtra(Intent.EXTRA_TEXT).orEmpty()
            Intent.ACTION_SEND_MULTIPLE -> extractMultipleText(intent)
            else -> ""
        }
    }

    private fun extractMultipleText(intent: Intent): String {
        val items = mutableListOf<String>()
        try {
            intent.getStringArrayListExtra(Intent.EXTRA_TEXT)?.let { items.addAll(it) }
        } catch (_: Exception) {
        }
        if (items.isEmpty()) {
            try {
                intent.getCharSequenceArrayListExtra(Intent.EXTRA_TEXT)?.forEach {
                    items.add(it.toString())
                }
            } catch (_: Exception) {
            }
        }
        if (items.isEmpty()) {
            val extra = intent.extras?.get(Intent.EXTRA_TEXT)
            if (extra is Array<*>) {
                extra.forEach { value -> value?.toString()?.let { items.add(it) } }
            } else if (extra is Iterable<*>) {
                extra.forEach { value -> value?.toString()?.let { items.add(it) } }
            }
        }
        return items
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .joinToString("\n")
    }
}

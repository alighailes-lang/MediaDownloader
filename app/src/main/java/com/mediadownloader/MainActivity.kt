package com.mediadownloader

import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val intent = intent
        val action = intent.action
        var selectedUrl: String? = null

        if (action == Intent.ACTION_SEND && intent.type?.startsWith("text/") == true) {
            selectedUrl = intent.getStringExtra(Intent.EXTRA_TEXT)
        }

        setContent {
            MediaDownloaderScreen(
                initialUrl = selectedUrl,
                onUrlSelected = { url ->
                    // Handle URL selection from intent
                }
            )
        }
    }
}
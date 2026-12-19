package com.mediadownloader

import android.content.Context
import com.yausername.youtubedl_android.YoutubeDLRequest
import java.io.File

object CookiesManager {
    private const val FILE_NAME = "cookies.txt"
    private const val PREFS_NAME = "cookies_prefs"
    private const val KEY_ENABLED = "enabled"

    fun cookiesFile(context: Context): File = File(context.filesDir, FILE_NAME)

    fun hasCookies(context: Context): Boolean {
        return try {
            val file = cookiesFile(context)
            file.exists() && file.length() > 0L
        } catch (_: Exception) {
            false
        }
    }

    fun sizeBytes(context: Context): Long {
        return try {
            val file = cookiesFile(context)
            if (file.exists()) file.length() else 0L
        } catch (_: Exception) {
            0L
        }
    }

    fun isEnabled(context: Context): Boolean {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return prefs.getBoolean(KEY_ENABLED, hasCookies(context))
    }

    fun setEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_ENABLED, enabled)
            .apply()
    }

    fun read(context: Context): String {
        return try {
            val file = cookiesFile(context)
            if (file.exists()) file.readText(Charsets.UTF_8) else ""
        } catch (_: Exception) {
            ""
        }
    }

    fun save(context: Context, content: String) {
        val file = cookiesFile(context)
        file.writeText(content, Charsets.UTF_8)
        try {
            file.setReadable(false, false)
            file.setReadable(true, true)
            file.setWritable(false, false)
            file.setWritable(true, true)
        } catch (_: Exception) {
        }
        setEnabled(context, true)
    }

    fun clear(context: Context) {
        try {
            val file = cookiesFile(context)
            if (file.exists()) file.delete()
        } catch (_: Exception) {
        }
        setEnabled(context, false)
    }

    fun activeCookiesPath(context: Context): String? {
        return if (isEnabled(context) && hasCookies(context)) {
            cookiesFile(context).absolutePath
        } else {
            null
        }
    }

    fun applyTo(context: Context, request: YoutubeDLRequest) {
        activeCookiesPath(context)?.let { path ->
            request.addOption("--cookies", path)
        }
    }
}

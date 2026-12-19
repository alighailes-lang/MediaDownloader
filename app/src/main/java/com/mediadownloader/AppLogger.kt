package com.mediadownloader

import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object AppLogger {
    private var logFile: File? = null
    private val memoryLogs = mutableListOf<String>()
    private val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)

    fun init(filesDir: File) {
        logFile = File(filesDir, "errors.log")
    }

    @Synchronized
    fun log(message: String) {
        val entry = "[${fmt.format(Date())}] $message"
        memoryLogs.add(entry)
        try {
            logFile?.appendText("$entry\n")
        } catch (_: Exception) {
        }
    }

    @Synchronized
    fun getLastErrors(limit: Int = 5): List<String> {
        val fileLines = try {
            logFile?.takeIf { it.exists() }?.readLines()?.filter { it.isNotBlank() }.orEmpty()
        } catch (_: Exception) {
            emptyList()
        }
        val source = if (fileLines.isNotEmpty()) fileLines else memoryLogs
        return source.takeLast(limit).reversed()
    }

    @Synchronized
    fun clear() {
        memoryLogs.clear()
        try {
            logFile?.writeText("")
        } catch (_: Exception) {
        }
    }
}

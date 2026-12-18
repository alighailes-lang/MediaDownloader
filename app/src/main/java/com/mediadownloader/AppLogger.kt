package com.mediadownloader

import java.io.File
import java.nio.charset.StandardCharsets
import java.time.format.DateTimeFormatter
import java.time.LocalDateTime

class AppLogger(private val filesDir: java.io.File) {
    private val logFile: File = File(filesDir, "errors.log")

    fun log(message: String) {
        val timestamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"))
        val line = "$timestamp | $message\n"
        logFile.appendText(line)
    }

    fun getLastErrors(limit: Int = 5): List<String> {
        if (!logFile.exists()) return emptyList()
        val lines = logFile.readLines()
        return lines.takeLast(limit)
    }

    fun clear() {
        logFile.delete()
    }
}
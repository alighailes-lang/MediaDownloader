package com.mediadownloader

data class Breadcrumb(
    val timestampMs: Long,
    val action: String,
    val detail: String = ""
)

object BreadcrumbTracker {
    const val MAX_BREADCRUMBS = 20
    private const val MAX_ACTION_CHARS = 64
    private const val MAX_DETAIL_CHARS = 160

    private val buffer = ArrayDeque<Breadcrumb>()

    @Synchronized
    fun record(
        action: String,
        detail: String = "",
        timestampMs: Long = System.currentTimeMillis()
    ) {
        val safeAction = LogSanitizer.sanitize(action.trim(), includeUrls = false)
            .take(MAX_ACTION_CHARS)
        if (safeAction.isEmpty()) return
        val safeDetail = LogSanitizer.sanitize(detail.trim(), includeUrls = false)
            .take(MAX_DETAIL_CHARS)
        buffer.addLast(Breadcrumb(timestampMs, safeAction, safeDetail))
        while (buffer.size > MAX_BREADCRUMBS) {
            buffer.removeFirst()
        }
    }

    @Synchronized
    fun snapshot(): List<Breadcrumb> = buffer.toList()

    @Synchronized
    fun clear() {
        buffer.clear()
    }
}

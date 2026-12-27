package com.mediadownloader

import android.content.Context
import android.content.SharedPreferences
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.TimeUnit

data class ErrorReport(
    val id: String,
    val createdAt: Long,
    val type: String,
    val source: String,
    val message: String,
    val pkg: String,
    val versionCode: Int,
    val plan: String,
    val deviceHashPrefix: String = "",
    val stackTrace: String = "",
    val targetUrl: String = "",
    val breadcrumbs: List<Breadcrumb> = emptyList()
)

object ErrorReportEncoder {
    const val MAX_REPORT_BYTES = 16 * 1024
    private const val MAX_MESSAGE_CHARS = 500
    private const val MAX_STACK_CHARS = 6000
    private const val MAX_SOURCE_CHARS = 80
    private const val MAX_URL_CHARS = 2048
    private const val MAX_BREADCRUMB_ACTION_CHARS = 80
    private const val MAX_BREADCRUMB_DETAIL_CHARS = 180

    fun encode(report: ErrorReport): String {
        val sanitizedUrl = UrlSanitizer.sanitize(report.targetUrl)
        val safeUrl = sanitizedUrl.url.take(MAX_URL_CHARS)
        val message = LogSanitizer.sanitize(report.message, includeUrls = true)
            .take(MAX_MESSAGE_CHARS)
        val stackTrace = LogSanitizer.sanitize(report.stackTrace, includeUrls = true)
            .take(MAX_STACK_CHARS)
        val source = LogSanitizer.sanitize(report.source, includeUrls = false)
            .take(MAX_SOURCE_CHARS)
        val root = JSONObject().apply {
            put("id", report.id.take(64))
            put("createdAt", report.createdAt)
            put("type", report.type.take(24))
            put("source", source)
            put("message", message)
            put("stackTrace", stackTrace)
            put("url", safeUrl)
            put("url_kind", sanitizedUrl.kind)
            put("breadcrumbs", encodeBreadcrumbs(report.breadcrumbs))
            put("pkg", report.pkg.take(120))
            put("versionCode", report.versionCode)
            put("plan", report.plan.take(24))
            put("deviceHashPrefix", report.deviceHashPrefix.take(64))
        }
        var encoded = root.toString()
        if (byteSize(encoded) <= MAX_REPORT_BYTES) return encoded

        root.put("stackTrace", stackTrace.take(1024))
        root.put("message", message.take(200))
        root.put("url", safeUrl.take(512))
        root.put("breadcrumbs", JSONArray())
        encoded = root.toString()
        if (byteSize(encoded) <= MAX_REPORT_BYTES) return encoded

        val minimal = JSONObject().apply {
            put("id", report.id.take(64))
            put("createdAt", report.createdAt)
            put("type", report.type.take(24))
            put("source", source.take(40))
            put("message", message.take(120))
            put("stackTrace", "")
            put("url", safeUrl.take(256))
            put("url_kind", sanitizedUrl.kind)
            put("breadcrumbs", JSONArray())
            put("pkg", report.pkg.take(80))
            put("versionCode", report.versionCode)
            put("plan", report.plan.take(24))
            put("deviceHashPrefix", report.deviceHashPrefix.take(64))
        }
        encoded = minimal.toString()
        if (byteSize(encoded) <= MAX_REPORT_BYTES) return encoded

        minimal.put("message", message.take(40))
        minimal.put("url", safeUrl.take(80))
        encoded = minimal.toString()
        if (byteSize(encoded) <= MAX_REPORT_BYTES) return encoded

        minimal.put("id", report.id.take(16))
        minimal.put("pkg", report.pkg.take(40))
        minimal.put("url", "")
        return minimal.toString()
    }

    private fun encodeBreadcrumbs(breadcrumbs: List<Breadcrumb>): JSONArray {
        val array = JSONArray()
        breadcrumbs.takeLast(BreadcrumbTracker.MAX_BREADCRUMBS).forEach { crumb ->
            array.put(
                JSONObject().apply {
                    put("ts", crumb.timestampMs)
                    put(
                        "action",
                        LogSanitizer.sanitize(crumb.action, includeUrls = false)
                            .take(MAX_BREADCRUMB_ACTION_CHARS)
                    )
                    put(
                        "detail",
                        LogSanitizer.sanitize(crumb.detail, includeUrls = false)
                            .take(MAX_BREADCRUMB_DETAIL_CHARS)
                    )
                }
            )
        }
        return array
    }

    private fun byteSize(value: String): Int = value.toByteArray(Charsets.UTF_8).size
}

internal object ErrorReportPolicy {
    const val MAX_QUEUED_REPORTS = 20
    const val MAX_REPORTS_PER_FLUSH = 5
    const val FLUSH_INTERVAL_MS = 60_000L

    fun appendBounded(
        existing: List<String>,
        incoming: String,
        max: Int = MAX_QUEUED_REPORTS
    ): List<String> {
        if (max <= 0) return emptyList()
        val combined = existing + incoming
        return if (combined.size <= max) combined else combined.takeLast(max)
    }

    fun shouldFlush(nowMs: Long, lastFlushMs: Long): Boolean {
        if (lastFlushMs <= 0L) return true
        if (nowMs < lastFlushMs) return false
        return nowMs - lastFlushMs >= FLUSH_INTERVAL_MS
    }
}

object CrashAndErrorReporter {
    private const val PREFS = "error_reporter"
    private const val KEY_QUEUE = "pending_reports"
    private const val KEY_LAST_FLUSH = "last_flush_ms"
    private const val ERROR_PATH = "/api/errors"
    private const val CONNECT_TIMEOUT_SECONDS = 3L
    private const val READ_TIMEOUT_SECONDS = 3L
    private const val WRITE_TIMEOUT_SECONDS = 3L
    private const val CALL_TIMEOUT_SECONDS = 5L

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var lastTargetUrl: String = ""

    private var handlerInstalled = false
    private var networkCallbackRegistered = false
    private var flushing = false
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .readTimeout(READ_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .writeTimeout(WRITE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .callTimeout(CALL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .retryOnConnectionFailure(false)
            .build()
    }

    @Synchronized
    fun init(context: Context) {
        val app = context.applicationContext ?: context
        appContext = app
        installHandlerLocked()
        registerNetworkCallbackLocked(app)
        if (AppSettings.isErrorReportingEnabled(app)) {
            scheduleFlushLocked(app)
        }
    }

    fun setTargetUrl(url: String) {
        lastTargetUrl = url.orEmpty()
    }

    fun clearTargetUrl() {
        lastTargetUrl = ""
    }

    fun captureError(
        message: String,
        throwable: Throwable? = null,
        targetUrl: String = "",
        source: String = "app"
    ) {
        val context = appContext ?: return
        try {
            if (!AppSettings.isErrorReportingEnabled(context)) return
            val effectiveUrl = targetUrl.ifBlank { lastTargetUrl }
            val report = ErrorReport(
                id = UUID.randomUUID().toString(),
                createdAt = System.currentTimeMillis(),
                type = "error",
                source = source,
                message = message.ifBlank { throwable?.javaClass?.name ?: "Unknown error" },
                pkg = context.packageName,
                versionCode = BuildConfig.VERSION_CODE,
                plan = if (ProManager.isPro.value) "pro" else "free",
                deviceHashPrefix = LicenseManager.deviceHashPrefix(context),
                stackTrace = throwable?.stackTraceToString().orEmpty(),
                targetUrl = effectiveUrl,
                breadcrumbs = BreadcrumbTracker.snapshot()
            )
            enqueue(context, ErrorReportEncoder.encode(report), synchronous = false)
            scheduleFlush(context)
        } catch (_: Exception) {
        }
    }

    internal fun captureCrash(thread: Thread, throwable: Throwable) {
        val context = appContext ?: return
        try {
            if (!AppSettings.isErrorReportingEnabled(context)) return
            val report = ErrorReport(
                id = UUID.randomUUID().toString(),
                createdAt = System.currentTimeMillis(),
                type = "crash",
                source = "uncaught",
                message = "Uncaught exception in ${thread.name}: $throwable",
                pkg = context.packageName,
                versionCode = BuildConfig.VERSION_CODE,
                plan = if (ProManager.isPro.value) "pro" else "free",
                deviceHashPrefix = LicenseManager.deviceHashPrefix(context),
                stackTrace = throwable.stackTraceToString(),
                targetUrl = lastTargetUrl,
                breadcrumbs = BreadcrumbTracker.snapshot()
            )
            enqueue(context, ErrorReportEncoder.encode(report), synchronous = true)
            scheduleFlush(context)
        } catch (_: Throwable) {
        }
    }

    fun flushIfNeeded(context: Context) {
        val app = context.applicationContext ?: context
        appContext = app
        scheduleFlush(app)
    }

    @Synchronized
    fun clearQueue(context: Context) {
        prefs(context).edit()
            .remove(KEY_QUEUE)
            .remove(KEY_LAST_FLUSH)
            .apply()
    }

    internal fun resolveEndpoint(configured: String, telemetryEndpoint: String): String? {
        val direct = configured.trim().toHttpUrlOrNull()
        if (direct != null) {
            val builder = direct.newBuilder().query(null).fragment(null)
            if (!direct.encodedPath.endsWith(ERROR_PATH)) {
                builder.encodedPath(ERROR_PATH)
            }
            return builder.build().toString()
        }
        val telemetry = telemetryEndpoint.trim().toHttpUrlOrNull() ?: return null
        return telemetry.newBuilder()
            .encodedPath(ERROR_PATH)
            .query(null)
            .fragment(null)
            .build()
            .toString()
    }

    private fun scheduleFlush(context: Context) {
        scheduleFlushLocked(context.applicationContext ?: context)
    }

    private fun scheduleFlushLocked(context: Context) {
        if (!AppSettings.isErrorReportingEnabled(context)) return
        if (!NetworkStatus.isOnline(context)) return
        val endpoint = resolveEndpoint(
            BuildConfig.ERROR_REPORT_ENDPOINT,
            BuildConfig.TELEMETRY_ENDPOINT
        ) ?: return
        val prefs = prefs(context)
        val now = System.currentTimeMillis()
        synchronized(this) {
            if (flushing) return
            if (readQueueLocked(prefs).isEmpty()) return
            val lastFlush = prefs.getLong(KEY_LAST_FLUSH, 0L)
            if (!ErrorReportPolicy.shouldFlush(now, lastFlush)) return
            prefs.edit().putLong(KEY_LAST_FLUSH, now).apply()
            flushing = true
        }
        scope.launch {
            try {
                flushQueue(context, endpoint)
            } catch (_: Exception) {
            } finally {
                synchronized(this@CrashAndErrorReporter) {
                    flushing = false
                }
            }
        }
    }

    private fun flushQueue(context: Context, endpoint: String) {
        var sent = 0
        while (sent < ErrorReportPolicy.MAX_REPORTS_PER_FLUSH) {
            if (!AppSettings.isErrorReportingEnabled(context)) return
            if (!NetworkStatus.isOnline(context)) return
            val encoded = synchronized(this) {
                readQueueLocked(prefs(context)).firstOrNull()
            } ?: return
            val body = encoded.toRequestBody("application/json; charset=utf-8".toMediaType())
            val request = Request.Builder()
                .url(endpoint)
                .header("Accept", "application/json")
                .post(body)
                .build()
            val delivered = try {
                client.newCall(request).execute().use { response -> response.isSuccessful }
            } catch (_: Exception) {
                false
            }
            if (!delivered) return
            removeQueued(context, encoded)
            sent++
        }
    }

    @Synchronized
    private fun enqueue(context: Context, encoded: String, synchronous: Boolean) {
        val prefs = prefs(context)
        val updated = ErrorReportPolicy.appendBounded(
            readQueueLocked(prefs),
            encoded,
            ErrorReportPolicy.MAX_QUEUED_REPORTS
        )
        val editor = prefs.edit().putString(KEY_QUEUE, toJsonArray(updated).toString())
        if (synchronous) editor.commit() else editor.apply()
    }

    @Synchronized
    private fun removeQueued(context: Context, encoded: String) {
        val prefs = prefs(context)
        val pending = readQueueLocked(prefs)
        val index = pending.indexOf(encoded)
        if (index < 0) return
        pending.removeAt(index)
        prefs.edit().putString(KEY_QUEUE, toJsonArray(pending).toString()).apply()
    }

    @Synchronized
    private fun installHandlerLocked() {
        if (handlerInstalled) return
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        if (previous is ReportingUncaughtExceptionHandler) {
            handlerInstalled = true
            return
        }
        Thread.setDefaultUncaughtExceptionHandler(ReportingUncaughtExceptionHandler(previous))
        handlerInstalled = true
    }

    private fun registerNetworkCallbackLocked(context: Context) {
        if (networkCallbackRegistered) return
        try {
            val manager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return
            manager.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    appContext?.let { ctx ->
                        scheduleFlush(ctx)
                        TelemetryClient.flushPingQueue(ctx)
                    }
                }

                override fun onCapabilitiesChanged(
                    network: Network,
                    networkCapabilities: NetworkCapabilities
                ) {
                    if (networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) {
                        appContext?.let { ctx ->
                            scheduleFlush(ctx)
                            TelemetryClient.flushPingQueue(ctx)
                        }
                    }
                }
            })
            networkCallbackRegistered = true
        } catch (_: Exception) {
        }
    }

    private fun readQueueLocked(prefs: SharedPreferences): MutableList<String> {
        val raw = prefs.getString(KEY_QUEUE, "[]") ?: "[]"
        val array = try {
            JSONArray(raw)
        } catch (_: Exception) {
            JSONArray()
        }
        val items = mutableListOf<String>()
        for (index in 0 until array.length()) {
            val item = array.optString(index, "")
            if (item.isNotBlank()) items.add(item)
        }
        return items
    }

    private fun toJsonArray(items: List<String>): JSONArray {
        val array = JSONArray()
        items.forEach { array.put(it) }
        return array
    }

    private fun prefs(context: Context): SharedPreferences {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    }

    private class ReportingUncaughtExceptionHandler(
        private val previous: Thread.UncaughtExceptionHandler?
    ) : Thread.UncaughtExceptionHandler {
        override fun uncaughtException(thread: Thread, throwable: Throwable) {
            try {
                captureCrash(thread, throwable)
            } catch (_: Throwable) {
            }
            previous?.uncaughtException(thread, throwable)
        }
    }
}

package com.extdesk.remote.diag

import android.os.Build
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class LogEntry(
    val timestamp: String,
    val level: String,
    val tag: String,
    val message: String
) {
    fun format(): String = "$timestamp [$level/$tag] $message"
}

/**
 * Thread-safe in-memory diagnostic ring buffer so users testing without USB ADB
 * can copy and share full OnePlus 13 / ColorOS test telemetry in one tap.
 */
object DiagLogger {
    private const val MAX_ENTRIES = 400
    private val lock = Any()
    private val buffer = ArrayDeque<LogEntry>(MAX_ENTRIES)
    private val timeFormat = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

    private val _logs = MutableStateFlow<List<LogEntry>>(emptyList())
    val logs: StateFlow<List<LogEntry>> = _logs.asStateFlow()

    fun i(tag: String, msg: String) {
        Log.i("ExtDesk/$tag", msg)
        append("I", tag, msg)
    }

    fun w(tag: String, msg: String) {
        Log.w("ExtDesk/$tag", msg)
        append("W", tag, msg)
    }

    fun e(tag: String, msg: String, throwable: Throwable? = null) {
        val full = if (throwable != null) "$msg | ${throwable.javaClass.simpleName}: ${throwable.message}" else msg
        Log.e("ExtDesk/$tag", full, throwable)
        append("E", tag, full)
    }

    private fun append(level: String, tag: String, msg: String) {
        synchronized(lock) {
            val ts = timeFormat.format(Date())
            if (buffer.size >= MAX_ENTRIES) {
                buffer.removeFirst()
            }
            buffer.addLast(LogEntry(ts, level, tag, msg))
            _logs.value = buffer.toList()
        }
    }

    fun clear() {
        synchronized(lock) {
            buffer.clear()
            _logs.value = emptyList()
        }
    }

    fun exportReport(extraHeader: String = ""): String = buildString {
        appendLine("=== ExtDesk Remote Phase 1 PoC Diagnostic Report ===")
        appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL} (${Build.DEVICE})")
        appendLine("Android: ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})")
        appendLine("Fingerprint: ${Build.FINGERPRINT}")
        if (extraHeader.isNotBlank()) {
            appendLine(extraHeader.trim())
        }
        appendLine("--- Logs ---")
        synchronized(lock) {
            buffer.forEach { appendLine(it.format()) }
        }
    }
}

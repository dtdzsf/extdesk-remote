package com.extdesk.remote.stream

import android.content.Context
import android.net.TrafficStats
import android.os.Process
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class TrafficSessionRecord(
    val timestampLabel: String,
    val hostName: String,
    val appName: String,
    val durationSec: Long,
    val totalBytes: Long
)

data class TrafficSummary(
    val sessionBytes: Long = 0L,
    val sessionDurationSec: Long = 0L,
    val todayBytes: Long = 0L,
    val monthBytes: Long = 0L,
    val recentSessions: List<TrafficSessionRecord> = emptyList()
) {
    /** Projected hourly data usage in GB based on current session's average rate. */
    fun estimatedGbPerHour(): Float {
        if (sessionDurationSec < 3L || sessionBytes <= 0L) return 0f
        val bytesPerHour = (sessionBytes.toDouble() / sessionDurationSec.toDouble()) * 3600.0
        return (bytesPerHour / (1024.0 * 1024.0 * 1024.0)).toFloat()
    }
}

/**
 * Tracks real-time and cumulative remote streaming data usage (Session / Today / Month / History).
 *
 * Uses Android's UID-level TrafficStats (covers video + audio + FEC + control + input packets),
 * automatically falling back to MediaCodec incoming video bytes if a ROM reports UNSUPPORTED.
 */
class TrafficStatsRepository(context: Context) {

    companion object {
        private const val PREFS_NAME = "extdesk_traffic_prefs"
        private const val KEY_DAY_TAG = "day_tag"
        private const val KEY_DAY_BYTES = "day_bytes"
        private const val KEY_MONTH_TAG = "month_tag"
        private const val KEY_MONTH_BYTES = "month_bytes"
        private const val KEY_HISTORY_JSON = "session_history_json"
        private const val MAX_HISTORY = 20

        fun formatBytes(bytes: Long): String {
            val safe = bytes.coerceAtLeast(0L)
            val kb = safe / 1024.0
            val mb = kb / 1024.0
            val gb = mb / 1024.0
            return when {
                gb >= 1.0 -> "%.2f GB".format(Locale.US, gb)
                mb >= 100.0 -> "%.1f MB".format(Locale.US, mb)
                mb >= 1.0 -> "%.2f MB".format(Locale.US, mb)
                kb >= 1.0 -> "%.0f KB".format(Locale.US, kb)
                else -> "$safe B"
            }
        }

        fun formatDuration(seconds: Long): String {
            val s = seconds.coerceAtLeast(0L)
            val h = s / 3600L
            val m = (s % 3600L) / 60L
            val sec = s % 60L
            return if (h > 0L) {
                "%02d:%02d:%02d".format(Locale.US, h, m, sec)
            } else {
                "%02d:%02d".format(Locale.US, m, sec)
            }
        }

        fun currentUidTotalBytes(): Long {
            val uid = Process.myUid()
            val rx = TrafficStats.getUidRxBytes(uid)
            val tx = TrafficStats.getUidTxBytes(uid)
            if (rx == TrafficStats.UNSUPPORTED.toLong() || tx == TrafficStats.UNSUPPORTED.toLong()) {
                return -1L
            }
            return (rx + tx).coerceAtLeast(0L)
        }
    }

    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val dayFmt = SimpleDateFormat("yyyy-MM-dd", Locale.US)
    private val monthFmt = SimpleDateFormat("yyyy-MM", Locale.US)
    private val recordFmt = SimpleDateFormat("MM-dd HH:mm", Locale.US)

    private var savedDayBytesBase: Long = 0L
    private var savedMonthBytesBase: Long = 0L

    init {
        rolloverDatesIfNeeded()
    }

    @Synchronized
    fun loadSummary(currentSessionBytes: Long = 0L, currentSessionSec: Long = 0L): TrafficSummary {
        rolloverDatesIfNeeded()
        return TrafficSummary(
            sessionBytes = currentSessionBytes,
            sessionDurationSec = currentSessionSec,
            todayBytes = savedDayBytesBase + currentSessionBytes,
            monthBytes = savedMonthBytesBase + currentSessionBytes,
            recentSessions = loadHistory()
        )
    }

    @Synchronized
    fun commitSession(hostName: String, appName: String, durationSec: Long, sessionBytes: Long) {
        if (sessionBytes <= 0L && durationSec < 2L) return
        rolloverDatesIfNeeded()

        savedDayBytesBase += sessionBytes
        savedMonthBytesBase += sessionBytes

        val history = loadHistory().toMutableList()
        history.add(
            0,
            TrafficSessionRecord(
                timestampLabel = recordFmt.format(Date()),
                hostName = hostName.ifBlank { "Host" },
                appName = appName.ifBlank { "Desktop" },
                durationSec = durationSec,
                totalBytes = sessionBytes
            )
        )
        val trimmed = history.take(MAX_HISTORY)

        prefs.edit()
            .putLong(KEY_DAY_BYTES, savedDayBytesBase)
            .putLong(KEY_MONTH_BYTES, savedMonthBytesBase)
            .putString(KEY_HISTORY_JSON, encodeHistory(trimmed))
            .apply()
    }

    @Synchronized
    fun resetTotals() {
        val now = Date()
        savedDayBytesBase = 0L
        savedMonthBytesBase = 0L
        prefs.edit()
            .putString(KEY_DAY_TAG, dayFmt.format(now))
            .putLong(KEY_DAY_BYTES, 0L)
            .putString(KEY_MONTH_TAG, monthFmt.format(now))
            .putLong(KEY_MONTH_BYTES, 0L)
            .remove(KEY_HISTORY_JSON)
            .apply()
    }

    private fun rolloverDatesIfNeeded() {
        val now = Date()
        val today = dayFmt.format(now)
        val month = monthFmt.format(now)

        val storedDay = prefs.getString(KEY_DAY_TAG, "")
        val storedMonth = prefs.getString(KEY_MONTH_TAG, "")

        val editor = prefs.edit()
        var dirty = false

        if (storedDay != today) {
            savedDayBytesBase = 0L
            editor.putString(KEY_DAY_TAG, today).putLong(KEY_DAY_BYTES, 0L)
            dirty = true
        } else {
            savedDayBytesBase = prefs.getLong(KEY_DAY_BYTES, 0L)
        }

        if (storedMonth != month) {
            savedMonthBytesBase = 0L
            editor.putString(KEY_MONTH_TAG, month).putLong(KEY_MONTH_BYTES, 0L)
            dirty = true
        } else {
            savedMonthBytesBase = prefs.getLong(KEY_MONTH_BYTES, 0L)
        }

        if (dirty) editor.apply()
    }

    private fun loadHistory(): List<TrafficSessionRecord> {
        val raw = prefs.getString(KEY_HISTORY_JSON, null) ?: return emptyList()
        return try {
            val arr = JSONArray(raw)
            val list = mutableListOf<TrafficSessionRecord>()
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                list.add(
                    TrafficSessionRecord(
                        timestampLabel = o.optString("ts"),
                        hostName = o.optString("host"),
                        appName = o.optString("app"),
                        durationSec = o.optLong("dur"),
                        totalBytes = o.optLong("bytes")
                    )
                )
            }
            list
        } catch (_: Throwable) {
            emptyList()
        }
    }

    private fun encodeHistory(list: List<TrafficSessionRecord>): String {
        val arr = JSONArray()
        list.forEach { r ->
            arr.put(
                JSONObject().apply {
                    put("ts", r.timestampLabel)
                    put("host", r.hostName)
                    put("app", r.appName)
                    put("dur", r.durationSec)
                    put("bytes", r.totalBytes)
                }
            )
        }
        return arr.toString()
    }
}

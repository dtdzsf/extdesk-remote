package com.extdesk.remote.display

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.view.View
import com.extdesk.remote.stream.StreamSessionState
import com.extdesk.remote.stream.StreamStatus
import kotlin.math.min

/**
 * Compact, semi-transparent glassmorphic Performance HUD drawn in the top-left
 * corner on top of the external display SurfaceView.
 *
 * Displays live resolution, target/decoded FPS, real-time incoming bitrate vs target
 * bitrate, network RTT/jitter, hardware codec name, and active exclusive input status.
 */
class StreamHudOverlayView(context: Context) : View(context) {

    @Volatile
    private var streamState: StreamSessionState = StreamSessionState()

    @Volatile
    private var inputStatus: String = "未接管"

    @Volatile
    private var bitrateSwitchingNote: String? = null

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(190, 9, 14, 26)
        style = Paint.Style.FILL
    }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(180, 56, 189, 248)
        style = Paint.Style.STROKE
        strokeWidth = 2f
    }
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#4ADE80")
        style = Paint.Style.FILL
    }
    private val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#F8FAFC")
        textSize = 24f
        typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
    }
    private val metricPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#38BDF8")
        textSize = 23f
        typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
    }
    private val subPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#CBD5E1")
        textSize = 20f
        typeface = Typeface.MONOSPACE
    }
    private val warnPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FBBF24")
        textSize = 20f
        typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
    }

    init {
        setWillNotDraw(false)
        background = null
        isFocusable = false
        isFocusableInTouchMode = false
    }

    fun updateTelemetry(
        stream: StreamSessionState,
        inputLabel: String,
        switchingNote: String? = null
    ) {
        streamState = stream
        inputStatus = inputLabel
        bitrateSwitchingNote = switchingNote
        postInvalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val st = streamState
        if (st.status == StreamStatus.IDLE) return

        val margin = 28f
        val cardWidth = min(width - margin * 2f, 760f).coerceAtLeast(480f)
        val hasNote = !bitrateSwitchingNote.isNullOrBlank()
        val cardHeight = if (hasNote) 198f else 168f
        val rect = RectF(margin, margin, margin + cardWidth, margin + cardHeight)

        canvas.drawRoundRect(rect, 18f, 18f, bgPaint)
        canvas.drawRoundRect(rect, 18f, 18f, borderPaint)

        dotPaint.color = when {
            st.status == StreamStatus.ERROR -> Color.parseColor("#F87171")
            st.status == StreamStatus.CONNECTING || st.connectionPoor -> Color.parseColor("#FBBF24")
            else -> Color.parseColor("#4ADE80")
        }
        canvas.drawCircle(margin + 24f, margin + 32f, 8f, dotPaint)

        val x = margin + 44f
        var y = margin + 40f

        val statusTag = when (st.status) {
            StreamStatus.STREAMING -> if (st.connectionPoor) "网络波动" else "LIVE"
            StreamStatus.CONNECTING -> "连接中"
            StreamStatus.ERROR -> "错误"
            StreamStatus.IDLE -> "空闲"
        }
        canvas.drawText(
            "ExtDesk [$statusTag] ${st.hostName} · ${st.appName}",
            x, y, titlePaint
        )

        y += 34f
        val actualMbps = "%.1f".format(st.actualBitrateMbps)
        canvas.drawText(
            "${st.streamWidth}x${st.streamHeight} | ${st.decodedFps}/${st.targetFps} FPS | 码率: ${actualMbps} / ${st.bitrateMbps} Mbps",
            margin + 20f, y, metricPaint
        )

        y += 32f
        val rttText = if (st.rttMs > 0) "${st.rttMs}ms (±${st.rttVarMs}ms)" else "--"
        val codecShort = st.activeCodec.ifBlank { "Negotiating" }
        canvas.drawText(
            "RTT: $rttText | 解码: $codecShort",
            margin + 20f, y, subPaint
        )

        y += 30f
        canvas.drawText(
            "键鼠: $inputStatus",
            margin + 20f, y, subPaint
        )

        bitrateSwitchingNote?.takeIf { it.isNotBlank() }?.let { note ->
            y += 30f
            canvas.drawText(note, margin + 20f, y, warnPaint)
        }
    }
}

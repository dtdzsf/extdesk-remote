package com.extdesk.remote.display

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.view.View
import com.extdesk.remote.stream.StreamSessionState
import com.extdesk.remote.stream.StreamStatus
import com.extdesk.remote.stream.TrafficStatsRepository
import java.util.Locale

/**
 * Compact, flagship-style dark glassmorphic Performance HUD anchored to the TOP-RIGHT
 * corner of the external monitor (inspired by UU Remote / Moonlight / Parsec OSD).
 *
 * Displays:
 *  - Header: Live status dot, codec tag (HEVC/AV1/H.264), resolution, session uptime
 *  - 4-column metric grid: FPS, Live/Target Bitrate (Mbps), Network RTT (ms), Session Traffic (MB/GB)
 *  - Footer: Hardware decode time (ms), RTT jitter, active input status / live bitrate switch note
 */
class StreamHudOverlayView(context: Context) : View(context) {

    @Volatile
    private var streamState: StreamSessionState = StreamSessionState()

    @Volatile
    private var inputStatus: String = "未接管"

    @Volatile
    private var bitrateSwitchingNote: String? = null

    private val cardBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val cardBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(95, 148, 163, 184)
        style = Paint.Style.STROKE
        strokeWidth = 1.5f
    }
    private val dividerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(48, 148, 163, 184)
        strokeWidth = 1f
    }
    private val badgeBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(46, 56, 189, 248)
        style = Paint.Style.FILL
    }
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val headerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#F1F5F9")
        typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
    }
    private val badgeTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#7DD3FC")
        typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
    }
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#94A3B8")
        typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.NORMAL)
    }
    private val valuePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
    }
    private val unitPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#94A3B8")
        typeface = Typeface.create(Typeface.MONOSPACE, Typeface.NORMAL)
    }
    private val footerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#94A3B8")
        typeface = Typeface.create(Typeface.MONOSPACE, Typeface.NORMAL)
    }
    private val warnFooterPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FBBF24")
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

    private fun shortCodecTag(raw: String): String = when {
        raw.contains("av1", ignoreCase = true) || raw.contains("av01", ignoreCase = true) -> "AV1"
        raw.contains("hevc", ignoreCase = true) || raw.contains("h265", ignoreCase = true) -> "HEVC"
        raw.contains("avc", ignoreCase = true) || raw.contains("h264", ignoreCase = true) -> "H.264"
        else -> "HW"
    }

    private fun shortInputLabel(raw: String): String = when {
        raw.contains("Shizuku", ignoreCase = true) && raw.contains("独占中") -> "Shizuku 蓝牙独占"
        raw.contains("Root", ignoreCase = true) && raw.contains("独占中") -> "Root 蓝牙独占"
        raw.contains("USB", ignoreCase = true) && raw.contains("独占中") -> "USB HID 独占"
        raw.contains("锁定") -> "Pointer 锁定"
        else -> "未独占"
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val st = streamState
        if (st.status == StreamStatus.IDLE || width <= 0) return

        // Gentle proportional scale so text stays crisp & compact across 1080p, 2K, and 4K monitors
        val s = (width / 1920f).coerceIn(0.85f, 1.35f)
        val margin = 22f * s
        val padX = 16f * s
        val padY = 12f * s
        val cardW = 456f * s
        val cardH = 114f * s

        val right = width - margin
        val left = (right - cardW).coerceAtLeast(margin)
        val top = margin
        val bottom = top + cardH
        val rect = RectF(left, top, right, bottom)

        // Subtle dark obsidian glass gradient
        cardBgPaint.shader = LinearGradient(
            left, top, left, bottom,
            Color.argb(214, 15, 23, 42),
            Color.argb(202, 7, 11, 20),
            Shader.TileMode.CLAMP
        )
        canvas.drawRoundRect(rect, 14f * s, 14f * s, cardBgPaint)
        canvas.drawRoundRect(rect, 14f * s, 14f * s, cardBorderPaint)

        // --- Row 1: Header (Status dot + ExtDesk + Codec/Res pill + Uptime right-aligned) ---
        headerPaint.textSize = 13.5f * s
        badgeTextPaint.textSize = 11.5f * s
        labelPaint.textSize = 11f * s
        valuePaint.textSize = 17f * s
        unitPaint.textSize = 11.5f * s
        footerPaint.textSize = 11.5f * s
        warnFooterPaint.textSize = 11.5f * s

        val headerBaseline = top + padY + 12f * s
        dotPaint.color = when {
            st.status == StreamStatus.ERROR -> Color.parseColor("#F87171")
            st.status == StreamStatus.CONNECTING || st.connectionPoor -> Color.parseColor("#FBBF24")
            else -> Color.parseColor("#4ADE80")
        }
        canvas.drawCircle(left + padX + 4.5f * s, headerBaseline - 4.5f * s, 4.5f * s, dotPaint)

        val titleX = left + padX + 15f * s
        canvas.drawText("ExtDesk", titleX, headerBaseline, headerPaint)

        // Codec + Resolution pill
        val pillText = "${shortCodecTag(st.activeCodec)} · ${st.streamWidth}×${st.streamHeight}"
        val pillW = badgeTextPaint.measureText(pillText) + 14f * s
        val pillLeft = titleX + headerPaint.measureText("ExtDesk") + 10f * s
        val pillRect = RectF(pillLeft, headerBaseline - 12.5f * s, pillLeft + pillW, headerBaseline + 3.5f * s)
        canvas.drawRoundRect(pillRect, 6f * s, 6f * s, badgeBgPaint)
        canvas.drawText(pillText, pillLeft + 7f * s, headerBaseline - 0.5f * s, badgeTextPaint)

        // Right-aligned session duration
        val uptimeStr = TrafficStatsRepository.formatDuration(st.sessionDurationSec)
        val uptimeW = footerPaint.measureText(uptimeStr)
        canvas.drawText(uptimeStr, right - padX - uptimeW, headerBaseline, footerPaint)

        // Subtle divider below header
        val div1Y = top + 34f * s
        canvas.drawLine(left + padX, div1Y, right - padX, div1Y, dividerPaint)

        // --- Row 2: 4-Column Metric Grid (FPS | Bitrate | RTT | Session Traffic) ---
        val colWidth = (cardW - padX * 2f) / 4f
        val labelY = div1Y + 16f * s
        val valY = div1Y + 38f * s

        // Col 1: FPS
        val c0 = left + padX
        val fpsColor = when {
            st.decodedFps >= (st.targetFps * 0.9f) -> Color.parseColor("#4ADE80")
            st.decodedFps >= (st.targetFps * 0.6f) -> Color.parseColor("#FBBF24")
            else -> Color.parseColor("#F87171")
        }
        drawMetricCell(canvas, c0, labelY, valY, "帧率", "${st.decodedFps}", " /${st.targetFps}", fpsColor)

        // Col 2: Bitrate (Live / Target)
        val c1 = c0 + colWidth
        val actualMbps = "%.1f".format(Locale.US, st.actualBitrateMbps)
        drawMetricCell(canvas, c1, labelY, valY, "实时码率", actualMbps, " /${st.bitrateMbps}M", Color.parseColor("#38BDF8"))

        // Col 3: Network RTT
        val c2 = c0 + colWidth * 2f
        val rttColor = when {
            st.rttMs == 0 -> Color.parseColor("#CBD5E1")
            st.rttMs <= 25 -> Color.parseColor("#4ADE80")
            st.rttMs <= 60 -> Color.parseColor("#FBBF24")
            else -> Color.parseColor("#F87171")
        }
        val rttVal = if (st.rttMs > 0) "${st.rttMs}" else "--"
        drawMetricCell(canvas, c2, labelY, valY, "网络延迟", rttVal, " ms", rttColor)

        // Col 4: Session Traffic
        val c3 = c0 + colWidth * 3f
        val trafficStr = TrafficStatsRepository.formatBytes(st.sessionBytes)
        val parts = trafficStr.split(" ")
        drawMetricCell(
            canvas, c3, labelY, valY,
            "本次流量",
            parts.getOrElse(0) { "0" },
            " " + parts.getOrElse(1) { "B" },
            Color.parseColor("#E2E8F0")
        )

        // Subtle divider above footer
        val div2Y = div1Y + 49f * s
        canvas.drawLine(left + padX, div2Y, right - padX, div2Y, dividerPaint)

        // --- Row 3: Compact Footer (Decode ms + Jitter | Active Input or Switching Note) ---
        val footerY = div2Y + 18f * s
        val note = bitrateSwitchingNote
        if (!note.isNullOrBlank()) {
            canvas.drawText(note, left + padX, footerY, warnFooterPaint)
        } else {
            val decStr = if (st.decodeTimeMs > 0.05f) "%.1fms".format(Locale.US, st.decodeTimeMs) else "--"
            val jitterStr = if (st.rttMs > 0) "±${st.rttVarMs}ms" else "--"
            val leftFoot = "解码 $decStr · 抖动 $jitterStr"
            canvas.drawText(leftFoot, left + padX, footerY, footerPaint)

            val rightFoot = shortInputLabel(inputStatus)
            val rfW = footerPaint.measureText(rightFoot)
            canvas.drawText(rightFoot, right - padX - rfW, footerY, footerPaint)
        }
    }

    private fun drawMetricCell(
        canvas: Canvas,
        x: Float,
        labelY: Float,
        valY: Float,
        label: String,
        value: String,
        unit: String,
        valueColor: Int
    ) {
        canvas.drawText(label, x, labelY, labelPaint)
        valuePaint.color = valueColor
        canvas.drawText(value, x, valY, valuePaint)
        val vw = valuePaint.measureText(value)
        canvas.drawText(unit, x + vw, valY, unitPaint)
    }
}

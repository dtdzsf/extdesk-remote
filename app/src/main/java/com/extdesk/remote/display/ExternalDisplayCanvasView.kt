package com.extdesk.remote.display

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.os.SystemClock
import android.view.SurfaceHolder
import android.view.SurfaceView
import com.extdesk.remote.diag.DiagLogger
import com.extdesk.remote.input.RemoteInputEvent
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * Full-resolution test canvas rendered directly onto the external HDMI display's
 * background WindowManager overlay. In Phase 2, this SurfaceView's Surface will be
 * handed directly to Moonlight's MediaCodecDecoderRenderer.
 */
class ExternalDisplayCanvasView(
    context: Context,
    private val displayId: Int,
    private val displayName: String,
    private val targetWidth: Int,
    private val targetHeight: Int,
    private val refreshRate: Float,
    private val onFpsMeasured: (Int) -> Unit
) : SurfaceView(context), SurfaceHolder.Callback {

    private data class ClickRipple(
        val x: Float,
        val y: Float,
        val color: Int,
        val createdAtMs: Long
    )

    private val running = AtomicBoolean(false)
    private var renderThread: Thread? = null
    private val startTimeMs = SystemClock.elapsedRealtime()

    @Volatile
    private var cursorX = targetWidth / 2f

    @Volatile
    private var cursorY = targetHeight / 2f

    @Volatile
    private var activeInputLabel = "未接管输入 (请在手机控制面板开启)"

    @Volatile
    private var lastEventSummary = "等待键鼠输入..."

    @Volatile
    private var scrollAccumulator = 0

    @Volatile
    private var leftPressed = false

    @Volatile
    private var rightPressed = false

    @Volatile
    private var currentFps = 0

    private val ripples = CopyOnWriteArrayList<ClickRipple>()

    private val bgPaint = Paint().apply { color = Color.parseColor("#0B1120") }
    private val gridPaint = Paint().apply {
        color = Color.parseColor("#1E293B")
        strokeWidth = 1.5f
    }
    private val borderPaint = Paint().apply {
        color = Color.parseColor("#38BDF8")
        style = Paint.Style.STROKE
        strokeWidth = 6f
    }
    private val accentPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#38BDF8")
    }
    private val cardPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(215, 15, 23, 42)
    }
    private val cardStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#334155")
        style = Paint.Style.STROKE
        strokeWidth = 2f
    }
    private val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#F8FAFC")
        textSize = 44f
        typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
    }
    private val bodyPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#CBD5E1")
        textSize = 28f
        typeface = Typeface.MONOSPACE
    }
    private val highlightPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#4ADE80")
        textSize = 30f
        typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
    }
    private val cursorFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.FILL
    }
    private val cursorStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#0F172A")
        style = Paint.Style.STROKE
        strokeWidth = 3f
    }
    private val ripplePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 4f
    }

    init {
        holder.addCallback(this)
        isFocusable = false
        isFocusableInTouchMode = false
    }

    fun setInputBackendStatus(label: String) {
        activeInputLabel = label
    }

    fun onRemoteInput(event: RemoteInputEvent) {
        val w = max(width, targetWidth).toFloat()
        val h = max(height, targetHeight).toFloat()
        when (event) {
            is RemoteInputEvent.MouseMove -> {
                cursorX = min(max(cursorX + event.dx * 1.4f, 0f), w)
                cursorY = min(max(cursorY + event.dy * 1.4f, 0f), h)
                lastEventSummary = "[${event.source}] MOVE dx=${event.dx}, dy=${event.dy} -> (${cursorX.toInt()}, ${cursorY.toInt()})"
            }
            is RemoteInputEvent.MouseButton -> {
                if (event.button == RemoteInputEvent.BUTTON_LEFT) leftPressed = event.pressed
                if (event.button == RemoteInputEvent.BUTTON_RIGHT) rightPressed = event.pressed
                if (event.pressed) {
                    val color = when (event.button) {
                        RemoteInputEvent.BUTTON_LEFT -> Color.parseColor("#38BDF8")
                        RemoteInputEvent.BUTTON_RIGHT -> Color.parseColor("#F472B6")
                        else -> Color.parseColor("#FBBF24")
                    }
                    ripples.add(ClickRipple(cursorX, cursorY, color, SystemClock.elapsedRealtime()))
                }
                lastEventSummary = "[${event.source}] BTN=${event.button} ${if (event.pressed) "DOWN" else "UP"}"
            }
            is RemoteInputEvent.MouseScroll -> {
                val deltaUnits = if (event.isHighRes) event.vScroll else event.vScroll * 120
                scrollAccumulator += deltaUnits
                val tag = if (event.isHighRes) "SCROLL(HiRes)" else "SCROLL"
                lastEventSummary = "[${event.source}] $tag v=${event.vScroll} h=${event.hScroll} (total=${"%.2f".format(scrollAccumulator / 120f)})"
            }
            is RemoteInputEvent.KeyEvent -> {
                val action = if (event.pressed) "DOWN" else "UP"
                val keyInfo = if (event.label.isNotEmpty()) "${event.label} (code=${event.code})" else "code=${event.code}"
                lastEventSummary = "[${event.source}] KEY $action $keyInfo mod=0x${event.modifiers.toString(16)}"
            }
        }
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        DiagLogger.i("ExtCanvas", "Surface created on display #$displayId (${width}x${height})")
        running.set(true)
        renderThread = Thread({ renderLoop() }, "ExtDisplayRender-$displayId").apply { start() }
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        DiagLogger.i("ExtCanvas", "Surface changed on display #$displayId -> ${width}x${height}")
        cursorX = cursorX.coerceIn(0f, max(1, width).toFloat())
        cursorY = cursorY.coerceIn(0f, max(1, height).toFloat())
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        DiagLogger.i("ExtCanvas", "Surface destroyed on display #$displayId")
        stopRendering()
    }

    fun stopRendering() {
        running.set(false)
        renderThread?.interrupt()
        renderThread = null
    }

    private fun renderLoop() {
        var frameCount = 0
        var lastFpsTs = SystemClock.elapsedRealtime()
        val frameBudgetMs = (1000f / refreshRate.coerceIn(30f, 120f)).toLong().coerceAtLeast(8L)

        while (running.get()) {
            val frameStart = SystemClock.elapsedRealtime()
            var canvas: Canvas? = null
            try {
                canvas = holder.lockHardwareCanvas()
                if (canvas != null) {
                    drawFrame(canvas, frameStart)
                }
            } catch (t: Throwable) {
                if (running.get()) {
                    DiagLogger.w("ExtCanvas", "Frame render error: ${t.message}")
                }
            } finally {
                if (canvas != null) {
                    try {
                        holder.unlockCanvasAndPost(canvas)
                    } catch (_: Throwable) {
                    }
                }
            }

            frameCount++
            val now = SystemClock.elapsedRealtime()
            if (now - lastFpsTs >= 1000L) {
                currentFps = frameCount
                onFpsMeasured(frameCount)
                frameCount = 0
                lastFpsTs = now
            }

            val elapsed = SystemClock.elapsedRealtime() - frameStart
            val sleepMs = frameBudgetMs - elapsed
            if (sleepMs > 1L) {
                try {
                    Thread.sleep(sleepMs)
                } catch (_: InterruptedException) {
                    break
                }
            }
        }
    }

    private fun drawFrame(canvas: Canvas, nowMs: Long) {
        val w = canvas.width.toFloat()
        val h = canvas.height.toFloat()

        // 1. Background + 1:1 pixel alignment grid
        canvas.drawRect(0f, 0f, w, h, bgPaint)
        val step = 80f
        var x = 0f
        while (x <= w) {
            canvas.drawLine(x, 0f, x, h, gridPaint)
            x += step
        }
        var y = 0f
        while (y <= h) {
            canvas.drawLine(0f, y, w, y, gridPaint)
            y += step
        }

        // 2. Full-edge neon border to verify zero black bars & 1:1 native display fill
        canvas.drawRect(3f, 3f, w - 3f, h - 3f, borderPaint)

        // 3. Smooth motion indicator (proves rendering never freezes when phone switches to WeChat!)
        val uptimeSec = (nowMs - startTimeMs) / 1000.0
        val orbCenterX = w - 180f
        val orbCenterY = 180f
        val orbRadius = 90f
        val angle = uptimeSec * 2.2
        canvas.drawCircle(orbCenterX, orbCenterY, orbRadius, cardStrokePaint)
        val dotX = orbCenterX + (orbRadius * cos(angle)).toFloat()
        val dotY = orbCenterY + (orbRadius * sin(angle)).toFloat()
        canvas.drawCircle(dotX, dotY, 14f, accentPaint)

        // 4. Diagnostic HUD Card
        val cardRect = RectF(64f, 64f, min(w - 320f, 1180f), 430f)
        canvas.drawRoundRect(cardRect, 24f, 24f, cardPaint)
        canvas.drawRoundRect(cardRect, 24f, 24f, cardStrokePaint)

        var textY = 128f
        val textX = 96f
        canvas.drawText("ExtDesk Remote — Phase 1 副屏真机验证", textX, textY, titlePaint)
        textY += 54f
        canvas.drawText(
            "Display #$displayId ($displayName) | Surface: ${canvas.width}x${canvas.height} | Mode: ${targetWidth}x${targetHeight}@${"%.1f".format(refreshRate)}Hz",
            textX, textY, bodyPaint
        )
        textY += 46f
        canvas.drawText(
            "实时帧率: ${currentFps} FPS | 后台连续运行: ${"%.1f".format(uptimeSec)}s (切回手机刷微信应持续递增)",
            textX, textY, highlightPaint
        )
        textY += 46f
        canvas.drawText("当前输入源: $activeInputLabel", textX, textY, bodyPaint)
        textY += 46f
        canvas.drawText("最近事件: $lastEventSummary", textX, textY, bodyPaint)
        textY += 46f
        canvas.drawText(
            "光标: (${cursorX.toInt()}, ${cursorY.toInt()}) | 左键:${if (leftPressed) "按住" else "松开"} 右键:${if (rightPressed) "按住" else "松开"} | 滚轮累计:$scrollAccumulator",
            textX, textY, bodyPaint
        )

        // 5. Click ripples
        val iterator = ripples.iterator()
        while (iterator.hasNext()) {
            val r = iterator.next()
            val age = nowMs - r.createdAtMs
            if (age > 650L) {
                ripples.remove(r)
            } else {
                val progress = age / 650f
                ripplePaint.color = r.color
                ripplePaint.alpha = ((1f - progress) * 255).toInt().coerceIn(0, 255)
                canvas.drawCircle(r.x, r.y, 16f + progress * 90f, ripplePaint)
            }
        }

        // 6. Virtual mouse cursor (arrow)
        val cx = cursorX.coerceIn(0f, w)
        val cy = cursorY.coerceIn(0f, h)
        val cursorPath = Path().apply {
            moveTo(cx, cy)
            lineTo(cx, cy + 32f)
            lineTo(cx + 9f, cy + 24f)
            lineTo(cx + 16f, cy + 36f)
            lineTo(cx + 21f, cy + 33f)
            lineTo(cx + 14f, cy + 21f)
            lineTo(cx + 25f, cy + 21f)
            close()
        }
        canvas.drawPath(cursorPath, cursorFillPaint)
        canvas.drawPath(cursorPath, cursorStrokePaint)
    }
}

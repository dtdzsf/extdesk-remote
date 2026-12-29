package com.extdesk.remote.ui

import android.app.Activity
import android.os.Bundle
import android.os.SystemClock
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.TextView
import com.extdesk.remote.diag.DiagLogger
import com.extdesk.remote.display.SecondaryDisplayService
import com.extdesk.remote.input.PointerCaptureBridge

/**
 * Zero-privilege AMOLED blackout shield for OnePlus 13:
 * - Pure #000000 background turns off AMOLED pixels (near-zero draw, anti burn-in).
 * - Minimum screen brightness + sticky immersive bars.
 * - Accidental-touch guard: double-tap bottom hint or double-press Volume Down to exit.
 * - Optional PointerCapture host for Route 3 (non-root pure Bluetooth mouse lock).
 */
class OledBlackoutActivity : Activity() {

    companion object {
        const val EXTRA_POINTER_CAPTURE = "extra_pointer_capture"
        private const val TAG = "OledBlackout"
    }

    private var pointerCaptureEnabled = false
    private var lastTapMs = 0L
    private var lastVolDownMs = 0L
    private lateinit var rootView: FrameLayout
    private lateinit var statusHint: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        pointerCaptureEnabled = intent.getBooleanExtra(EXTRA_POINTER_CAPTURE, false)

        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val lp = window.attributes
        lp.screenBrightness = 0.01f
        window.attributes = lp

        rootView = FrameLayout(this).apply {
            setBackgroundColor(android.graphics.Color.BLACK)
            isFocusable = true
            isFocusableInTouchMode = true
        }

        statusHint = TextView(this).apply {
            text = if (pointerCaptureEnabled) {
                "OLED 黑屏专注模式 (蓝牙鼠标已锁定)\n双击屏幕或连按两次音量下键唤醒"
            } else {
                "OLED 纯黑省电模式\n双击屏幕或连按两次音量下键唤醒"
            }
            setTextColor(android.graphics.Color.argb(72, 148, 163, 184))
            textSize = 12f
            gravity = Gravity.CENTER
            setPadding(32, 32, 32, 64)
        }

        rootView.addView(
            statusHint,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            )
        )

        // Fade hint almost invisible after 4s to prevent any OLED static burn-in
        statusHint.postDelayed({
            statusHint.animate().alpha(0.06f).setDuration(1200L).start()
        }, 4000L)

        rootView.setOnTouchListener { _, event ->
            if (event.action == MotionEvent.ACTION_DOWN) {
                val now = SystemClock.elapsedRealtime()
                if (now - lastTapMs < 350L) {
                    DiagLogger.i(TAG, "Double-tap wake from OLED blackout")
                    finish()
                } else {
                    lastTapMs = now
                    statusHint.alpha = 0.35f
                    statusHint.postDelayed({ statusHint.alpha = 0.06f }, 1500L)
                }
            }
            true
        }

        if (pointerCaptureEnabled) {
            PointerCaptureBridge.attach(rootView) { event ->
                SecondaryDisplayService.dispatchInputEvent(event)
            }
        }

        setContentView(rootView)
        hideSystemBars()
        DiagLogger.i(TAG, "OLED blackout active (pointerCapture=$pointerCaptureEnabled)")
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            hideSystemBars()
            if (pointerCaptureEnabled) {
                rootView.requestFocus()
                rootView.requestPointerCapture()
            }
        }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) {
            val now = SystemClock.elapsedRealtime()
            if (now - lastVolDownMs < 450L) {
                DiagLogger.i(TAG, "Double Volume-Down wake from OLED blackout")
                finish()
                return true
            }
            lastVolDownMs = now
            return true
        }
        if (pointerCaptureEnabled && event != null) {
            PointerCaptureBridge.handleKeyEvent(event, pressed = true)?.let {
                SecondaryDisplayService.dispatchInputEvent(it)
                return true
            }
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent?): Boolean {
        if (pointerCaptureEnabled && event != null && keyCode != KeyEvent.KEYCODE_VOLUME_DOWN) {
            PointerCaptureBridge.handleKeyEvent(event, pressed = false)?.let {
                SecondaryDisplayService.dispatchInputEvent(it)
                return true
            }
        }
        return super.onKeyUp(keyCode, event)
    }

    override fun onDestroy() {
        if (pointerCaptureEnabled) {
            try {
                rootView.releasePointerCapture()
            } catch (_: Throwable) {
            }
        }
        super.onDestroy()
    }

    private fun hideSystemBars() {
        window.insetsController?.let { controller ->
            controller.hide(WindowInsets.Type.statusBars() or WindowInsets.Type.navigationBars())
            controller.systemBarsBehavior =
                WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    }
}

package com.extdesk.remote.input

import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import kotlin.math.roundToInt

/**
 * Route 3 (Zero-Root Fallback): Attaches Android's View.OnCapturedPointerListener so
 * pure Bluetooth mice stay locked to the external display while OledBlackoutActivity
 * (or MainActivity) is in foreground focus.
 */
object PointerCaptureBridge {

    fun attach(view: View, onEvent: (RemoteInputEvent) -> Unit) {
        view.setOnCapturedPointerListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_MOVE, MotionEvent.ACTION_HOVER_MOVE -> {
                    val dx = event.x.roundToInt()
                    val dy = event.y.roundToInt()
                    if (dx != 0 || dy != 0) {
                        onEvent(RemoteInputEvent.MouseMove(dx, dy, "BT-CAP"))
                    }
                    true
                }
                MotionEvent.ACTION_BUTTON_PRESS -> {
                    mapButton(event.actionButton)?.let { btn ->
                        onEvent(RemoteInputEvent.MouseButton(btn, true, "BT-CAP"))
                    }
                    true
                }
                MotionEvent.ACTION_BUTTON_RELEASE -> {
                    mapButton(event.actionButton)?.let { btn ->
                        onEvent(RemoteInputEvent.MouseButton(btn, false, "BT-CAP"))
                    }
                    true
                }
                MotionEvent.ACTION_SCROLL -> {
                    val v = event.getAxisValue(MotionEvent.AXIS_VSCROLL).roundToInt()
                    val h = event.getAxisValue(MotionEvent.AXIS_HSCROLL).roundToInt()
                    if (v != 0 || h != 0) {
                        onEvent(RemoteInputEvent.MouseScroll(v, h, "BT-CAP"))
                    }
                    true
                }
                else -> false
            }
        }
    }

    fun handleKeyEvent(event: KeyEvent, pressed: Boolean): RemoteInputEvent.KeyEvent? {
        if (event.repeatCount > 0) return null
        val label = KeyEvent.keyCodeToString(event.keyCode).removePrefix("KEYCODE_")
        return RemoteInputEvent.KeyEvent(
            code = event.keyCode,
            pressed = pressed,
            modifiers = event.metaState,
            label = label,
            source = "BT-CAP"
        )
    }

    private fun mapButton(actionButton: Int): Int? = when (actionButton) {
        MotionEvent.BUTTON_PRIMARY -> RemoteInputEvent.BUTTON_LEFT
        MotionEvent.BUTTON_SECONDARY -> RemoteInputEvent.BUTTON_RIGHT
        MotionEvent.BUTTON_TERTIARY -> RemoteInputEvent.BUTTON_MIDDLE
        MotionEvent.BUTTON_BACK -> RemoteInputEvent.BUTTON_SIDE_1
        MotionEvent.BUTTON_FORWARD -> RemoteInputEvent.BUTTON_SIDE_2
        else -> null
    }
}

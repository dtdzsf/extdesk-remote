package com.extdesk.remote.input

/**
 * Normalized low-latency input events designed to drive both the Phase 1
 * external display test cursor and Phase 2 Moonlight NvConnection calls.
 */
sealed class RemoteInputEvent {
    data class MouseMove(val dx: Int, val dy: Int, val source: String) : RemoteInputEvent()
    data class MouseButton(val button: Int, val pressed: Boolean, val source: String) : RemoteInputEvent()
    data class MouseScroll(val vScroll: Int, val hScroll: Int = 0, val source: String) : RemoteInputEvent()
    data class KeyEvent(
        val code: Int,
        val pressed: Boolean,
        val modifiers: Int = 0,
        val label: String = "",
        val source: String
    ) : RemoteInputEvent()

    companion object {
        const val BUTTON_LEFT = 1
        const val BUTTON_MIDDLE = 2
        const val BUTTON_RIGHT = 3
        const val BUTTON_SIDE_1 = 4
        const val BUTTON_SIDE_2 = 5
    }
}

enum class InputMode(val title: String, val subtitle: String) {
    USB_HID("USB HID 独占 (免Root)", "通过扩展坞 USB 接口夺权，系统完全不可见"),
    ROOT_EVDEV("Root 蓝牙/Evdev 独占", "通过 EVIOCGRAB 独占蓝牙键鼠节点，真双焦点"),
    POINTER_CAPTURE("PointerCapture 兜底 (免Root)", "前台/黑屏遮罩锁定蓝牙鼠标不跑回手机")
}

data class InputDeviceCandidate(
    val id: String,
    val name: String,
    val transport: String,
    val details: String,
    val mode: InputMode
)

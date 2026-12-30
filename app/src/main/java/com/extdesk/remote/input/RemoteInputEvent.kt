package com.extdesk.remote.input

/**
 * Normalized low-latency input events designed to drive both the offline
 * diagnostic canvas and live Moonlight/Sunshine/Apollo NvConnection calls.
 */
sealed class RemoteInputEvent {
    data class MouseMove(val dx: Int, val dy: Int, val source: String) : RemoteInputEvent()
    data class MouseButton(val button: Int, val pressed: Boolean, val source: String) : RemoteInputEvent()

    /**
     * When [isHighRes] is true, [vScroll] and [hScroll] are already in standard Windows
     * WHEEL_DELTA (120 units = 1 notch) high-resolution increments (e.g. MX Master 3S MagSpeed).
     * When false, they represent coarse wheel clicks (multiplied by 120 when sent to Moonlight).
     */
    data class MouseScroll(
        val vScroll: Int,
        val hScroll: Int = 0,
        val source: String,
        val isHighRes: Boolean = false
    ) : RemoteInputEvent()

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
    SHIZUKU_EVDEV("Shizuku 蓝牙独占 (免Root·推荐)", "无需 Root 与扩展坞，直接通过 Shizuku 对蓝牙键鼠执行 EVIOCGRAB，支持断线重连自动独占与高精度滚轮"),
    USB_HID("USB HID 独占 (免Root)", "通过扩展坞 USB 接口夺权，系统完全不可见，真双焦点"),
    ROOT_EVDEV("Root 蓝牙/Evdev 独占", "通过 su 对蓝牙键鼠节点执行 EVIOCGRAB，真双焦点"),
    POINTER_CAPTURE("PointerCapture 兜底 (免Root)", "前台/黑屏遮罩锁定蓝牙鼠标不跑回手机")
}

data class InputDeviceCandidate(
    val id: String,
    val name: String,
    val transport: String,
    val details: String,
    val mode: InputMode,
    /** Stable identity across reconnects (e.g. "MX Master 3S B Mouse|046d:b035"). */
    val signature: String = name
)

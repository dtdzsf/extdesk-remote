package com.extdesk.remote.input

import android.content.Context
import com.extdesk.remote.diag.DiagLogger
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class InputEngineState(
    val selectedMode: InputMode = InputMode.USB_HID,
    val rootAvailable: Boolean = false,
    val active: Boolean = false,
    val statusText: String = "未启动输入独占",
    val usbDevices: List<InputDeviceCandidate> = emptyList(),
    val evdevDevices: List<InputDeviceCandidate> = emptyList(),
    val grabbedDeviceIds: Set<String> = emptySet()
)

class ExclusiveInputCoordinator(
    context: Context,
    private val onEvent: (RemoteInputEvent) -> Unit,
    private val onActiveLabelChanged: (String) -> Unit
) {
    private val _state = MutableStateFlow(InputEngineState())
    val state: StateFlow<InputEngineState> = _state.asStateFlow()

    private val usbProvider = UsbHidExclusiveProvider(
        context = context,
        onEvent = onEvent,
        onStatusChanged = { active, msg ->
            _state.value = _state.value.copy(active = active, statusText = msg)
            onActiveLabelChanged(msg)
        }
    )

    private val rootProvider = RootEvdevGrabProvider(
        context = context,
        onEvent = onEvent,
        onStatusChanged = { active, msg ->
            _state.value = _state.value.copy(active = active, statusText = msg)
            onActiveLabelChanged(msg)
        }
    )

    fun refreshDevices() {
        val usb = usbProvider.listHidDevices()
        val rootOk = rootProvider.isRootAvailable()
        val evdev = if (rootOk) rootProvider.listEvdevDevices() else emptyList()

        DiagLogger.i(
            "InputCoord",
            "Scanned input devices | USB HID=${usb.size}, Root=$rootOk, Evdev=${evdev.size}"
        )
        usb.forEach { DiagLogger.i("InputCoord", "  USB: ${it.name} (${it.details})") }
        evdev.forEach { DiagLogger.i("InputCoord", "  EVDEV: ${it.name} (${it.details})") }

        _state.value = _state.value.copy(
            rootAvailable = rootOk,
            usbDevices = usb,
            evdevDevices = evdev
        )
    }

    fun selectMode(mode: InputMode) {
        if (_state.value.selectedMode != mode) {
            stopActiveGrab()
            _state.value = _state.value.copy(
                selectedMode = mode,
                grabbedDeviceIds = emptySet(),
                statusText = when (mode) {
                    InputMode.POINTER_CAPTURE -> "请点击下方「OLED 黑屏专注模式」以锁定蓝牙鼠标"
                    else -> "请选择设备并启动独占"
                }
            )
            onActiveLabelChanged(_state.value.statusText)
        }
    }

    fun startUsbGrab(deviceId: String) {
        stopActiveGrab()
        _state.value = _state.value.copy(
            selectedMode = InputMode.USB_HID,
            grabbedDeviceIds = setOf(deviceId)
        )
        usbProvider.start(deviceId)
    }

    fun startRootEvdevGrab(eventPaths: List<String>) {
        stopActiveGrab()
        _state.value = _state.value.copy(
            selectedMode = InputMode.ROOT_EVDEV,
            grabbedDeviceIds = eventPaths.toSet()
        )
        rootProvider.start(eventPaths)
    }

    fun stopActiveGrab() {
        usbProvider.stop()
        rootProvider.stop()
        _state.value = _state.value.copy(
            active = false,
            grabbedDeviceIds = emptySet(),
            statusText = "输入独占已停止"
        )
        onActiveLabelChanged("未接管输入")
    }

    fun destroy() {
        usbProvider.destroy()
        rootProvider.stop()
    }
}

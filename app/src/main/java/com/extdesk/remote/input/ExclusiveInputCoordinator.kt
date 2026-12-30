package com.extdesk.remote.input

import android.content.Context
import com.extdesk.remote.diag.DiagLogger
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class InputEngineState(
    val selectedMode: InputMode = InputMode.SHIZUKU_EVDEV,
    val rootAvailable: Boolean = false,
    val shizukuReady: Boolean = false,
    val active: Boolean = false,
    val statusText: String = "未启动输入独占",
    val usbDevices: List<InputDeviceCandidate> = emptyList(),
    val evdevDevices: List<InputDeviceCandidate> = emptyList(),
    val grabbedDeviceIds: Set<String> = emptySet(),
    val rememberedEvdevSignatures: Set<String> = emptySet(),
    val autoRegrabEnabled: Boolean = true,
    val autoRegrabPausedByUser: Boolean = false
)

class ExclusiveInputCoordinator(
    context: Context,
    private val onEvent: (RemoteInputEvent) -> Unit,
    private val onActiveLabelChanged: (String) -> Unit
) {
    companion object {
        private const val TAG = "InputCoord"
        private const val PREFS_NAME = "extdesk_input_prefs"
        private const val KEY_REMEMBERED_SIGS = "remembered_evdev_sigs"
        private const val KEY_AUTO_REGRAB = "auto_regrab_enabled"
        private const val KEY_PREFERRED_MODE = "preferred_evdev_mode"

        /**
         * Pure helper for matching scanned devices against remembered signatures
         * (stable across Bluetooth reconnects when /dev/input/eventN numbers change).
         */
        fun matchRememberedPaths(
            scanned: List<InputDeviceCandidate>,
            rememberedSignatures: Set<String>
        ): List<String> {
            if (rememberedSignatures.isEmpty()) return emptyList()
            return scanned.filter { it.signature in rememberedSignatures }.map { it.id }
        }
    }

    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val _state = MutableStateFlow(loadInitialState())
    val state: StateFlow<InputEngineState> = _state.asStateFlow()

    @Volatile
    private var manuallyReleased = false

    private val statusCallback: (Boolean, String) -> Unit = { active, msg ->
        _state.value = _state.value.copy(
            active = active,
            statusText = msg,
            grabbedDeviceIds = if (active) evdevProvider.getActiveGrabbedPaths().ifEmpty { _state.value.grabbedDeviceIds } else emptySet()
        )
        onActiveLabelChanged(msg)
    }

    private val usbProvider = UsbHidExclusiveProvider(context, onEvent, statusCallback)
    private val evdevProvider = EvdevGrabProvider(
        context = context,
        onEvent = onEvent,
        onStatusChanged = statusCallback,
        onDeviceDetached = { detachedPath ->
            _state.value = _state.value.copy(
                grabbedDeviceIds = _state.value.grabbedDeviceIds - detachedPath
            )
        },
        onHotkeyUngrab = {
            manuallyReleased = true
            _state.value = _state.value.copy(autoRegrabPausedByUser = true)
        }
    )

    private fun loadInitialState(): InputEngineState {
        val savedSigs = prefs.getStringSet(KEY_REMEMBERED_SIGS, emptySet())?.toSet() ?: emptySet()
        val autoRegrab = prefs.getBoolean(KEY_AUTO_REGRAB, true)
        val savedModeName = prefs.getString(KEY_PREFERRED_MODE, InputMode.SHIZUKU_EVDEV.name)
        val savedMode = InputMode.entries.firstOrNull { it.name == savedModeName } ?: InputMode.SHIZUKU_EVDEV
        return InputEngineState(
            selectedMode = savedMode,
            rememberedEvdevSignatures = savedSigs,
            autoRegrabEnabled = autoRegrab
        )
    }

    fun setAutoRegrabEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_AUTO_REGRAB, enabled).apply()
        if (enabled) manuallyReleased = false
        _state.value = _state.value.copy(
            autoRegrabEnabled = enabled,
            autoRegrabPausedByUser = if (enabled) false else _state.value.autoRegrabPausedByUser
        )
        DiagLogger.i(TAG, "Auto-regrab on Bluetooth reconnect -> $enabled")
    }

    fun clearRememberedDevices() {
        prefs.edit().remove(KEY_REMEMBERED_SIGS).apply()
        _state.value = _state.value.copy(rememberedEvdevSignatures = emptySet())
        DiagLogger.i(TAG, "Cleared remembered Bluetooth/Evdev devices")
    }

    fun refreshDevices(allowAutoRegrab: Boolean = true) {
        val usb = usbProvider.listHidDevices()
        val rootOk = evdevProvider.isRootAvailable()
        val shizukuOk = evdevProvider.isShizukuReady()

        val cur = _state.value
        val backend = when {
            cur.selectedMode == InputMode.ROOT_EVDEV && rootOk -> EvdevBackend.ROOT
            shizukuOk -> EvdevBackend.SHIZUKU
            rootOk -> EvdevBackend.ROOT
            else -> null
        }
        val evdev = backend?.let { evdevProvider.listDevices(it) } ?: emptyList()

        DiagLogger.i(
            TAG,
            "Scanned input devices | USB HID=${usb.size}, Root=$rootOk, Shizuku=$shizukuOk, Evdev=${evdev.size} (via ${backend?.label ?: "none"})"
        )
        usb.forEach { DiagLogger.i(TAG, "  USB: ${it.name} (${it.details})") }
        evdev.forEach { DiagLogger.i(TAG, "  EVDEV: ${it.name} (${it.details})") }

        _state.value = _state.value.copy(
            rootAvailable = rootOk,
            shizukuReady = shizukuOk,
            usbDevices = usb,
            evdevDevices = evdev
        )

        if (allowAutoRegrab && backend != null) {
            tryAutoRegrab(evdev, backend)
        }
    }

    private fun tryAutoRegrab(scanned: List<InputDeviceCandidate>, backend: EvdevBackend) {
        val st = _state.value
        if (!st.autoRegrabEnabled || manuallyReleased) return
        if (st.selectedMode != InputMode.SHIZUKU_EVDEV && st.selectedMode != InputMode.ROOT_EVDEV) return
        if (st.rememberedEvdevSignatures.isEmpty()) return

        val matchedPaths = matchRememberedPaths(scanned, st.rememberedEvdevSignatures)
        if (matchedPaths.isEmpty()) return

        val currentlyGrabbed = evdevProvider.getActiveGrabbedPaths()
        if (matchedPaths.toSet() == currentlyGrabbed && st.active) {
            return // All currently connected remembered devices are already grabbed
        }

        val targetMode = if (backend == EvdevBackend.ROOT) InputMode.ROOT_EVDEV else InputMode.SHIZUKU_EVDEV
        DiagLogger.i(
            TAG,
            "Auto-regrab triggered on Bluetooth reconnect -> grabbing ${matchedPaths.joinToString()} via ${backend.label}"
        )
        startEvdevGrab(matchedPaths, targetMode, rememberSelection = false)
    }

    fun selectMode(mode: InputMode) {
        if (_state.value.selectedMode != mode) {
            stopActiveGrab(manual = true)
            if (mode == InputMode.SHIZUKU_EVDEV || mode == InputMode.ROOT_EVDEV) {
                prefs.edit().putString(KEY_PREFERRED_MODE, mode.name).apply()
            }
            _state.value = _state.value.copy(
                selectedMode = mode,
                grabbedDeviceIds = emptySet(),
                statusText = when (mode) {
                    InputMode.POINTER_CAPTURE -> "请点击「OLED 黑屏 + 锁蓝牙鼠标」以锁定蓝牙鼠标"
                    else -> "请选择设备并启动独占"
                }
            )
            onActiveLabelChanged(_state.value.statusText)
        }
    }

    fun startUsbGrab(deviceId: String) {
        stopActiveGrab(manual = false)
        _state.value = _state.value.copy(
            selectedMode = InputMode.USB_HID,
            grabbedDeviceIds = setOf(deviceId)
        )
        usbProvider.start(deviceId)
    }

    fun startEvdevGrab(
        eventPaths: List<String>,
        mode: InputMode,
        rememberSelection: Boolean = true
    ) {
        evdevProvider.stop()
        usbProvider.stop()
        manuallyReleased = false

        val backend = if (mode == InputMode.ROOT_EVDEV) EvdevBackend.ROOT else EvdevBackend.SHIZUKU

        var remembered = _state.value.rememberedEvdevSignatures
        if (rememberSelection) {
            val pickedSigs = _state.value.evdevDevices
                .filter { it.id in eventPaths }
                .map { it.signature }
                .toSet()
            if (pickedSigs.isNotEmpty()) {
                remembered = pickedSigs
                prefs.edit()
                    .putStringSet(KEY_REMEMBERED_SIGS, remembered)
                    .putString(KEY_PREFERRED_MODE, mode.name)
                    .apply()
                DiagLogger.i(TAG, "Remembered Bluetooth/Evdev device(s) for auto-regrab: $remembered")
            }
        }

        _state.value = _state.value.copy(
            selectedMode = mode,
            grabbedDeviceIds = eventPaths.toSet(),
            rememberedEvdevSignatures = remembered,
            autoRegrabPausedByUser = false
        )
        evdevProvider.start(eventPaths, backend)
    }

    fun stopActiveGrab(manual: Boolean = true) {
        if (manual) {
            manuallyReleased = true
        }
        usbProvider.stop()
        evdevProvider.stop()
        _state.value = _state.value.copy(
            active = false,
            grabbedDeviceIds = emptySet(),
            autoRegrabPausedByUser = manual,
            statusText = if (manual) "输入独占已手动停止" else "输入独占已停止"
        )
        onActiveLabelChanged("未接管输入")
    }

    fun destroy() {
        usbProvider.destroy()
        evdevProvider.stop()
    }
}

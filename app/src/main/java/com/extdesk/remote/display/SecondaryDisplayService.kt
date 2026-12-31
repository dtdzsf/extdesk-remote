package com.extdesk.remote.display

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Presentation
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.input.InputManager
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.view.Display
import android.view.Gravity
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import androidx.core.app.NotificationCompat
import com.extdesk.remote.diag.DiagLogger
import com.extdesk.remote.input.ExclusiveInputCoordinator
import com.extdesk.remote.input.InputEngineState
import com.extdesk.remote.input.InputMode
import com.extdesk.remote.input.LogiEasySwitchTrigger
import com.extdesk.remote.input.RemoteInputEvent
import com.extdesk.remote.power.InternalDisplayPowerController
import com.extdesk.remote.stream.ExternalWindowStrategy
import com.extdesk.remote.stream.HostRepository
import com.extdesk.remote.stream.SavedHost
import com.extdesk.remote.stream.StreamPreferences
import com.extdesk.remote.stream.StreamSessionManager
import com.extdesk.remote.stream.StreamSessionState
import com.extdesk.remote.stream.StreamStatus
import com.extdesk.remote.stream.TrafficSummary
import com.extdesk.remote.ui.MainActivity
import com.limelight.binding.crypto.AndroidCryptoProvider
import com.limelight.nvstream.http.ComputerDetails
import com.limelight.nvstream.http.NvApp
import com.limelight.nvstream.http.NvHTTP
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class ExternalDisplayInfo(
    val displayId: Int,
    val name: String,
    val width: Int,
    val height: Int,
    val refreshRate: Float,
    val supportedModesSummary: String
)

enum class ExternalContentMode {
    NONE,
    PRIVACY_CURTAIN,
    DIAGNOSTIC_CANVAS,
    REMOTE_STREAM
}

data class ServiceRuntimeState(
    val serviceRunning: Boolean = false,
    val overlayAttached: Boolean = false,
    val contentMode: ExternalContentMode = ExternalContentMode.NONE,
    val externalDisplay: ExternalDisplayInfo? = null,
    val diagnosticFps: Int = 0,
    val lastError: String? = null
)

private data class PendingStreamRequest(
    val host: SavedHost,
    val app: NvApp,
    val prefs: StreamPreferences,
    val uniqueId: String,
    val cryptoProvider: AndroidCryptoProvider
)

/**
 * Core Background Foreground Service of ExtDesk Remote.
 *
 * Owns:
 * 1) Multi-OEM external display detection (DisplayManager hot-plug listener).
 * 2) Dual-strategy external display window host (TYPE_APPLICATION_OVERLAY default + Presentation fallback).
 * 3) Headless Sunshine / Apollo Moonlight streaming session (MediaCodec -> external SurfaceView).
 * 4) Offline hardware diagnostic canvas mode.
 * 5) Three-tier exclusive input coordinator (USB HID / Root Evdev / PointerCapture).
 */
class SecondaryDisplayService : Service() {

    companion object {
        private const val TAG = "ExtDisplaySrv"
        private const val CHANNEL_ID = "extdesk_stream_channel"
        private const val NOTIFICATION_ID = 2001

        const val ACTION_START = "com.extdesk.remote.ACTION_START"
        const val ACTION_STOP = "com.extdesk.remote.ACTION_STOP"
        const val ACTION_WAKE_INTERNAL = "com.extdesk.remote.ACTION_WAKE_INTERNAL"
        const val ACTION_STOP_STREAM = "com.extdesk.remote.ACTION_STOP_STREAM"
        const val ACTION_QUIT_SESSION = "com.extdesk.remote.ACTION_QUIT_SESSION"

        private val _serviceState = MutableStateFlow(ServiceRuntimeState())
        val serviceState: StateFlow<ServiceRuntimeState> = _serviceState.asStateFlow()

        private val _inputState = MutableStateFlow(InputEngineState())
        val inputState: StateFlow<InputEngineState> = _inputState.asStateFlow()

        private val _streamState = MutableStateFlow(StreamSessionState())
        val streamState: StateFlow<StreamSessionState> = _streamState.asStateFlow()

        private val _trafficSummary = MutableStateFlow(TrafficSummary())
        val trafficSummary: StateFlow<TrafficSummary> = _trafficSummary.asStateFlow()

        @Volatile
        private var instance: SecondaryDisplayService? = null

        fun ensureStarted(context: Context) {
            if (instance == null) {
                val intent = Intent(context, SecondaryDisplayService::class.java).apply {
                    action = ACTION_START
                }
                context.startForegroundService(intent)
            } else {
                instance?.scanExternalDisplay()
            }
        }

        fun stopService(context: Context) {
            val intent = Intent(context, SecondaryDisplayService::class.java).apply {
                action = ACTION_STOP
            }
            context.startService(intent)
        }

        fun isExternalDisplayAttached(): Boolean = _serviceState.value.externalDisplay != null

        fun startDiagnosticCanvas(context: Context, strategy: ExternalWindowStrategy = ExternalWindowStrategy.OVERLAY) {
            ensureStarted(context)
            Handler(Looper.getMainLooper()).postDelayed({
                instance?.mountDiagnosticCanvas(strategy)
            }, 250L)
        }

        fun startRemoteStream(
            context: Context,
            host: SavedHost,
            app: NvApp,
            prefs: StreamPreferences,
            uniqueId: String,
            cryptoProvider: AndroidCryptoProvider
        ) {
            ensureStarted(context)
            val req = PendingStreamRequest(host, app, prefs, uniqueId, cryptoProvider)
            Handler(Looper.getMainLooper()).postDelayed({
                instance?.mountRemoteStream(req)
            }, 250L)
        }

        fun stopRemoteStream() {
            instance?.stopActiveStreamAndDetach("user_pause_stream")
        }

        fun quitRemoteSession() {
            instance?.stopAndQuitRemoteSession()
        }

        fun sendUtf8Text(text: String) {
            instance?.streamManager?.sendUtf8Text(text)
        }

        fun updateMouseSensitivity(sens: Float) {
            instance?.streamManager?.setMouseSensitivity(sens)
        }

        fun setHudVisible(visible: Boolean) {
            instance?.updateHudVisibility(visible)
        }

        fun setAutoPrivacyCurtain(enabled: Boolean) {
            instance?.updateAutoPrivacyCurtain(enabled)
        }

        fun applyLiveBitrate(newBitrateMbps: Int) {
            instance?.reapplyStreamBitrate(newBitrateMbps)
        }

        fun resetTrafficStats() {
            instance?.streamManager?.resetTrafficTotals()
            instance?.syncStates()
        }

        fun dispatchInputEvent(event: RemoteInputEvent) {
            val srv = instance ?: return
            srv.streamManager?.dispatchInput(event)
            srv.diagCanvasView?.onRemoteInput(event)
        }

        fun refreshInputDevices() {
            instance?.refreshInputDevicesAsync()
        }

        fun selectInputMode(mode: InputMode) {
            instance?.inputCoordinator?.selectMode(mode)
            instance?.syncStates()
            instance?.refreshInputDevicesAsync()
        }

        fun startUsbGrab(deviceId: String) {
            instance?.inputCoordinator?.startUsbGrab(deviceId)
            instance?.syncStates()
        }

        fun startEvdevGrab(paths: List<String>, mode: InputMode) {
            instance?.inputCoordinator?.startEvdevGrab(paths, mode)
            instance?.syncStates()
        }

        fun stopInputGrab() {
            instance?.inputCoordinator?.stopActiveGrab(manual = true)
            instance?.syncStates()
        }

        fun setAutoRegrabEnabled(enabled: Boolean) {
            instance?.inputCoordinator?.setAutoRegrabEnabled(enabled)
            instance?.syncStates()
            if (enabled) instance?.refreshInputDevicesAsync()
        }

        fun clearRememberedDevices() {
            instance?.inputCoordinator?.clearRememberedDevices()
            instance?.syncStates()
        }

        fun setLogiEasySwitchEnabled(enabled: Boolean) {
            instance?.inputCoordinator?.setLogiEasySwitchEnabled(enabled)
            instance?.syncStates()
        }

        fun setLogiEasySwitchTrigger(trigger: LogiEasySwitchTrigger) {
            instance?.inputCoordinator?.setLogiEasySwitchTrigger(trigger)
            instance?.syncStates()
        }

        fun setLogiEasySwitchTargetHost(targetHostIndex: Int) {
            instance?.inputCoordinator?.setLogiEasySwitchTargetHost(targetHostIndex)
            instance?.syncStates()
        }

        fun triggerLogiEasySwitchNow(targetHostIndex: Int) {
            instance?.inputCoordinator?.triggerLogiEasySwitch(targetHostIndex)
            instance?.syncStates()
        }
    }

    private lateinit var displayManager: DisplayManager
    private lateinit var inputManager: InputManager
    private var streamWakeLock: PowerManager.WakeLock? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private val debouncedInputScan = Runnable { refreshInputDevicesAsync() }

    private var externalWindowManager: WindowManager? = null
    private var mountedView: View? = null
    private var fallbackPresentation: Presentation? = null
    private var diagCanvasView: ExternalDisplayCanvasView? = null
    private var hudOverlayView: StreamHudOverlayView? = null

    @Volatile
    private var activeStreamRequest: PendingStreamRequest? = null

    @Volatile
    private var activeStreamSurface: Surface? = null

    @Volatile
    private var activeExternalInfo: ExternalDisplayInfo? = null

    @Volatile
    private var hudVisible: Boolean = true

    @Volatile
    private var autoPrivacyCurtain: Boolean = true

    @Volatile
    private var preferredWindowStrategy: ExternalWindowStrategy = ExternalWindowStrategy.OVERLAY

    @Volatile
    private var bitrateSwitchingNote: String? = null

    private val bitrateSwitchLock = Any()

    private var inputCoordinator: ExclusiveInputCoordinator? = null
    private var streamManager: StreamSessionManager? = null
    private var streamStateCollectorThread: Thread? = null

    private val inputDeviceListener = object : InputManager.InputDeviceListener {
        override fun onInputDeviceAdded(deviceId: Int) {
            DiagLogger.i(TAG, "InputDevice added (id=$deviceId) -> scheduling debounced Bluetooth/HID scan")
            mainHandler.removeCallbacks(debouncedInputScan)
            mainHandler.postDelayed(debouncedInputScan, 650L)
        }

        override fun onInputDeviceRemoved(deviceId: Int) {
            DiagLogger.i(TAG, "InputDevice removed (id=$deviceId) -> scheduling device list refresh")
            mainHandler.removeCallbacks(debouncedInputScan)
            mainHandler.postDelayed(debouncedInputScan, 500L)
        }

        override fun onInputDeviceChanged(deviceId: Int) {}
    }

    private val usbHotplugReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val action = intent?.action ?: return
            if (action == UsbManager.ACTION_USB_DEVICE_ATTACHED ||
                action == UsbManager.ACTION_USB_DEVICE_DETACHED
            ) {
                DiagLogger.i(TAG, "USB event: $action -> rescanning input devices")
                refreshInputDevicesAsync()
            }
        }
    }

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) {
            DiagLogger.i(TAG, "Display added: #$displayId")
            scanExternalDisplay()
        }

        override fun onDisplayRemoved(displayId: Int) {
            DiagLogger.w(TAG, "Display removed: #$displayId")
            if (_serviceState.value.externalDisplay?.displayId == displayId) {
                stopActiveStreamAndDetach("external_display_removed")
                InternalDisplayPowerController.onExternalDisplayDetached()
                scanExternalDisplay()
            }
        }

        override fun onDisplayChanged(displayId: Int) {
            if (_serviceState.value.externalDisplay?.displayId == displayId) {
                DiagLogger.i(TAG, "Display changed: #$displayId")
                scanExternalDisplay()
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
        displayManager = getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
        inputManager = getSystemService(Context.INPUT_SERVICE) as InputManager
        val savedPrefs = HostRepository(this).loadStreamPreferences()
        autoPrivacyCurtain = savedPrefs.autoPrivacyCurtain
        preferredWindowStrategy = savedPrefs.windowStrategy
        hudVisible = savedPrefs.showPerformanceHud
        createNotificationChannel()

        streamManager = StreamSessionManager(this)
        _trafficSummary.value = streamManager!!.trafficSummary.value
        inputCoordinator = ExclusiveInputCoordinator(
            context = this,
            onEvent = { event ->
                streamManager?.dispatchInput(event)
                diagCanvasView?.onRemoteInput(event)
            },
            onActiveLabelChanged = { label ->
                diagCanvasView?.setInputBackendStatus(label)
                syncStates()
            }
        )

        // Bridge StreamSessionManager & InputCoordinator StateFlows into companion StateFlows + external HUD
        streamStateCollectorThread = Thread({
            var last: StreamSessionState? = null
            var lastTraffic: TrafficSummary? = null
            var lastInput: InputEngineState? = null
            while (instance === this) {
                val curInput = inputCoordinator?.state?.value
                if (curInput != null && curInput != lastInput) {
                    _inputState.value = curInput
                    lastInput = curInput
                }
                val cur = streamManager?.state?.value
                val curTraffic = streamManager?.trafficSummary?.value
                if (curTraffic != null && curTraffic != lastTraffic) {
                    _trafficSummary.value = curTraffic
                    lastTraffic = curTraffic
                }
                if (cur != null && cur != last) {
                    _streamState.value = cur
                    if (cur.status == StreamStatus.STREAMING) {
                        bitrateSwitchingNote = null
                    }
                    val inputLabel = inputCoordinator?.state?.value?.statusText ?: "未接管"
                    hudOverlayView?.updateTelemetry(cur, inputLabel, bitrateSwitchingNote)
                    last = cur
                    mainHandler.post { updateNotification() }
                }
                try {
                    Thread.sleep(150L)
                } catch (_: InterruptedException) {
                    break
                }
            }
        }, "StreamStateSync").apply { start() }

        displayManager.registerDisplayListener(displayListener, mainHandler)
        inputManager.registerInputDeviceListener(inputDeviceListener, mainHandler)
        val usbFilter = IntentFilter().apply {
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
        }
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(usbHotplugReceiver, usbFilter, Context.RECEIVER_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            registerReceiver(usbHotplugReceiver, usbFilter)
        }
        _serviceState.value = _serviceState.value.copy(serviceRunning = true)
        DiagLogger.i(TAG, "SecondaryDisplayService created")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_WAKE_INTERNAL -> {
                InternalDisplayPowerController.restoreInternalPanel()
                return START_STICKY
            }
            ACTION_STOP_STREAM -> {
                stopActiveStreamAndDetach("notification_pause")
                return START_STICKY
            }
            ACTION_QUIT_SESSION -> {
                stopAndQuitRemoteSession()
                return START_STICKY
            }
        }

        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(
                NOTIFICATION_ID,
                buildNotification(),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
        } else {
            startForeground(NOTIFICATION_ID, buildNotification())
        }

        scanExternalDisplay()
        refreshInputDevicesAsync()
        return START_STICKY
    }

    override fun onDestroy() {
        DiagLogger.i(TAG, "SecondaryDisplayService destroying")
        InternalDisplayPowerController.restoreInternalPanel()
        stopActiveStreamAndDetach("service_destroyed")
        inputCoordinator?.destroy()
        inputCoordinator = null
        streamStateCollectorThread?.interrupt()
        streamStateCollectorThread = null
        try {
            mainHandler.removeCallbacks(debouncedInputScan)
            inputManager.unregisterInputDeviceListener(inputDeviceListener)
        } catch (_: Throwable) {
        }
        try {
            unregisterReceiver(usbHotplugReceiver)
        } catch (_: Throwable) {
        }
        try {
            displayManager.unregisterDisplayListener(displayListener)
        } catch (_: Throwable) {
        }
        _serviceState.value = ServiceRuntimeState(serviceRunning = false)
        _streamState.value = StreamSessionState()
        instance = null
        super.onDestroy()
    }

    private fun refreshInputDevicesAsync() {
        Thread({
            inputCoordinator?.refreshDevices()
            syncStates()
        }, "InputDeviceScanner").start()
    }

    private fun syncStates() {
        inputCoordinator?.let { _inputState.value = it.state.value }
        streamManager?.let {
            _streamState.value = it.state.value
            _trafficSummary.value = it.trafficSummary.value
        }
    }

    private fun findExternalDisplay(): Display? {
        val presentationDisplays = displayManager.getDisplays(DisplayManager.DISPLAY_CATEGORY_PRESENTATION)
        return presentationDisplays.firstOrNull { it.displayId != Display.DEFAULT_DISPLAY }
            ?: displayManager.displays.firstOrNull { it.displayId != Display.DEFAULT_DISPLAY }
    }

    private fun scanExternalDisplay(): Display? {
        val target = findExternalDisplay()
        if (target == null) {
            _serviceState.value = _serviceState.value.copy(
                externalDisplay = null,
                overlayAttached = false,
                contentMode = ExternalContentMode.NONE
            )
            return null
        }

        val mode = target.mode
        val modesSummary = target.supportedModes.joinToString(", ") {
            "${it.physicalWidth}x${it.physicalHeight}@${"%.0f".format(it.refreshRate)}Hz"
        }
        val info = ExternalDisplayInfo(
            displayId = target.displayId,
            name = target.name ?: "External HDMI",
            width = mode.physicalWidth,
            height = mode.physicalHeight,
            refreshRate = mode.refreshRate,
            supportedModesSummary = modesSummary
        )
        _serviceState.value = _serviceState.value.copy(externalDisplay = info)

        // Automatically black out the external display on attach (preventing phone screen mirroring)
        // when no stream/diagnostic canvas is active and Privacy Curtain is enabled.
        if (autoPrivacyCurtain &&
            _serviceState.value.contentMode == ExternalContentMode.NONE &&
            Settings.canDrawOverlays(this)
        ) {
            mountPrivacyCurtain(target)
        }
        return target
    }

    private fun mountPrivacyCurtain(display: Display) {
        val curtain = View(createDisplayContext(display)).apply {
            setBackgroundColor(Color.BLACK)
            isFocusable = false
            isFocusableInTouchMode = false
        }
        if (attachViewToExternalDisplay(display, curtain, preferredWindowStrategy)) {
            DiagLogger.i(TAG, "Privacy curtain mounted on display #${display.displayId} (phone screen mirroring blocked)")
            _serviceState.value = _serviceState.value.copy(
                overlayAttached = true,
                contentMode = ExternalContentMode.PRIVACY_CURTAIN,
                lastError = null
            )
            updateNotification()
        }
    }

    private fun updateAutoPrivacyCurtain(enabled: Boolean) {
        autoPrivacyCurtain = enabled
        mainHandler.post {
            if (enabled) {
                val disp = findExternalDisplay()
                if (disp != null && _serviceState.value.contentMode == ExternalContentMode.NONE) {
                    mountPrivacyCurtain(disp)
                }
            } else if (_serviceState.value.contentMode == ExternalContentMode.PRIVACY_CURTAIN) {
                stopActiveStreamAndDetach("user_disable_curtain", restorePrivacyCurtain = false)
            }
        }
    }

    private fun mountDiagnosticCanvas(strategy: ExternalWindowStrategy) {
        preferredWindowStrategy = strategy
        stopActiveStreamAndDetach("switching_to_diagnostic_canvas", restorePrivacyCurtain = false)
        val display = scanExternalDisplay()
        val info = _serviceState.value.externalDisplay
        if (display == null || info == null) {
            _serviceState.value = _serviceState.value.copy(lastError = "未检测到外接显示器，请先插入 Type-C 转 HDMI 线")
            return
        }

        val view = ExternalDisplayCanvasView(
            context = createDisplayContext(display),
            displayId = info.displayId,
            displayName = info.name,
            targetWidth = info.width,
            targetHeight = info.height,
            refreshRate = info.refreshRate,
            onFpsMeasured = { fps ->
                _serviceState.value = _serviceState.value.copy(diagnosticFps = fps)
            }
        )
        inputCoordinator?.state?.value?.statusText?.let { view.setInputBackendStatus(it) }
        diagCanvasView = view

        if (attachViewToExternalDisplay(display, view, strategy)) {
            _serviceState.value = _serviceState.value.copy(
                overlayAttached = true,
                contentMode = ExternalContentMode.DIAGNOSTIC_CANVAS,
                lastError = null
            )
        }
    }

    private fun mountRemoteStream(req: PendingStreamRequest) {
        preferredWindowStrategy = req.prefs.windowStrategy
        stopActiveStreamAndDetach("switching_to_remote_stream", restorePrivacyCurtain = false)
        val display = scanExternalDisplay()
        val info = _serviceState.value.externalDisplay
        if (display == null || info == null) {
            val err = "未检测到外接显示器。请先将手机连接到 HDMI 显示器后再启动外接屏串流。"
            DiagLogger.w(TAG, err)
            _serviceState.value = _serviceState.value.copy(lastError = err)
            _streamState.value = StreamSessionState(status = StreamStatus.ERROR, stageMessage = err)
            return
        }

        val displayCtx = createDisplayContext(display)
        val container = FrameLayout(displayCtx).apply {
            background = null
            isFocusable = false
            isFocusableInTouchMode = false
        }

        val surfaceView = SurfaceView(displayCtx).apply {
            // CRITICAL: Keep background null and default Z-order so decoded video renders
            // cleanly through the transparent window while StreamHudOverlayView floats on top.
            background = null
            isFocusable = false
            isFocusableInTouchMode = false
        }

        val hudView = StreamHudOverlayView(displayCtx, info.width).apply {
            visibility = if (req.prefs.showPerformanceHud) View.VISIBLE else View.GONE
        }
        hudVisible = req.prefs.showPerformanceHud
        hudOverlayView = hudView
        activeStreamRequest = req
        activeExternalInfo = info

        container.addView(
            surfaceView,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        )
        // Strictly bound HUD to its compact top-right corner box so HWC keeps the video layer untouched
        val hudLp = FrameLayout.LayoutParams(hudView.hudWidthPx, hudView.hudHeightPx, Gravity.TOP or Gravity.END).apply {
            topMargin = hudView.hudMarginPx
            rightMargin = hudView.hudMarginPx
        }
        container.addView(hudView, hudLp)
        acquireStreamWakeLock()

        surfaceView.holder.addCallback(object : SurfaceHolder.Callback {
            private var started = false
            override fun surfaceCreated(holder: SurfaceHolder) {
                activeStreamSurface = holder.surface
                if (started) return
                started = true
                DiagLogger.i(TAG, "External stream Surface created (${info.width}x${info.height}) -> starting Moonlight")
                streamManager?.startStream(
                    host = req.host,
                    app = req.app,
                    surface = holder.surface,
                    externalWidth = info.width,
                    externalHeight = info.height,
                    externalRefreshRate = info.refreshRate,
                    prefs = req.prefs,
                    uniqueId = req.uniqueId,
                    cryptoProvider = req.cryptoProvider
                )
            }

            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
                activeStreamSurface = holder.surface
                DiagLogger.i(TAG, "External stream Surface changed -> ${width}x${height}")
            }

            override fun surfaceDestroyed(holder: SurfaceHolder) {
                activeStreamSurface = null
                DiagLogger.w(TAG, "External stream Surface destroyed -> stopping stream")
                streamManager?.stopStream()
            }
        })

        if (attachViewToExternalDisplay(display, container, req.prefs.windowStrategy)) {
            _serviceState.value = _serviceState.value.copy(
                overlayAttached = true,
                contentMode = ExternalContentMode.REMOTE_STREAM,
                lastError = null
            )
            updateNotification()
        }
    }

    private fun updateHudVisibility(visible: Boolean) {
        hudVisible = visible
        mainHandler.post {
            hudOverlayView?.visibility = if (visible) View.VISIBLE else View.GONE
            if (visible) {
                val inputLabel = inputCoordinator?.state?.value?.statusText ?: "未接管"
                hudOverlayView?.updateTelemetry(_streamState.value, inputLabel, bitrateSwitchingNote)
            }
        }
    }

    private fun reapplyStreamBitrate(newBitrateMbps: Int) {
        val req = activeStreamRequest ?: return
        val surface = activeStreamSurface ?: return
        val info = activeExternalInfo ?: return
        if (!surface.isValid) return
        if (req.prefs.bitrateMbps == newBitrateMbps && _streamState.value.status == StreamStatus.STREAMING) return

        val updatedReq = req.copy(prefs = req.prefs.copy(bitrateMbps = newBitrateMbps))
        activeStreamRequest = updatedReq
        bitrateSwitchingNote = "正在无缝应用新码率: $newBitrateMbps Mbps..."
        hudOverlayView?.updateTelemetry(
            _streamState.value,
            inputCoordinator?.state?.value?.statusText ?: "未接管",
            bitrateSwitchingNote
        )

        DiagLogger.i(TAG, "Live bitrate change requested -> $newBitrateMbps Mbps (in-place /resume)")
        Thread({
            synchronized(bitrateSwitchLock) {
                val latest = activeStreamRequest ?: return@synchronized
                val surf = activeStreamSurface ?: return@synchronized
                if (!surf.isValid) return@synchronized
                streamManager?.stopStream(synchronous = true, commitTraffic = false)
                streamManager?.startStream(
                    host = latest.host,
                    app = latest.app,
                    surface = surf,
                    externalWidth = info.width,
                    externalHeight = info.height,
                    externalRefreshRate = info.refreshRate,
                    prefs = latest.prefs,
                    uniqueId = latest.uniqueId,
                    cryptoProvider = latest.cryptoProvider,
                    preserveSessionTraffic = true
                )
            }
        }, "ExtDeskLiveBitrate").start()
    }

    private fun attachViewToExternalDisplay(
        display: Display,
        view: View,
        strategy: ExternalWindowStrategy
    ): Boolean {
        if (!Settings.canDrawOverlays(this)) {
            val msg = "缺少悬浮窗权限 (SYSTEM_ALERT_WINDOW)，无法挂载外接屏窗口"
            DiagLogger.e(TAG, msg)
            _serviceState.value = _serviceState.value.copy(overlayAttached = false, lastError = msg)
            return false
        }

        return try {
            if (strategy == ExternalWindowStrategy.PRESENTATION) {
                val pres = object : Presentation(this, display) {}
                pres.window?.setType(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY)
                pres.window?.addFlags(
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                        WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                        WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON or
                        WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                )
                pres.setContentView(view)
                pres.show()
                fallbackPresentation = pres
                mountedView = view
                DiagLogger.i(TAG, "Mounted external view via Presentation fallback on display #${display.displayId}")
                true
            } else {
                val displayContext = createDisplayContext(display)
                val windowContext = displayContext.createWindowContext(
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                    null
                )
                val wm = windowContext.getSystemService(WindowManager::class.java)
                val params = WindowManager.LayoutParams(
                    WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                        WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                        WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                        WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                        WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON,
                    PixelFormat.TRANSLUCENT
                )
                wm.addView(view, params)
                externalWindowManager = wm
                mountedView = view
                DiagLogger.i(TAG, "Mounted external view via Background Overlay on display #${display.displayId}")
                true
            }
        } catch (t: Throwable) {
            DiagLogger.e(TAG, "Failed to mount view on external display #${display.displayId} ($strategy)", t)
            _serviceState.value = _serviceState.value.copy(
                overlayAttached = false,
                lastError = "${t.javaClass.simpleName}: ${t.message}"
            )
            false
        }
    }

    private fun stopAndQuitRemoteSession() {
        val req = activeStreamRequest
        stopActiveStreamAndDetach("user_quit_and_close_vdisplay")
        if (req == null) return

        Thread({
            try {
                val http = NvHTTP(
                    ComputerDetails.AddressTuple(req.host.address, req.host.httpPort),
                    req.host.httpsPort,
                    req.uniqueId,
                    req.host.getServerCertificate(),
                    req.cryptoProvider
                )
                val ok = http.quitApp()
                DiagLogger.i(TAG, "Sent /cancel (quitApp) to ${req.host.name} -> ok=$ok (virtual display closed)")
            } catch (t: Throwable) {
                DiagLogger.w(TAG, "Failed to send /cancel (quitApp) to ${req.host.name}: ${t.message}")
            }
        }, "ExtDeskQuitApp").start()
    }

    private fun acquireStreamWakeLock() {
        try {
            if (streamWakeLock?.isHeld == true) return
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            streamWakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ExtDesk::RemoteStreamWakeLock").apply {
                setReferenceCounted(false)
                acquire(6 * 60 * 60 * 1000L) // up to 6 hours per session
            }
            DiagLogger.i(TAG, "Acquired PARTIAL_WAKE_LOCK for active remote stream")
        } catch (t: Throwable) {
            DiagLogger.w(TAG, "Failed to acquire WakeLock: ${t.message}")
        }
    }

    private fun releaseStreamWakeLock() {
        try {
            if (streamWakeLock?.isHeld == true) {
                streamWakeLock?.release()
                DiagLogger.i(TAG, "Released PARTIAL_WAKE_LOCK")
            }
        } catch (_: Throwable) {
        }
        streamWakeLock = null
    }

    private fun stopActiveStreamAndDetach(
        reason: String = "unspecified",
        restorePrivacyCurtain: Boolean = true
    ) {
        if (mountedView != null || fallbackPresentation != null) {
            DiagLogger.i(TAG, "Detaching external display content (reason=$reason)")
        }
        releaseStreamWakeLock()
        activeStreamRequest = null
        activeStreamSurface = null
        hudOverlayView = null
        bitrateSwitchingNote = null
        streamManager?.stopStream()
        diagCanvasView?.stopRendering()
        diagCanvasView = null

        fallbackPresentation?.let { pres ->
            try {
                pres.dismiss()
            } catch (_: Throwable) {
            }
        }
        fallbackPresentation = null

        val wm = externalWindowManager
        val v = mountedView
        if (wm != null && v != null) {
            try {
                wm.removeViewImmediate(v)
            } catch (_: Throwable) {
            }
        }
        externalWindowManager = null
        mountedView = null

        _serviceState.value = _serviceState.value.copy(
            overlayAttached = false,
            contentMode = ExternalContentMode.NONE,
            diagnosticFps = 0
        )

        // When user stops streaming while HDMI is still connected, immediately drop back
        // to pure black privacy curtain so the phone screen never flashes onto the office monitor.
        if (restorePrivacyCurtain &&
            autoPrivacyCurtain &&
            reason != "external_display_removed" &&
            reason != "service_destroyed" &&
            reason != "user_disable_curtain"
        ) {
            findExternalDisplay()?.let { mountPrivacyCurtain(it) }
        }

        updateNotification()
    }

    private fun createNotificationChannel() {
        val nm = getSystemService(NotificationManager::class.java)
        val channel = NotificationChannel(
            CHANNEL_ID,
            "ExtDesk 外接屏串流服务",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "保持外接显示器 Sunshine/Apollo 远程串流与键鼠独占服务在后台运行"
        }
        nm.createNotificationChannel(channel)
    }

    private fun updateNotification() {
        try {
            val nm = getSystemService(NotificationManager::class.java)
            nm.notify(NOTIFICATION_ID, buildNotification())
        } catch (_: Throwable) {
        }
    }

    private fun buildNotification(): Notification {
        val stream = _streamState.value
        val title = when (stream.status) {
            StreamStatus.STREAMING -> "ExtDesk 串流中 · ${stream.hostName} (${stream.decodedFps} FPS)"
            StreamStatus.CONNECTING -> "ExtDesk 正在连接 ${stream.hostName}..."
            else -> "ExtDesk 外接屏服务运行中"
        }
        val text = when (stream.status) {
            StreamStatus.STREAMING -> "${stream.appName} | ${stream.streamWidth}x${stream.streamHeight} | 手机可自由切换其他应用"
            else -> "支持 Sunshine / Apollo 外接屏后台输出与双焦点键鼠独占"
        }

        val openIntent = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val wakeIntent = PendingIntent.getService(
            this, 1, Intent(this, SecondaryDisplayService::class.java).setAction(ACTION_WAKE_INTERNAL),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val quitSessionIntent = PendingIntent.getService(
            this, 2, Intent(this, SecondaryDisplayService::class.java).setAction(ACTION_QUIT_SESSION),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .setContentTitle(title)
            .setContentText(text)
            .setContentIntent(openIntent)
            .setOngoing(true)
            .addAction(android.R.drawable.ic_lock_idle_lock, "亮屏", wakeIntent)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "结束会话关副屏", quitSessionIntent)
            .build()
    }
}

package com.extdesk.remote.power

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import com.extdesk.remote.BuildConfig
import com.extdesk.remote.diag.DiagLogger
import com.extdesk.remote.input.LogitechHidppBleClient
import com.extdesk.remote.ui.OledBlackoutActivity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import rikka.shizuku.Shizuku

data class PowerControlState(
    val shizukuAvailable: Boolean = false,
    val shizukuPermissionGranted: Boolean = false,
    val shizukuServiceBound: Boolean = false,
    val physicalDisplaySummary: String = "未检测",
    val internalPanelPhysicallyOff: Boolean = false,
    val colorOsCouplingDetected: Boolean = false,
    val lastResult: String = ""
)

/**
 * Coordinates dual-mode phone screen-off:
 * 1) Shizuku DisplayControl physical panel off (with 1.5s HDMI coupling watchdog)
 * 2) Zero-privilege AMOLED pure-black blackout overlay fallback
 */
object InternalDisplayPowerController {

    private const val TAG = "PowerCtl"
    private const val SHIZUKU_REQ_CODE = 1001

    private val mainHandler = Handler(Looper.getMainLooper())
    private val _state = MutableStateFlow(PowerControlState())
    val state: StateFlow<PowerControlState> = _state.asStateFlow()

    @Volatile
    private var powerService: IDisplayPowerService? = null

    private var watchdogRunnable: Runnable? = null

    /** Privileged Shizuku (shell UID) service, also used for non-root evdev grabbing. */
    fun privilegedService(): IDisplayPowerService? = powerService

    private val userServiceArgs by lazy {
        Shizuku.UserServiceArgs(
            ComponentName(BuildConfig.APPLICATION_ID, DisplayPowerUserService::class.java.name)
        )
            .daemon(false)
            .processNameSuffix("display_power")
            .debuggable(BuildConfig.DEBUG)
            .version(BuildConfig.VERSION_CODE)
            .tag("extdesk-display-power")
    }

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            if (service != null && service.pingBinder()) {
                powerService = IDisplayPowerService.Stub.asInterface(service)
                val info = try {
                    powerService?.queryPhysicalDisplays() ?: "null"
                } catch (t: Throwable) {
                    "ERR: ${t.message}"
                }
                DiagLogger.i(TAG, "Shizuku DisplayPowerUserService bound | $info")
                _state.value = _state.value.copy(
                    shizukuServiceBound = true,
                    physicalDisplaySummary = info
                )
                com.extdesk.remote.display.SecondaryDisplayService.refreshInputDevices()
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            DiagLogger.w(TAG, "Shizuku DisplayPowerUserService disconnected")
            powerService = null
            _state.value = _state.value.copy(
                shizukuServiceBound = false,
                internalPanelPhysicallyOff = false
            )
        }
    }

    fun refreshShizukuStatus() {
        val available = try {
            Shizuku.pingBinder()
        } catch (_: Throwable) {
            false
        }
        val granted = available && try {
            Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        } catch (_: Throwable) {
            false
        }

        _state.value = _state.value.copy(
            shizukuAvailable = available,
            shizukuPermissionGranted = granted
        )

        if (granted && powerService == null) {
            bindService()
        }
    }

    fun requestShizukuPermission() {
        try {
            if (!Shizuku.pingBinder()) {
                DiagLogger.w(TAG, "Shizuku binder not running. Please start Shizuku first.")
                return
            }
            if (Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED) {
                refreshShizukuStatus()
                return
            }
            Shizuku.requestPermission(SHIZUKU_REQ_CODE)
        } catch (t: Throwable) {
            DiagLogger.e(TAG, "requestShizukuPermission failed", t)
        }
    }

    fun bindService() {
        try {
            Shizuku.bindUserService(userServiceArgs, connection)
        } catch (t: Throwable) {
            DiagLogger.e(TAG, "bindUserService failed", t)
        }
    }

    fun unbindService() {
        try {
            if (powerService != null) {
                Shizuku.unbindUserService(userServiceArgs, connection, true)
                powerService = null
            }
        } catch (_: Throwable) {
        }
        _state.value = _state.value.copy(shizukuServiceBound = false)
    }

    /**
     * Attempts true physical internal panel off via Shizuku, installing a 1.5s watchdog
     * that checks whether external HDMI survived ColorOS HWC power gating.
     */
    fun turnOffInternalPanelWithWatchdog(
        context: Context,
        isExternalDisplayConnected: () -> Boolean
    ) {
        val srv = powerService
        if (srv == null) {
            DiagLogger.w(TAG, "Shizuku UserService not bound; launching OLED blackout instead.")
            launchOledBlackout(context)
            return
        }

        val hadExternalBefore = isExternalDisplayConnected()
        val result = try {
            srv.setInternalDisplayPower(false)
        } catch (t: Throwable) {
            "ERR: ${t.message}"
        }
        DiagLogger.i(TAG, "Shizuku turnOffInternalPanel -> $result")

        if (!result.startsWith("OK")) {
            _state.value = _state.value.copy(lastResult = result)
            launchOledBlackout(context)
            return
        }

        _state.value = _state.value.copy(
            internalPanelPhysicallyOff = true,
            lastResult = result
        )

        cancelWatchdog()
        if (hadExternalBefore) {
            val check = Runnable {
                if (!isExternalDisplayConnected()) {
                    DiagLogger.e(
                        TAG,
                        "WATCHDOG TRIGGERED: ColorOS HWC dropped external HDMI after internal panel off! Restoring internal panel and falling back to OLED blackout."
                    )
                    restoreInternalPanel()
                    _state.value = _state.value.copy(
                        colorOsCouplingDetected = true,
                        lastResult = "ColorOS HWC 联动断开了 HDMI，已自动恢复并切换 OLED 黑屏遮罩"
                    )
                    launchOledBlackout(context)
                } else {
                    DiagLogger.i(TAG, "WATCHDOG PASSED: Internal panel OFF while external HDMI stays active!")
                }
            }
            watchdogRunnable = check
            mainHandler.postDelayed(check, 1500L)
        }
    }

    fun restoreInternalPanel() {
        cancelWatchdog()
        val srv = powerService ?: return
        val result = try {
            srv.setInternalDisplayPower(true)
        } catch (t: Throwable) {
            "ERR: ${t.message}"
        }
        DiagLogger.i(TAG, "Shizuku restoreInternalPanel -> $result")
        _state.value = _state.value.copy(
            internalPanelPhysicallyOff = false,
            lastResult = result
        )
    }

    fun onExternalDisplayDetached() {
        if (_state.value.internalPanelPhysicallyOff) {
            DiagLogger.w(TAG, "External HDMI detached while internal panel was OFF -> emergency restore!")
            restoreInternalPanel()
        }
    }

    fun launchOledBlackout(context: Context, enablePointerCapture: Boolean = false) {
        val intent = Intent(context, OledBlackoutActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            putExtra(OledBlackoutActivity.EXTRA_POINTER_CAPTURE, enablePointerCapture)
        }
        context.startActivity(intent)
    }

    /**
     * Runs the MX Master 3S HID++ 2.0 BLE probe / Easy-Switch test across:
     * - Path B: Standard App BLE GATT (Logitech vendor service 00010000-... without Shizuku)
     * - Path A + C: Shizuku (com.android.shell) /dev/hidraw* check + privileged BLE GATT (0x1812 / 0x2A4D)
     *
     * @param targetHostIndex -1 for read-only probe, or 0..2 for Easy-Switch Channel 1..3.
     */
    suspend fun probeOrSwitchLogitechMouse(
        context: Context,
        targetHostIndex: Int = -1
    ): String = withContext(Dispatchers.IO) {
        val actionLabel = if (targetHostIndex in 0..2) "试切通道 ${targetHostIndex + 1}" else "只读探测"
        DiagLogger.i("LogiHidpp", "=== Starting MX Master 3S HID++ BLE test ($actionLabel) ===")

        val report = StringBuilder()

        // Path B: Standard App-process BLE GATT (probes Vendor Service 00010000-... cleanly first)
        val knownMac = LogitechHidppBleClient.findBondedLogitechMac(context.applicationContext)
        val appResult = try {
            LogitechHidppBleClient.probeAndSwitch(
                context = context.applicationContext,
                modeLabel = "App-GATT",
                targetHostIndex = targetHostIndex,
                knownMacAddress = knownMac
            )
        } catch (t: Throwable) {
            "[App-GATT] ERR: ${t.javaClass.simpleName}: ${t.message}"
        }
        report.appendLine(appResult)
        appResult.lines().forEach { if (it.isNotBlank()) DiagLogger.i("LogiHidpp", it) }

        val alreadySwitched = targetHostIndex in 0..2 && appResult.contains("SWITCH_SENT")

        // Path A + C: Shizuku UserService (com.android.shell with BLUETOOTH_PRIVILEGED)
        if (!alreadySwitched) {
            val srv = powerService
            val shizukuResult = if (srv == null) {
                "[Shizuku-GATT] SKIP: Shizuku UserService not bound"
            } else {
                try {
                    srv.probeLogitechBleHidpp(knownMac ?: "", targetHostIndex)
                        ?: "[Shizuku-GATT] ERR: null reply"
                } catch (t: Throwable) {
                    "[Shizuku-GATT] ERR: ${t.javaClass.simpleName}: ${t.message}"
                }
            }
            report.appendLine(shizukuResult)
            shizukuResult.lines().forEach { if (it.isNotBlank()) DiagLogger.i("LogiHidpp", it) }
        }

        DiagLogger.i("LogiHidpp", "=== MX Master 3S HID++ BLE test finished ===")
        report.toString().trim()
    }

    private fun cancelWatchdog() {
        watchdogRunnable?.let { mainHandler.removeCallbacks(it) }
        watchdogRunnable = null
    }
}

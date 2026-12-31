package com.extdesk.remote.power

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.DeadObjectException
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.ParcelFileDescriptor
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
import java.io.File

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

    private const val PREFS_LOGI = "extdesk_logi_cache"
    private const val KEY_LOGI_MAC = "last_logi_mac"

    @Volatile
    private var lastFastSwitchMs: Long = 0L

    /**
     * Ultra-fast (~0.2s) Logitech Easy-Switch via Shizuku privileged HOGP (0x1812 / 0x2A4D).
     * Skips the slow unprivileged App-GATT probe completely.
     *
     * @param targetHostIndex 0 = Channel 1, 1 = Channel 2, 2 = Channel 3.
     * @return true if the HID++ 0x1814 setCurrentHost command was sent.
     */
    fun fastSwitchLogitechChannelAsync(
        context: Context,
        targetHostIndex: Int,
        onComplete: ((Boolean, String) -> Unit)? = null
    ) {
        if (targetHostIndex !in 0..2) return
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - lastFastSwitchMs < 1200L) {
            DiagLogger.i("LogiHidpp", "Fast Easy-Switch debounced (within 1.2s cooldown)")
            return
        }
        lastFastSwitchMs = now

        val appCtx = context.applicationContext
        Thread({
            val t0 = android.os.SystemClock.elapsedRealtime()
            val srv = powerService
            if (srv == null) {
                val msg = "Shizuku 服务未连接，无法执行蓝牙切通道"
                DiagLogger.w("LogiHidpp", msg)
                onComplete?.invoke(false, msg)
                return@Thread
            }

            val prefs = appCtx.getSharedPreferences(PREFS_LOGI, Context.MODE_PRIVATE)
            val liveMac = LogitechHidppBleClient.findBondedLogitechMac(appCtx)
            val mac = if (!liveMac.isNullOrBlank()) {
                prefs.edit().putString(KEY_LOGI_MAC, liveMac).apply()
                liveMac
            } else {
                prefs.getString(KEY_LOGI_MAC, "") ?: ""
            }

            if (mac.isBlank()) {
                val msg = "未找到已配对的罗技蓝牙鼠标（请先授予附近设备权限或运行一次探测）"
                DiagLogger.w("LogiHidpp", msg)
                onComplete?.invoke(false, msg)
                return@Thread
            }

            val res = try {
                srv.probeLogitechBleHidpp(mac, targetHostIndex) ?: "[Shizuku-GATT] ERR: null reply"
            } catch (t: Throwable) {
                "[Shizuku-GATT] ERR: ${t.javaClass.simpleName}: ${t.message}"
            }
            val elapsed = android.os.SystemClock.elapsedRealtime() - t0
            val ok = res.contains("SWITCH_SENT")
            if (ok) {
                DiagLogger.i(
                    "LogiHidpp",
                    "Fast Easy-Switch -> Channel ${targetHostIndex + 1} OK in ${elapsed}ms (MAC=$mac)"
                )
            } else {
                DiagLogger.w("LogiHidpp", "Fast Easy-Switch -> Channel ${targetHostIndex + 1} failed (${elapsed}ms):")
                res.lines().forEach { if (it.isNotBlank()) DiagLogger.w("LogiHidpp", "  $it") }
            }
            onComplete?.invoke(ok, if (ok) "已切换至通道 ${targetHostIndex + 1} (${elapsed}ms)" else res)
        }, "LogiFastSwitch").start()
    }

    /**
     * Runs the MX Master 3S HID++ 2.0 BLE probe / Easy-Switch test across:
     * - If switching (targetHostIndex in 0..2) and Shizuku is bound: goes straight to Shizuku-GATT (~0.2s)
     * - If read-only probe (targetHostIndex == -1): probes both App-GATT and Shizuku-GATT for full diagnostics.
     */
    suspend fun probeOrSwitchLogitechMouse(
        context: Context,
        targetHostIndex: Int = -1
    ): String = withContext(Dispatchers.IO) {
        val actionLabel = if (targetHostIndex in 0..2) "试切通道 ${targetHostIndex + 1}" else "只读探测"
        DiagLogger.i("LogiHidpp", "=== Starting MX Master 3S HID++ BLE test ($actionLabel) ===")

        val appCtx = context.applicationContext
        val prefs = appCtx.getSharedPreferences(PREFS_LOGI, Context.MODE_PRIVATE)
        val liveMac = LogitechHidppBleClient.findBondedLogitechMac(appCtx)
        val knownMac = if (!liveMac.isNullOrBlank()) {
            prefs.edit().putString(KEY_LOGI_MAC, liveMac).apply()
            liveMac
        } else {
            prefs.getString(KEY_LOGI_MAC, null)
        }

        val report = StringBuilder()

        // During read-only probe, also test App-GATT; during active switch, go straight to fast Shizuku-GATT!
        if (targetHostIndex !in 0..2) {
            val appResult = try {
                LogitechHidppBleClient.probeAndSwitch(
                    context = appCtx,
                    modeLabel = "App-GATT",
                    targetHostIndex = targetHostIndex,
                    knownMacAddress = knownMac
                )
            } catch (t: Throwable) {
                "[App-GATT] ERR: ${t.javaClass.simpleName}: ${t.message}"
            }
            report.appendLine(appResult)
            appResult.lines().forEach { if (it.isNotBlank()) DiagLogger.i("LogiHidpp", it) }
        }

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

        DiagLogger.i("LogiHidpp", "=== MX Master 3S HID++ BLE test finished ===")
        report.toString().trim()
    }

    /**
     * Streams a local APK file across Binder via ParcelFileDescriptor into Shizuku UserService
     * and runs `pm install -r -d` silently (zero OEM password prompts, auto-relaunch on success).
     */
    suspend fun installApkViaShizuku(apkFile: File): Result<String> = withContext(Dispatchers.IO) {
        val srv = powerService ?: return@withContext Result.failure(
            IllegalStateException("Shizuku 服务未连接，无法静默安装")
        )
        if (!apkFile.exists() || apkFile.length() <= 0L) {
            return@withContext Result.failure(IllegalArgumentException("安装包文件不存在或为空"))
        }

        DiagLogger.i("Updater", "Starting Shizuku silent install for ${apkFile.name} (${apkFile.length()} bytes)")
        var pfd: ParcelFileDescriptor? = null
        try {
            pfd = ParcelFileDescriptor.open(apkFile, ParcelFileDescriptor.MODE_READ_ONLY)
            val result = srv.installApkFromFd(pfd, apkFile.length()) ?: "ERR: null result"
            DiagLogger.i("Updater", "Shizuku silent install result: $result")
            if (result.startsWith("OK")) {
                Result.success(result)
            } else {
                Result.failure(RuntimeException(result))
            }
        } catch (e: DeadObjectException) {
            // Expected when upgrading our own package: Android kills the old process right as pm install succeeds!
            DiagLogger.i("Updater", "Shizuku binder closed during self-upgrade (install succeeded, restarting)")
            Result.success("OK: 静默更新完成，正在自动重启应用")
        } catch (t: Throwable) {
            DiagLogger.e("Updater", "Shizuku silent install failed", t)
            Result.failure(t)
        } finally {
            try {
                pfd?.close()
            } catch (_: Throwable) {
            }
        }
    }

    private fun cancelWatchdog() {
        watchdogRunnable?.let { mainHandler.removeCallbacks(it) }
        watchdogRunnable = null
    }
}

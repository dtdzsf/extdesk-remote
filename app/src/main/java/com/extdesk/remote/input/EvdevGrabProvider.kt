package com.extdesk.remote.input

import android.content.Context
import android.os.ParcelFileDescriptor
import com.extdesk.remote.diag.DiagLogger
import com.extdesk.remote.power.InternalDisplayPowerController
import java.io.BufferedReader
import java.io.File
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

enum class EvdevBackend(val label: String, val sourceTag: String) {
    ROOT("Root", "ROOT-EV"),
    SHIZUKU("Shizuku", "SHZ-EV")
}

/**
 * Runs the native libevdev_grabber.so helper to perform ioctl(EVIOCGRAB, 1) on Bluetooth
 * (or USB) /dev/input/eventX nodes, either via Shizuku (shell UID, no root needed) or `su`.
 *
 * Supports high-resolution scrolling (REL_WHEEL_HI_RES / REL_HWHEEL_HI_RES), partial detach
 * resilience, and clean release via hotkey (Ctrl+Alt+Esc) or stop().
 */
class EvdevGrabProvider(
    private val context: Context,
    private val onEvent: (RemoteInputEvent) -> Unit,
    private val onStatusChanged: (Boolean, String) -> Unit,
    private val onDeviceDetached: (String) -> Unit = {},
    private val onHotkeyUngrab: () -> Unit = {}
) {
    companion object {
        private const val TAG = "Evdev"
        private val SAFE_PATH = Regex("^/dev/input/event[0-9]+$")
    }

    private val running = AtomicBoolean(false)
    private val generation = AtomicInteger(0)
    private val activePaths = CopyOnWriteArraySet<String>()
    private var rootProcess: Process? = null
    private var shizukuStream: InputStream? = null
    private var readerThread: Thread? = null
    private var activeBackend: EvdevBackend? = null

    @Volatile
    private var lastError: String? = null

    private fun helperPath(): String =
        File(context.applicationInfo.nativeLibraryDir, "libevdev_grabber.so").absolutePath

    fun getActiveGrabbedPaths(): Set<String> = activePaths.toSet()

    fun isRootAvailable(): Boolean {
        return try {
            val p = ProcessBuilder("su", "-c", "id").redirectErrorStream(true).start()
            val out = p.inputStream.bufferedReader().readText()
            p.waitFor() == 0 && out.contains("uid=0")
        } catch (_: Throwable) {
            false
        }
    }

    fun isShizukuReady(): Boolean = InternalDisplayPowerController.privilegedService() != null

    fun listDevices(backend: EvdevBackend): List<InputDeviceCandidate> {
        val bin = helperPath()
        if (!File(bin).exists()) {
            DiagLogger.e(TAG, "Native helper missing: $bin")
            return emptyList()
        }
        val output: String = try {
            when (backend) {
                EvdevBackend.ROOT -> {
                    val p = ProcessBuilder("su", "-c", "$bin --list").redirectErrorStream(true).start()
                    val text = p.inputStream.bufferedReader().readText()
                    p.waitFor()
                    text
                }
                EvdevBackend.SHIZUKU -> {
                    val srv = InternalDisplayPowerController.privilegedService() ?: return emptyList()
                    srv.listInputDevices(bin) ?: ""
                }
            }
        } catch (t: Throwable) {
            DiagLogger.e(TAG, "${backend.label} --list failed", t)
            return emptyList()
        }

        val mode = if (backend == EvdevBackend.ROOT) InputMode.ROOT_EVDEV else InputMode.SHIZUKU_EVDEV
        val list = mutableListOf<InputDeviceCandidate>()
        output.lineSequence().forEach { line ->
            // Format: DEV|/dev/input/eventX|Device Name|BLUETOOTH|MOUSE(HiRes)|vid:pid
            val parts = line.split("|")
            if (parts.size >= 6 && parts[0] == "DEV") {
                val name = parts[2]
                val vidPid = parts[5]
                list.add(
                    InputDeviceCandidate(
                        id = parts[1],
                        name = name,
                        transport = parts[3],
                        details = "${parts[1]} | ${parts[3]} | ${parts[4]} | $vidPid",
                        mode = mode,
                        signature = "$name|$vidPid"
                    )
                )
            } else if (line.startsWith("ERR")) {
                DiagLogger.w(TAG, "${backend.label} helper: $line")
            }
        }
        DiagLogger.i(TAG, "${backend.label} evdev scan found ${list.size} keyboard/mouse node(s)")
        return list
    }

    fun start(eventPaths: List<String>, backend: EvdevBackend) {
        stop()
        val safePaths = eventPaths.filter { SAFE_PATH.matches(it) }.distinct()
        if (safePaths.isEmpty()) {
            onStatusChanged(false, "未选择有效的设备节点")
            return
        }
        val bin = helperPath()
        if (!File(bin).exists()) {
            onStatusChanged(false, "缺少 libevdev_grabber.so")
            return
        }

        lastError = null
        activePaths.clear()
        val stream: InputStream = try {
            when (backend) {
                EvdevBackend.ROOT -> {
                    val cmd = "$bin --grab ${safePaths.joinToString(" ")}"
                    val p = ProcessBuilder("su", "-c", cmd).redirectErrorStream(true).start()
                    rootProcess = p
                    p.inputStream
                }
                EvdevBackend.SHIZUKU -> {
                    val srv = InternalDisplayPowerController.privilegedService()
                    if (srv == null) {
                        onStatusChanged(false, "Shizuku 服务未连接")
                        return
                    }
                    val pfd = srv.startInputGrab(bin, safePaths.toTypedArray())
                    if (pfd == null) {
                        onStatusChanged(false, "Shizuku 启动独占失败（详见日志）")
                        return
                    }
                    ParcelFileDescriptor.AutoCloseInputStream(pfd).also { shizukuStream = it }
                }
            }
        } catch (t: Throwable) {
            DiagLogger.e(TAG, "Failed to launch ${backend.label} evdev grabber", t)
            onStatusChanged(false, "启动失败: ${t.message}")
            return
        }

        DiagLogger.i(TAG, "Starting ${backend.label} EVIOCGRAB on ${safePaths.joinToString()}")
        activeBackend = backend
        running.set(true)
        val myGen = generation.incrementAndGet()

        readerThread = Thread({
            try {
                BufferedReader(InputStreamReader(stream)).use { reader ->
                    while (running.get() && myGen == generation.get()) {
                        val line = reader.readLine() ?: break
                        handleHelperLine(line, backend)
                    }
                }
            } catch (t: Throwable) {
                if (running.get() && myGen == generation.get()) {
                    DiagLogger.e(TAG, "${backend.label} evdev read loop error", t)
                }
            } finally {
                if (myGen == generation.get()) {
                    running.set(false)
                    activePaths.clear()
                    onStatusChanged(false, lastError ?: "${backend.label} 蓝牙独占已停止（等待蓝牙切回自动重连）")
                }
            }
        }, "EvdevReader-${backend.label}").apply { start() }
    }

    fun stop() {
        running.set(false)
        generation.incrementAndGet()
        activePaths.clear()

        rootProcess?.let { p ->
            try {
                OutputStreamWriter(p.outputStream).use {
                    it.write("QUIT\n")
                    it.flush()
                }
            } catch (_: Throwable) {
            }
            try {
                p.destroy()
            } catch (_: Throwable) {
            }
        }
        rootProcess = null

        if (activeBackend == EvdevBackend.SHIZUKU) {
            try {
                InternalDisplayPowerController.privilegedService()?.stopInputGrab()
            } catch (_: Throwable) {
            }
        }
        try {
            shizukuStream?.close()
        } catch (_: Throwable) {
        }
        shizukuStream = null

        readerThread?.interrupt()
        readerThread = null
        activeBackend = null
    }

    private fun handleHelperLine(line: String, backend: EvdevBackend) {
        val parts = line.split("|")
        val src = backend.sourceTag
        when (parts[0]) {
            "GRABBED" -> {
                val path = parts.getOrNull(1) ?: ""
                val extra = parts.drop(2).joinToString(" ")
                activePaths.add(path)
                DiagLogger.i(TAG, "EXCLUSIVELY GRABBED $path via ${backend.label} (EVIOCGRAB=1) $extra")
                onStatusChanged(
                    true,
                    "${backend.label} 蓝牙独占中 (${activePaths.size} 设备: ${activePaths.joinToString(", ") { it.substringAfterLast('/') }})"
                )
            }
            "M" -> {
                val dx = parts.getOrNull(1)?.toIntOrNull() ?: 0
                val dy = parts.getOrNull(2)?.toIntOrNull() ?: 0
                onEvent(RemoteInputEvent.MouseMove(dx, dy, src))
            }
            "B" -> {
                val btn = parts.getOrNull(1)?.toIntOrNull() ?: return
                onEvent(RemoteInputEvent.MouseButton(btn, parts.getOrNull(2) == "1", src))
            }
            "WH" -> {
                val v = parts.getOrNull(1)?.toIntOrNull() ?: 0
                val h = parts.getOrNull(2)?.toIntOrNull() ?: 0
                onEvent(RemoteInputEvent.MouseScroll(v, h, src, isHighRes = true))
            }
            "W" -> {
                val v = parts.getOrNull(1)?.toIntOrNull() ?: 0
                val h = parts.getOrNull(2)?.toIntOrNull() ?: 0
                onEvent(RemoteInputEvent.MouseScroll(v, h, src, isHighRes = false))
            }
            "K" -> {
                val code = parts.getOrNull(1)?.toIntOrNull() ?: return
                onEvent(RemoteInputEvent.KeyEvent(code, parts.getOrNull(2) == "1", 0, "LINUX_$code", src))
            }
            "HOTKEY_UNGRAB" -> {
                DiagLogger.w(TAG, "Emergency hotkey Ctrl+Alt+Esc triggered -> grab released")
                lastError = "已通过 Ctrl+Alt+Esc 紧急释放"
                onHotkeyUngrab()
            }
            "DETACHED" -> {
                val path = parts.getOrNull(1) ?: ""
                activePaths.remove(path)
                DiagLogger.w(TAG, "Grabbed input device detached: $path (remaining=${activePaths.size})")
                onDeviceDetached(path)
                if (activePaths.isNotEmpty()) {
                    onStatusChanged(
                        true,
                        "${backend.label} 蓝牙独占中 (${activePaths.size} 设备，已断开 ${path.substringAfterLast('/')})"
                    )
                } else {
                    lastError = "独占的蓝牙设备已全部断开（切回手机后将自动重新独占）"
                }
            }
            "RELEASED" -> DiagLogger.i(TAG, "EVIOCGRAB released cleanly")
            else -> {
                if (line.startsWith("ERR")) {
                    DiagLogger.w(TAG, "${backend.label} helper: $line")
                    if (line.contains("Failed to grab any")) {
                        lastError = "${backend.label} 独占失败：当前系统不允许该身份 EVIOCGRAB（详见日志）"
                    }
                }
            }
        }
    }
}

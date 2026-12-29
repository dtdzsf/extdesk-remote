package com.extdesk.remote.input

import android.content.Context
import com.extdesk.remote.diag.DiagLogger
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Route 2 (Root): Runs our native ELF binary (libevdev_grabber.so) via `su` to perform
 * ioctl(fd, EVIOCGRAB, 1) on Bluetooth (or USB) /dev/input/eventX nodes.
 *
 * Allows a dual-mode mouse switched to Bluetooth on OnePlus 13 to control the external
 * display completely independently with zero cursor bleed onto the phone screen.
 */
class RootEvdevGrabProvider(
    private val context: Context,
    private val onEvent: (RemoteInputEvent) -> Unit,
    private val onStatusChanged: (Boolean, String) -> Unit
) {
    companion object {
        private const val TAG = "RootEvdev"
    }

    private val running = AtomicBoolean(false)
    private var process: Process? = null
    private var readerThread: Thread? = null

    private fun grabberBinaryPath(): String {
        return File(context.applicationInfo.nativeLibraryDir, "libevdev_grabber.so").absolutePath
    }

    fun isRootAvailable(): Boolean {
        return try {
            val p = ProcessBuilder("su", "-c", "id").redirectErrorStream(true).start()
            val out = p.inputStream.bufferedReader().readText()
            p.waitFor() == 0 && out.contains("uid=0")
        } catch (_: Throwable) {
            false
        }
    }

    fun listEvdevDevices(): List<InputDeviceCandidate> {
        val bin = grabberBinaryPath()
        if (!File(bin).exists()) {
            DiagLogger.e(TAG, "Native helper missing: $bin")
            return emptyList()
        }
        val list = mutableListOf<InputDeviceCandidate>()
        try {
            val p = ProcessBuilder("su", "-c", "$bin --list").start()
            BufferedReader(InputStreamReader(p.inputStream)).use { reader ->
                reader.lineSequence().forEach { line ->
                    // Format: DEV|/dev/input/eventX|Device Name|BLUETOOTH|MOUSE|vid:pid
                    val parts = line.split("|")
                    if (parts.size >= 6 && parts[0] == "DEV") {
                        list.add(
                            InputDeviceCandidate(
                                id = parts[1],
                                name = parts[2],
                                transport = parts[3],
                                details = "${parts[1]} | ${parts[3]} | ${parts[4]} | ${parts[5]}",
                                mode = InputMode.ROOT_EVDEV
                            )
                        )
                    }
                }
            }
            val err = p.errorStream.bufferedReader().readText().trim()
            if (err.isNotEmpty()) DiagLogger.w(TAG, "evdev --list stderr: $err")
            p.waitFor()
        } catch (t: Throwable) {
            DiagLogger.e(TAG, "listEvdevDevices failed", t)
        }
        return list
    }

    fun start(eventPaths: List<String>) {
        stop()
        if (eventPaths.isEmpty()) {
            onStatusChanged(false, "未选择 Evdev 设备")
            return
        }
        val bin = grabberBinaryPath()
        if (!File(bin).exists()) {
            DiagLogger.e(TAG, "Native helper missing: $bin")
            onStatusChanged(false, "缺少 libevdev_grabber.so")
            return
        }

        // Strict path allowlist to prevent shell injection
        val safePaths = eventPaths.filter { Regex("^/dev/input/event[0-9]+$").matches(it) }
        if (safePaths.isEmpty()) {
            onStatusChanged(false, "无效的设备节点路径")
            return
        }

        val cmd = "$bin --grab ${safePaths.joinToString(" ")}"
        DiagLogger.i(TAG, "Starting Root Evdev grab: $cmd")

        try {
            val p = ProcessBuilder("su", "-c", cmd).start()
            process = p
            running.set(true)

            readerThread = Thread({
                try {
                    BufferedReader(InputStreamReader(p.inputStream)).use { reader ->
                        while (running.get()) {
                            val line = reader.readLine() ?: break
                            handleHelperLine(line)
                        }
                    }
                    val err = p.errorStream.bufferedReader().readText().trim()
                    if (err.isNotEmpty()) DiagLogger.w(TAG, "grabber stderr: $err")
                } catch (t: Throwable) {
                    if (running.get()) {
                        DiagLogger.e(TAG, "Root evdev read loop error", t)
                    }
                } finally {
                    running.set(false)
                    onStatusChanged(false, "Root Evdev 已停止")
                }
            }, "RootEvdevReader").apply { start() }
        } catch (t: Throwable) {
            DiagLogger.e(TAG, "Failed to launch root evdev grabber", t)
            onStatusChanged(false, "启动 su 失败: ${t.message}")
        }
    }

    fun stop() {
        running.set(false)
        val p = process
        if (p != null) {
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
        process = null
        readerThread?.interrupt()
        readerThread = null
    }

    private fun handleHelperLine(line: String) {
        val parts = line.split("|")
        when (parts[0]) {
            "GRABBED" -> {
                val path = parts.getOrNull(1) ?: ""
                DiagLogger.i(TAG, "EXCLUSIVELY GRABBED $path (EVIOCGRAB=1)")
                onStatusChanged(true, "Root 蓝牙/Evdev 独占中: $path (Ctrl+Alt+Esc 紧急释放)")
            }
            "M" -> {
                val dx = parts.getOrNull(1)?.toIntOrNull() ?: 0
                val dy = parts.getOrNull(2)?.toIntOrNull() ?: 0
                onEvent(RemoteInputEvent.MouseMove(dx, dy, "ROOT-EV"))
            }
            "B" -> {
                val btn = parts.getOrNull(1)?.toIntOrNull() ?: return
                val pressed = parts.getOrNull(2) == "1"
                onEvent(RemoteInputEvent.MouseButton(btn, pressed, "ROOT-EV"))
            }
            "W" -> {
                val v = parts.getOrNull(1)?.toIntOrNull() ?: 0
                val h = parts.getOrNull(2)?.toIntOrNull() ?: 0
                onEvent(RemoteInputEvent.MouseScroll(v, h, "ROOT-EV"))
            }
            "K" -> {
                val code = parts.getOrNull(1)?.toIntOrNull() ?: return
                val pressed = parts.getOrNull(2) == "1"
                onEvent(RemoteInputEvent.KeyEvent(code, pressed, 0, "LINUX_$code", "ROOT-EV"))
            }
            "HOTKEY_UNGRAB" -> {
                DiagLogger.w(TAG, "Emergency hotkey Ctrl+Alt+Esc triggered -> grab released")
                onStatusChanged(false, "已通过 Ctrl+Alt+Esc 紧急释放")
            }
            "DETACHED" -> {
                DiagLogger.w(TAG, "Grabbed input device detached")
                onStatusChanged(false, "独占的输入设备已断开")
            }
            "RELEASED" -> {
                DiagLogger.i(TAG, "EVIOCGRAB released cleanly")
            }
        }
    }
}

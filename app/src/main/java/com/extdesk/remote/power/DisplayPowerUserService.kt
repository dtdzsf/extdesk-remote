package com.extdesk.remote.power

import android.annotation.SuppressLint
import android.content.Context
import android.os.Build
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.util.Log
import com.extdesk.remote.input.LogitechHidppBleClient
import java.io.File
import java.lang.reflect.Method

/**
 * Shizuku UserService running under Shell (ADB) or Root UID.
 * Implements scrcpy 3.x compatible Android 14/15/16 internal display power control
 * via com.android.server.display.DisplayControl + android.view.SurfaceControl.
 */
class DisplayPowerUserService : IDisplayPowerService.Stub() {

    companion object {
        private const val TAG = "ExtDesk/PowerSrv"
        private const val POWER_MODE_OFF = 0
        private const val POWER_MODE_NORMAL = 2
    }

    private var cachedDisplayControlClass: Class<*>? = null
    private var cachedSurfaceControlClass: Class<*>? = null

    override fun queryPhysicalDisplays(): String {
        return try {
            val ids = getPhysicalDisplayIds()
            if (ids.isEmpty()) {
                "WARN: No physical display IDs returned (SDK ${Build.VERSION.SDK_INT})"
            } else {
                val formatted = ids.mapIndexed { idx, id ->
                    val role = if (idx == 0) "INTERNAL(assumed)" else "EXTERNAL/OTHER"
                    "[$idx] id=$id ($role)"
                }.joinToString("; ")
                "OK: $formatted"
            }
        } catch (t: Throwable) {
            "ERR: ${t.javaClass.simpleName}: ${t.message}"
        }
    }

    override fun setInternalDisplayPower(powerOn: Boolean): String {
        val mode = if (powerOn) POWER_MODE_NORMAL else POWER_MODE_OFF
        return try {
            val token = getInternalDisplayToken()
                ?: return "ERR: Could not acquire internal physical display token"
            val surfaceControl = getSurfaceControlClass()
            val setPowerMode: Method = surfaceControl.getMethod(
                "setDisplayPowerMode",
                IBinder::class.java,
                Int::class.javaPrimitiveType
            )
            setPowerMode.invoke(null, token, mode)
            "OK: setDisplayPowerMode(internal, ${if (powerOn) "NORMAL" else "OFF"})"
        } catch (t: Throwable) {
            val cause = t.cause ?: t
            Log.e(TAG, "setInternalDisplayPower failed", cause)
            "ERR: ${cause.javaClass.simpleName}: ${cause.message}"
        }
    }

    // ---------------------------------------------------------------------
    // Shizuku (shell UID) evdev exclusive grab: no root needed on most ROMs,
    // because the shell user can read /dev/input (same as `adb shell getevent`).
    // ---------------------------------------------------------------------

    @Volatile
    private var grabProcess: Process? = null

    private fun prepareHelper(srcPath: String): String {
        val src = File(srcPath)
        val dst = File("/data/local/tmp/extdesk_evdev_grabber")
        return try {
            if (!dst.exists() || dst.length() != src.length() || src.lastModified() > dst.lastModified()) {
                val tmp = File("/data/local/tmp/extdesk_evdev_grabber.tmp")
                src.inputStream().use { input -> tmp.outputStream().use { out -> input.copyTo(out) } }
                tmp.setReadable(true, false)
                tmp.setExecutable(true, false)
                if (!tmp.renameTo(dst)) {
                    src.inputStream().use { input -> dst.outputStream().use { out -> input.copyTo(out) } }
                }
            }
            dst.setReadable(true, false)
            dst.setExecutable(true, false)
            dst.absolutePath
        } catch (t: Throwable) {
            Log.w(TAG, "Helper copy to /data/local/tmp failed, executing in place: ${t.message}")
            if (dst.exists()) dst.absolutePath else srcPath
        }
    }

    override fun listInputDevices(helperBinaryPath: String): String {
        return try {
            val bin = prepareHelper(helperBinaryPath)
            val p = ProcessBuilder(bin, "--list").redirectErrorStream(true).start()
            val out = p.inputStream.bufferedReader().readText()
            p.waitFor()
            out
        } catch (t: Throwable) {
            "ERR: ${t.javaClass.simpleName}: ${t.message}"
        }
    }

    override fun startInputGrab(helperBinaryPath: String, eventPaths: Array<String>): ParcelFileDescriptor? {
        stopInputGrab()
        val safe = eventPaths.filter { Regex("^/dev/input/event[0-9]+$").matches(it) }
        if (safe.isEmpty()) return null
        return try {
            val bin = prepareHelper(helperBinaryPath)
            val p = ProcessBuilder(listOf(bin, "--grab") + safe).redirectErrorStream(true).start()
            grabProcess = p
            val pipe = ParcelFileDescriptor.createPipe()
            val readSide = pipe[0]
            val writeSide = pipe[1]
            Thread({
                try {
                    ParcelFileDescriptor.AutoCloseOutputStream(writeSide).use { out ->
                        p.inputStream.use { input ->
                            val buf = ByteArray(4096)
                            while (true) {
                                val n = input.read(buf)
                                if (n < 0) break
                                out.write(buf, 0, n)
                                out.flush()
                            }
                        }
                    }
                } catch (_: Throwable) {
                    // App side closed the pipe -> release the grab below
                } finally {
                    try {
                        p.destroy()
                    } catch (_: Throwable) {
                    }
                    if (grabProcess === p) grabProcess = null
                }
            }, "ShizukuEvdevPump").start()
            readSide
        } catch (t: Throwable) {
            Log.e(TAG, "startInputGrab failed", t)
            null
        }
    }

    override fun stopInputGrab() {
        val p = grabProcess ?: return
        grabProcess = null
        try {
            p.outputStream.write("QUIT\n".toByteArray())
            p.outputStream.flush()
        } catch (_: Throwable) {
        }
        try {
            p.destroy()
        } catch (_: Throwable) {
        }
    }

    override fun probeLogitechBleHidpp(macAddress: String?, targetHostIndex: Int): String {
        val sb = StringBuilder()
        // Path A check: /dev/hidraw* visibility & permissions under shell UID
        sb.appendLine(probeHidrawNodes())

        // Path C check: Shizuku (com.android.shell) BLE GATT with BLUETOOTH_PRIVILEGED
        val ctx = obtainShellContext()
        if (ctx == null) {
            sb.appendLine("[Shizuku-GATT] ERR: Failed to obtain com.android.shell Context via ActivityThread")
        } else {
            sb.appendLine(
                LogitechHidppBleClient.probeAndSwitch(
                    context = ctx,
                    modeLabel = "Shizuku-GATT",
                    targetHostIndex = targetHostIndex,
                    knownMacAddress = macAddress?.takeIf { it.isNotBlank() }
                )
            )
        }
        return sb.toString().trim()
    }

    override fun installApkFromFd(apkFd: ParcelFileDescriptor?, expectedBytes: Long): String {
        if (apkFd == null) return "ERR: null apkFd"
        val tmpApk = File("/data/local/tmp/extdesk_update.apk")
        return try {
            var total = 0L
            ParcelFileDescriptor.AutoCloseInputStream(apkFd).use { input ->
                tmpApk.outputStream().use { out ->
                    val buf = ByteArray(65536)
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        total += n
                    }
                    out.flush()
                }
            }
            if (total <= 0L || (expectedBytes > 0L && total != expectedBytes)) {
                tmpApk.delete()
                return "ERR: APK copy size mismatch (written=$total, expected=$expectedBytes)"
            }
            tmpApk.setReadable(true, false)

            // Use trap '' HUP so the relaunch subshell survives if Android restarts our app/UserService upon replacement.
            val script =
                "trap '' HUP; " +
                "OUT=\$(pm install -r -d /data/local/tmp/extdesk_update.apk 2>&1); " +
                "RC=\$?; " +
                "rm -f /data/local/tmp/extdesk_update.apk; " +
                "echo \"\$OUT\"; " +
                "if [ \$RC -eq 0 ]; then (sleep 0.7; am start -n com.extdesk.remote/.ui.MainActivity >/dev/null 2>&1) & fi; " +
                "exit \$RC"

            val p = ProcessBuilder("sh", "-c", script).redirectErrorStream(true).start()
            val out = p.inputStream.bufferedReader().readText().trim()
            val rc = p.waitFor()
            if (rc == 0 && out.contains("Success", ignoreCase = true)) {
                "OK: $out"
            } else {
                "ERR(rc=$rc): $out"
            }
        } catch (t: Throwable) {
            try {
                tmpApk.delete()
            } catch (_: Throwable) {
            }
            "ERR: ${t.javaClass.simpleName}: ${t.message}"
        }
    }

    private fun probeHidrawNodes(): String {
        return try {
            val hidraws = File("/dev").listFiles { f -> f.name.startsWith("hidraw") }.orEmpty().sortedBy { it.name }
            if (hidraws.isEmpty()) {
                "[Shizuku-hidraw] No /dev/hidraw* nodes found"
            } else {
                val summary = hidraws.joinToString("; ") { f ->
                    val r = f.canRead()
                    val w = f.canWrite()
                    val openResult = try {
                        java.io.RandomAccessFile(f, "rw").use { "open(rw)=OK" }
                    } catch (t: Throwable) {
                        "open(rw)=${t.javaClass.simpleName}:${t.message}"
                    }
                    "${f.absolutePath}(r=$r,w=$w,$openResult)"
                }
                "[Shizuku-hidraw] Found ${hidraws.size}: $summary"
            }
        } catch (t: Throwable) {
            "[Shizuku-hidraw] ERR: ${t.javaClass.simpleName}: ${t.message}"
        }
    }

    @SuppressLint("PrivateApi", "DiscouragedPrivateApi")
    private fun obtainShellContext(): Context? {
        return try {
            val atClass = Class.forName("android.app.ActivityThread")
            val currentMethod = atClass.getMethod("currentActivityThread")
            var at = currentMethod.invoke(null)
            if (at == null) {
                val systemMain = atClass.getMethod("systemMain")
                at = systemMain.invoke(null)
            }
            val getSystemContext = atClass.getMethod("getSystemContext")
            val sysCtx = getSystemContext.invoke(at) as? Context ?: return null
            try {
                sysCtx.createPackageContext(
                    "com.android.shell",
                    Context.CONTEXT_INCLUDE_CODE or Context.CONTEXT_IGNORE_SECURITY
                )
            } catch (_: Throwable) {
                try {
                    sysCtx.createPackageContext("com.android.shell", Context.CONTEXT_IGNORE_SECURITY)
                } catch (_: Throwable) {
                    sysCtx
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "obtainShellContext failed: ${t.message}")
            null
        }
    }

    override fun destroy() {
        stopInputGrab()
        System.exit(0)
    }

    private fun getSurfaceControlClass(): Class<*> {
        cachedSurfaceControlClass?.let { return it }
        val clazz = Class.forName("android.view.SurfaceControl")
        cachedSurfaceControlClass = clazz
        return clazz
    }

    @SuppressLint("PrivateApi", "DiscouragedPrivateApi", "BlockedPrivateApi")
    private fun loadDisplayControlClass(): Class<*>? {
        cachedDisplayControlClass?.let { return it }
        return try {
            // Android 14+ moved physical display APIs into services.jar -> DisplayControl
            val factoryClass = Class.forName("com.android.internal.os.ClassLoaderFactory")
            val createClassLoader = factoryClass.getDeclaredMethod(
                "createClassLoader",
                String::class.java,
                String::class.java,
                String::class.java,
                ClassLoader::class.java,
                Int::class.javaPrimitiveType,
                Boolean::class.javaPrimitiveType,
                String::class.java
            )
            val classLoader = createClassLoader.invoke(
                null,
                "/system/framework/services.jar",
                null,
                null,
                ClassLoader.getSystemClassLoader(),
                0,
                true,
                null
            ) as ClassLoader

            val displayControl = classLoader.loadClass("com.android.server.display.DisplayControl")

            // Load libandroid_servers.so so native methods on DisplayControl resolve cleanly
            try {
                val loadLibrary0 = Runtime::class.java.getDeclaredMethod(
                    "loadLibrary0",
                    Class::class.java,
                    String::class.java
                )
                loadLibrary0.isAccessible = true
                loadLibrary0.invoke(Runtime.getRuntime(), displayControl, "android_servers")
            } catch (e: Throwable) {
                Log.w(TAG, "loadLibrary0(Class, String) fallback: ${e.message}")
                try {
                    val loadLibrary0Alt = Runtime::class.java.getDeclaredMethod(
                        "loadLibrary0",
                        ClassLoader::class.java,
                        String::class.java
                    )
                    loadLibrary0Alt.isAccessible = true
                    loadLibrary0Alt.invoke(Runtime.getRuntime(), classLoader, "android_servers")
                } catch (e2: Throwable) {
                    Log.w(TAG, "loadLibrary0(ClassLoader, String) skipped: ${e2.message}")
                }
            }

            cachedDisplayControlClass = displayControl
            displayControl
        } catch (t: Throwable) {
            Log.w(TAG, "DisplayControl load failed (will try SurfaceControl fallback): ${t.message}")
            null
        }
    }

    private fun getPhysicalDisplayIds(): LongArray {
        if (Build.VERSION.SDK_INT >= 34) {
            val dc = loadDisplayControlClass()
            if (dc != null) {
                val method = dc.getMethod("getPhysicalDisplayIds")
                val result = method.invoke(null) as? LongArray
                if (result != null && result.isNotEmpty()) return result
            }
        }
        val sc = getSurfaceControlClass()
        val method = sc.getMethod("getPhysicalDisplayIds")
        return (method.invoke(null) as? LongArray) ?: LongArray(0)
    }

    private fun getInternalDisplayToken(): IBinder? {
        val ids = getPhysicalDisplayIds()
        if (ids.isEmpty()) return null
        val internalId = ids[0]

        if (Build.VERSION.SDK_INT >= 34) {
            val dc = loadDisplayControlClass()
            if (dc != null) {
                val method = dc.getMethod("getPhysicalDisplayToken", Long::class.javaPrimitiveType)
                val token = method.invoke(null, internalId) as? IBinder
                if (token != null) return token
            }
        }
        val sc = getSurfaceControlClass()
        val method = sc.getMethod("getPhysicalDisplayToken", Long::class.javaPrimitiveType)
        return method.invoke(null, internalId) as? IBinder
    }
}

package com.extdesk.remote.power

import android.annotation.SuppressLint
import android.os.Build
import android.os.IBinder
import android.util.Log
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

    override fun destroy() {
        System.exit(0)
    }

    private fun getSurfaceControlClass(): Class<*> {
        cachedSurfaceControlClass?.let { return it }
        val clazz = Class.forName("android.view.SurfaceControl")
        cachedSurfaceControlClass = clazz
        return clazz
    }

    @SuppressLint("PrivateApi", "DiscouragedPrivateApi")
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

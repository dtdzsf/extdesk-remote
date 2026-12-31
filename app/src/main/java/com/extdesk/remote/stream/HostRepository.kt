package com.extdesk.remote.stream

import android.content.Context
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.security.SecureRandom
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.UUID

data class SavedHost(
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    val address: String,
    val httpPort: Int = 47989,
    val httpsPort: Int = 47984,
    val paired: Boolean = false,
    val serverCertBase64: String? = null,
    val macAddress: String? = null,
    val gpuType: String = "",
    val online: Boolean = false
) {
    fun getServerCertificate(): X509Certificate? {
        val b64 = serverCertBase64 ?: return null
        return try {
            val der = Base64.decode(b64, Base64.DEFAULT)
            val cf = CertificateFactory.getInstance("X.509")
            cf.generateCertificate(ByteArrayInputStream(der)) as X509Certificate
        } catch (_: Throwable) {
            null
        }
    }
}

enum class ResolutionPreset(val label: String, val width: Int, val height: Int) {
    AUTO_EXTERNAL("自动匹配外接屏", 0, 0),
    FHD_1080P("1920 × 1080 (1080P)", 1920, 1080),
    QHD_1440P("2560 × 1440 (2K)", 2560, 1440),
    UHD_4K("3840 × 2160 (4K)", 3840, 2160)
}

enum class FpsPreset(val label: String, val fps: Int) {
    AUTO_EXTERNAL("自动匹配外接屏", 0),
    FPS_60("60 FPS", 60),
    FPS_90("90 FPS", 90),
    FPS_120("120 FPS", 120)
}

enum class VideoCodecPref(val label: String) {
    AUTO("自动 (优先 HEVC)"),
    HEVC("HEVC / H.265"),
    H264("H.264 / AVC"),
    AV1("AV1 (高压缩低码率)")
}

enum class ExternalWindowStrategy(val label: String, val desc: String) {
    OVERLAY("后台悬浮层 (推荐)", "支持切回微信/多任务不断流，适配绝大多数机型"),
    PRESENTATION("标准副屏 Presentation", "部分严格限制副屏悬浮窗的 ROM 兼容兜底")
}

data class StreamPreferences(
    val resolution: ResolutionPreset = ResolutionPreset.AUTO_EXTERNAL,
    val fps: FpsPreset = FpsPreset.AUTO_EXTERNAL,
    val bitrateMbps: Int = 25,
    val codec: VideoCodecPref = VideoCodecPref.AUTO,
    val playAudioOnPhone: Boolean = true,
    val mouseSensitivity: Float = 1.0f,
    val windowStrategy: ExternalWindowStrategy = ExternalWindowStrategy.OVERLAY,
    val showPerformanceHud: Boolean = true,
    val autoPrivacyCurtain: Boolean = true
)

class HostRepository(context: Context) {
    private val prefs = context.getSharedPreferences("extdesk_prefs", Context.MODE_PRIVATE)

    fun getOrCreateUniqueId(): String {
        val existing = prefs.getString("unique_id", null)
        if (!existing.isNullOrBlank()) return existing
        val bytes = ByteArray(8)
        SecureRandom().nextBytes(bytes)
        val generated = bytes.joinToString("") { "%02x".format(it) }
        prefs.edit().putString("unique_id", generated).apply()
        return generated
    }

    fun loadHosts(): List<SavedHost> {
        val raw = prefs.getString("saved_hosts_json", null) ?: return emptyList()
        return try {
            val arr = JSONArray(raw)
            val list = mutableListOf<SavedHost>()
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                list.add(
                    SavedHost(
                        id = obj.optString("id", UUID.randomUUID().toString()),
                        name = obj.optString("name", obj.optString("address")),
                        address = obj.optString("address"),
                        httpPort = obj.optInt("httpPort", 47989),
                        httpsPort = obj.optInt("httpsPort", 47984),
                        paired = obj.optBoolean("paired", false),
                        serverCertBase64 = obj.optString("serverCertBase64", "").ifBlank { null },
                        macAddress = obj.optString("macAddress", "").ifBlank { null },
                        gpuType = obj.optString("gpuType", "")
                    )
                )
            }
            list
        } catch (_: Throwable) {
            emptyList()
        }
    }

    fun saveHosts(hosts: List<SavedHost>) {
        val arr = JSONArray()
        hosts.forEach { h ->
            arr.put(
                JSONObject().apply {
                    put("id", h.id)
                    put("name", h.name)
                    put("address", h.address)
                    put("httpPort", h.httpPort)
                    put("httpsPort", h.httpsPort)
                    put("paired", h.paired)
                    put("serverCertBase64", h.serverCertBase64 ?: "")
                    put("macAddress", h.macAddress ?: "")
                    put("gpuType", h.gpuType)
                }
            )
        }
        prefs.edit().putString("saved_hosts_json", arr.toString()).apply()
    }

    fun loadStreamPreferences(): StreamPreferences {
        return StreamPreferences(
            resolution = ResolutionPreset.entries.getOrNull(prefs.getInt("pref_res", 0))
                ?: ResolutionPreset.AUTO_EXTERNAL,
            fps = FpsPreset.entries.getOrNull(prefs.getInt("pref_fps", 0))
                ?: FpsPreset.AUTO_EXTERNAL,
            bitrateMbps = prefs.getInt("pref_bitrate_mbps", 25).coerceIn(5, 100),
            codec = VideoCodecPref.entries.getOrNull(prefs.getInt("pref_codec", 0))
                ?: VideoCodecPref.AUTO,
            playAudioOnPhone = prefs.getBoolean("pref_audio_phone", true),
            mouseSensitivity = prefs.getFloat("pref_mouse_sens", 1.0f).coerceIn(0.3f, 3.0f),
            windowStrategy = ExternalWindowStrategy.entries.getOrNull(prefs.getInt("pref_win_strategy", 0))
                ?: ExternalWindowStrategy.OVERLAY,
            showPerformanceHud = prefs.getBoolean("pref_show_hud", true),
            autoPrivacyCurtain = prefs.getBoolean("pref_privacy_curtain", true)
        )
    }

    fun saveStreamPreferences(p: StreamPreferences) {
        prefs.edit()
            .putInt("pref_res", p.resolution.ordinal)
            .putInt("pref_fps", p.fps.ordinal)
            .putInt("pref_bitrate_mbps", p.bitrateMbps)
            .putInt("pref_codec", p.codec.ordinal)
            .putBoolean("pref_audio_phone", p.playAudioOnPhone)
            .putFloat("pref_mouse_sens", p.mouseSensitivity)
            .putInt("pref_win_strategy", p.windowStrategy.ordinal)
            .putBoolean("pref_show_hud", p.showPerformanceHud)
            .putBoolean("pref_privacy_curtain", p.autoPrivacyCurtain)
            .apply()
    }
}

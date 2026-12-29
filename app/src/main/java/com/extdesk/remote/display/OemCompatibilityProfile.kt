package com.extdesk.remote.display

import android.os.Build

enum class OemFamily(val displayName: String) {
    COLOROS("OPPO / OnePlus / Realme (ColorOS)"),
    HYPEROS("Xiaomi / Redmi / POCO (HyperOS / MIUI)"),
    ONEUI("Samsung (OneUI)"),
    ORIGINOS("vivo / iQOO (OriginOS / FuntouchOS)"),
    MAGICOS("Honor (MagicOS)"),
    PIXEL_AOSP("Google Pixel / 原生 Android (AOSP)"),
    MOTOROLA("Motorola (Ready For / MyUX)"),
    NOTHING("Nothing OS"),
    GENERIC("通用 Android 设备")
}

data class OemProfile(
    val family: OemFamily,
    val manufacturer: String,
    val model: String,
    val androidVersion: String,
    val sdkInt: Int,
    val supportsDisplayControlApi: Boolean,
    val recommendations: List<String>
)

/**
 * Multi-OEM compatibility advisor so ExtDesk Remote adapts gracefully across
 * OnePlus/OPPO, Xiaomi, Samsung, vivo, Honor, Pixel, Motorola, and generic ROMs.
 */
object OemCompatibilityProfile {

    fun detect(): OemProfile {
        val mfg = (Build.MANUFACTURER ?: "").lowercase()
        val brand = (Build.BRAND ?: "").lowercase()
        val combined = "$mfg $brand"

        val family = when {
            combined.contains("oneplus") || combined.contains("oppo") || combined.contains("realme") -> OemFamily.COLOROS
            combined.contains("xiaomi") || combined.contains("redmi") || combined.contains("poco") -> OemFamily.HYPEROS
            combined.contains("samsung") -> OemFamily.ONEUI
            combined.contains("vivo") || combined.contains("iqoo") -> OemFamily.ORIGINOS
            combined.contains("honor") -> OemFamily.MAGICOS
            combined.contains("google") -> OemFamily.PIXEL_AOSP
            combined.contains("motorola") -> OemFamily.MOTOROLA
            combined.contains("nothing") -> OemFamily.NOTHING
            else -> OemFamily.GENERIC
        }

        val tips = mutableListOf<String>()
        when (family) {
            OemFamily.COLOROS -> {
                tips += "建议在「应用管理 → 耗电管理」中允许 ExtDesk 后台完全运行，避免切回微信后被 ColorOS 墓碑机制冻结。"
                tips += "ColorOS 默认无独立 DeX，本软件直接通过后台副屏 Overlay 实现原生分辨率输出；如真息屏触发 HWC 联动断 HDMI，将自动降级为 OLED 纯黑遮罩。"
            }
            OemFamily.HYPEROS -> {
                tips += "小米/HyperOS 需在「权限管理」中开启「后台弹出界面」和「悬浮窗」，并在省电策略中设为「无限制」。"
                tips += "若小米 USB 调试授权 Shizuku 失败，请确认开发者选项中已开启「USB 调试（安全设置）」。"
            }
            OemFamily.ONEUI -> {
                tips += "三星设备接入 HDMI 时若自动弹出 Samsung DeX，建议在系统设置中关闭「连接 HDMI 时自动启动 DeX」，由 ExtDesk 接管外接屏以避免窗口冲突。"
            }
            OemFamily.ORIGINOS -> {
                tips += "vivo / iQOO 请在 i 管家 → 应用管理中允许「悬浮窗」和「后台高耗电」，确保切后台持续 60/120fps 渲染。"
            }
            OemFamily.MAGICOS -> {
                tips += "荣耀设备若自动进入电脑模式，可先切回手机镜像模式，再由 ExtDesk 接管外接显示器实现原生分辨率双焦点。"
            }
            OemFamily.PIXEL_AOSP -> {
                tips += "原生 Android 15/16 对 DisplayControl 与后台副屏 Overlay 兼容性最佳；建议在开发者选项关闭系统实验性桌面模式以免冲突。"
            }
            OemFamily.MOTOROLA -> {
                tips += "摩托罗拉接入外接屏时若弹出 Ready For 菜单，请选择镜像/取消后再由 ExtDesk 接管。"
            }
            else -> {
                tips += "请确保授予「悬浮窗权限」并关闭系统电池优化；若后台 Overlay 受限，可在设置中切换为「标准副屏 Presentation」兼容模式。"
            }
        }

        return OemProfile(
            family = family,
            manufacturer = Build.MANUFACTURER ?: "Unknown",
            model = Build.MODEL ?: "Unknown",
            androidVersion = Build.VERSION.RELEASE ?: "?",
            sdkInt = Build.VERSION.SDK_INT,
            supportsDisplayControlApi = Build.VERSION.SDK_INT >= 34,
            recommendations = tips
        )
    }
}

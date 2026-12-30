<p align="center">
  <img src="docs/icon.png" width="128" height="128" alt="ExtDesk Remote Icon" />
</p>

<h1 align="center">ExtDesk Remote</h1>

**让任意支持 USB-C 视频输出（DP Alt Mode）的 Android 手机，无需三星 DeX 也能外接显示器变身独立、满屏、双焦点、可息屏的 Sunshine / Apollo 远程桌面终端。**

> Turn any DP-Alt-Mode Android phone (OnePlus / OPPO / Xiaomi / vivo / Honor / Pixel / Samsung / Motorola) into an independent, native-resolution, dual-focus, screen-off-capable external-display remote desktop client for **Sunshine / Apollo**.

---

## 为什么做这个项目？

很多 Android 旗舰机（如一加13、小米、vivo 等）硬件支持 Type-C 转 HDMI 输出，但系统没有成熟的桌面模式（DeX）：
1. **直接插线只是手机镜像** — 比例不对、四周大黑边，手机被占用无法干别的；
2. **用实验性桌面模式/投屏软件** — 鼠标光标老跑回手机屏、点一下手机微信就会抢焦点、手机一锁屏 HDMI 就断掉。

**ExtDesk Remote** 从底层重新设计了外接屏远程串流链路：

- **后台副屏原生满屏渲染**：前台服务直接将 Moonlight 硬件解码画面（MediaCodec H.264 / HEVC / AV1）输出到外接显示器独立 `SurfaceView`（自动匹配显示器原生分辨率/刷新率，无黑边）；**手机可自由切回桌面、刷微信、回消息，外接屏 60/120fps 持续运行不中断**。
- **四层可插拔键鼠独占（彻底解决鼠标跑屏与抢焦点）**：
  - **路线 1（免 Root 推荐）**：通过 Android 官方 `UsbManager.claimInterface(intf, true)` 剥离内核 `usbhid` 驱动，独占扩展坞上的 2.4G/有线键鼠（内置通用 **USB HID Report Descriptor 解析器**，适配各品牌鼠标）。Android 系统完全看不到这套键鼠，光标永不跑回手机屏，实现**真·物理双焦点**！
  - **路线 2（免 Root 推荐·纯蓝牙已验证）**：利用已授权的 **Shizuku (ADB Shell)** 身份直接运行 `libevdev_grabber.so` 执行 `EVIOCGRAB`，**无需 Root 也无需 USB 扩展坞**即可独占纯蓝牙键鼠（已在 OnePlus 13 / Android 17 上实测验证同时独占 MX Master 3S + 蓝牙键盘！），并支持**蓝牙切回自动重新独占**与 **MX Master 3S 高精度滚轮（`REL_WHEEL_HI_RES`）**。
  - **路线 3（Root 纯蓝牙终极解）**：通过 `su` 运行原生 AArch64 `libevdev_grabber.so`，对蓝牙鼠标/键盘执行 `ioctl(EVIOCGRAB, 1)` 物理独占（自动排除手机触控屏，支持 `Ctrl+Alt+Esc` 紧急释放），双模鼠标切蓝牙即可零线材实现真双焦点。
  - **路线 4（免 Root 纯蓝牙兜底）**：`PointerCapture` 绑定 OLED 黑屏专注模式，在专注使用大屏期间锁死蓝牙鼠标不越界。
- **双模式手机息屏（不断 HDMI）**：
  - **Shizuku 真·物理关内屏**：适配 Android 11–16（含 Android 14+ `DisplayControl`），仅关闭手机内置屏幕电源并内置 **1.5s HDMI 看门狗**（若某些 ROM 的 HWC 联动断外屏，自动亮屏并无感降级）；连按两次音量下键或拔线立即唤醒。
  - **OLED 纯黑省电遮罩**：零权限兜底，AMOLED 纯黑像素不发光、防烧屏、防误触。
- **原生支持 Sunshine / Apollo / GameStream**：
  - 支持局域网 mDNS 自动发现、手动添加 IP（支持 Tailscale / EasyTier / IPv6）、4 位 PIN 配对、应用列表拉取、音频路由选择、手机文字/剪贴板直发 PC（支持中文），以及应急虚拟触控板。
  - 强烈推荐电脑端使用 **[Apollo](https://github.com/ClassicOldSong/Apollo)**（Sunshine 增强分支），连接时自动按你外接显示器的物理分辨率创建虚拟显示器，不改变电脑原显示器设置。

---

## 多品牌 Android 机型适配矩阵

| 品牌 / ROM | 外接屏后台 Overlay | 兼容降级 Presentation | USB HID 独占 (免Root) | Root 蓝牙独占 | 手机息屏 | 建议配置 |
| :--- | :---: | :---: | :---: | :---: | :---: | :--- |
| **OPPO / 一加 / 真我 (ColorOS)** | ✅ | ✅ | ✅ | ✅ | Shizuku / OLED 黑屏 | 耗电管理设为允许后台完全运行 |
| **小米 / 红米 (HyperOS / MIUI)** | ✅ | ✅ | ✅ | ✅ | Shizuku / OLED 黑屏 | 开启「悬浮窗」「后台弹出界面」「省电无限制」 |
| **三星 (OneUI)** | ✅ | ✅ | ✅ | ✅ | Shizuku / OLED 黑屏 | 建议关闭「连接 HDMI 时自动启动 DeX」 |
| **vivo / iQOO (OriginOS)** | ✅ | ✅ | ✅ | ✅ | Shizuku / OLED 黑屏 | 允许悬浮窗与后台高耗电 |
| **荣耀 (MagicOS)** | ✅ | ✅ | ✅ | ✅ | Shizuku / OLED 黑屏 | 切回非电脑模式后由 ExtDesk 接管 |
| **Google Pixel / 原生 AOSP** | ✅ | ✅ | ✅ | ✅ | Shizuku / OLED 黑屏 | 原生 Android 15/16 兼容性最佳 |

> 欢迎在 GitHub Issues 贴出 App 内「诊断适配 → 复制诊断报告」的结果，帮助完善更多机型适配！

---

## 电脑端准备（推荐 Apollo / Sunshine）

1. 在家里电脑安装 **[Apollo](https://github.com/ClassicOldSong/Apollo)**（或 **[Sunshine](https://github.com/LizardByte/Sunshine)**）。
2. 如需在办公室远程连接家里电脑（无公网 IP），在电脑和手机安装 **EasyTier** 或 **Tailscale** 组网即可直连；如家庭宽带已有公网 IPv6 也可直接通过 IPv6 地址连接。
3. 打开 **ExtDesk Remote → 主机串流**，输入电脑 IP（默认端口 `47989`），点击 **PIN 配对**，在电脑端 Sunshine/Apollo 网页的 PIN 页面输入 4 位数字完成配对。
4. 手机通过 Type-C 转 HDMI 扩展坞接上显示器，点击 **选择应用投外接屏** 即可开干！

---

## 从源码编译

本项目会自动通过 Gradle `:app:setupMoonlightDeps` 任务下载并校验官方预编译原生依赖（`opus`、`openssl`、`libexpat`），无需手动准备 C 库：

* 环境要求：**JDK 17**、**Android SDK Platform 35**、**CMake 3.22.1**、**NDK 26/27**
* 编译命令：
  ```bash
  gradle assembleDebug
  ```
* 产物路径：`app/build/outputs/apk/debug/app-debug.apk`

---

## 开源协议与致谢

本项目基于 **[GNU General Public License v3.0 (GPL-3.0)](LICENSE)** 开源。

* 串流协议与底层 C 核心集成自开源项目 [moonlight-stream/moonlight-common-c](https://github.com/moonlight-stream/moonlight-common-c) 与 [moonlight-stream/moonlight-android](https://github.com/moonlight-stream/moonlight-android)（GPL-3.0）。
* 内屏物理电源控制思路参考自开源项目 [Genymobile/scrcpy](https://github.com/Genymobile/scrcpy) 与 [RikkaApps/Shizuku](https://github.com/RikkaApps/Shizuku)。

<p align="center">
  <img src="docs/icon.png" width="128" height="128" alt="ExtDesk Remote Icon" />
</p>

<h1 align="center">ExtDesk Remote</h1>

<p align="center">
  <a href="https://github.com/dtdzsf/extdesk-remote/releases/latest">
    <img src="https://img.shields.io/github/v/release/dtdzsf/extdesk-remote?style=flat-square&color=38bdf8" alt="Latest Release" />
  </a>
  <img src="https://img.shields.io/badge/Android-11%20~%2017%20(SDK%2030--37)-4ade80?style=flat-square" alt="Android 11-17" />
  <img src="https://img.shields.io/badge/License-GPL--3.0-f59e0b?style=flat-square" alt="GPL-3.0" />
</p>

**让任意支持 USB-C 视频输出（DP Alt Mode）的 Android 手机，无需三星 DeX、无需 Root，也能外接显示器变身独立、满屏、双焦点、可息屏、支持罗技鼠标一键切设备的 Sunshine / Apollo 远程桌面终端。**

> Turn any DP-Alt-Mode Android phone (OnePlus / OPPO / Xiaomi / vivo / Honor / Pixel / Samsung / Motorola) into an independent, native-resolution, dual-focus, screen-off-capable external-display remote desktop client for **Sunshine / Apollo** — with **zero-root Shizuku Bluetooth input grab** and **Logitech HID++ Easy-Switch KVM switching**.

---

## 为什么做这个项目？

很多 Android 旗舰机（如一加 13、小米、vivo 等）硬件支持 Type-C 转 HDMI 输出，但系统缺少成熟的桌面模式（DeX）：
1. **直接插线只是手机镜像** — 比例不对、四周大黑边，手机桌面/微信内容直接暴露在办公大屏上，且手机被占用无法干别的；
2. **用实验性桌面模式 / 普通投屏软件** — 鼠标光标老跑回手机屏、点一下手机微信就会抢焦点、手机一锁屏 HDMI 就断掉；
3. **双模鼠标来回切设备麻烦** — 像罗技 MX Master 3S 的 Easy-Switch 按钮在鼠标底部，切一次就得翻一次鼠标。

**ExtDesk Remote** 从底层重新设计了整套外接屏远程串流与输入链路。

---

## 核心特性

### 1. 外接屏原生满屏渲染 & 隐私防镜像
- **后台副屏独立解码输出**：前台服务直接将 Moonlight 硬件解码画面（MediaCodec H.264 / HEVC / AV1）输出到外接显示器独立 `SurfaceView`（自动通过 SOPS 匹配外接显示器原生分辨率/刷新率，如 1080p / 2K / 4K，无黑边）；**手机可自由切回桌面、刷微信、回消息，外接屏 60/120fps 持续运行不中断**。
- **插入即黑屏防镜像（隐私待机幕布）**：插入 Type-C 转 HDMI 后尚未手动连接电脑前、或主动断开串流后，自动在外接显示器铺设纯黑隐私层，**彻底阻止手机桌面和聊天消息被镜像投到办公显示器上**。
- **多品牌窗口双策略**：默认使用后台 `TYPE_APPLICATION_OVERLAY`，并内置标准副屏 `Presentation` 兼容兜底，适配不同厂商 ROM。

### 2. 四层可插拔键鼠独占（真·物理双焦点，光标永不跑回手机屏）
- **路线 1 · Shizuku 蓝牙独占（免 Root · 推荐，已在一加 13 / Android 17 实测验证）**：
  - 无需 Root、无需 USB 扩展坞！利用 Shizuku（ADB Shell）身份运行原生 `libevdev_grabber.so` 执行 `ioctl(EVIOCGRAB, 1)`，直接物理独占纯蓝牙鼠标与蓝牙键盘（已验证同时独占 **MX Master 3S + 蓝牙机械键盘**）；
  - 支持 **蓝牙切回自动重新独占**（记忆设备签名，从办公电脑切回手机蓝牙后 0.6s 自动重新接管，免碰手机）；
  - 原生支持 **高精度平滑滚轮（`REL_WHEEL_HI_RES` / `REL_HWHEEL_HI_RES`）**，完美发挥 MX Master 3S 电磁滚轮手感；支持部分断线容错与 `Ctrl+Alt+Esc` 紧急释放。
- **路线 2 · USB HID 独占（免 Root）**：通过 Android 官方 `UsbManager.claimInterface(intf, true)` 剥离内核 `usbhid` 驱动，独占扩展坞上的 2.4G / 有线键鼠（内置通用 **USB HID Report Descriptor 解析器**，兼容罗技/雷蛇/雷柏/Keychron 等各品牌）。
- **路线 3 · Root 蓝牙 / Evdev 独占**：通过 `su` 运行原生 AArch64 `libevdev_grabber.so` 执行 `EVIOCGRAB`（自动排除手机触控屏防锁死）。
- **路线 4 · PointerCapture 兜底（免 Root）**：绑定 OLED 黑屏专注模式，在专注大屏期间锁死蓝牙鼠标不越界。

### 3. 罗技 Easy-Switch 快捷键免 Root 一键切设备（硬件 KVM 闭环）
- **突破 Android 蓝牙限制**：无需 Root！利用 Shizuku 进程（`com.android.shell`）原生持有的 `BLUETOOTH_PRIVILEGED` 权限，直接访问标准 BLE HOGP HID 服务（`0x1812` → `0x2A4D` Report ID `0x11`），向鼠标下发罗技官方 **HID++ 2.0 `0x1814 (CHANGE_HOST)`** 切通道指令，实测仅需 **~0.1–0.2 秒** 即可让鼠标物理跳回电脑通道！
- **自定义鼠标功能键触发**：支持在 **「键鼠独占」** 页开启，自定义绑定 **后退键 (`BTN_SIDE`) / 前进键 (`BTN_EXTRA`) / 滚轮中键 (`BTN_MIDDLE`)** 切向任意目标通道（通道 1 / 2 / 3）；
- **零误触拦截 + 无缝闭环**：独占期间按下触发键会被完整吞掉（绝不误触远程电脑里的后退/前进），配合 **PC 端同键位切通道方案 + 本软件蓝牙切回自动重新独占**，实现 **「办公电脑 ↔ 手机外接屏远程电脑」免翻鼠标无缝硬件 KVM 切换**！

### 4. 实时性能浮层、热调码率、流量统计 & 会话管理
- **右上角暗色玻璃态性能浮层（HUD）**：参考 UU 远程 / Moonlight 布局，可一键开关；紧凑展示 **实时帧率、实际码率 / 设定码率、RTT 延迟与抖动、硬件解码耗时（ms）、本次流量与时长、键鼠独占状态**（局部边界重绘，杜绝全屏合成闪烁）。
- **码率实时热切换**：串流中拖动码率滑块或点击预设（10 / 20 / 35 / 50 / 80 Mbps），通过 `/resume` 原位复用外接屏 `Surface` 约 **0.5 秒无感生效**，不断会话、不断流量统计。
- **远程流量统计（本次 / 今日 / 本月 / 历史记录）**：基于系统 UID 真实收发字节统计（含音视频与键鼠控制），实时显示本次消耗与预估 **GB/h**、今日/本月自动跨天跨月归零累计，以及最近会话历史记录，移动流量远程办公心里有底。
- **一键「断开并关闭虚拟屏」（`/cancel`）**：区分「仅暂停串流」与「断开并关闭虚拟屏」，彻底结束 Apollo/Sunshine 远程会话并干净卸载电脑端虚拟显示器，不再残留多余屏幕。

### 5. 双模式手机息屏（不断 HDMI）
- **Shizuku 真·物理关内屏**：适配 Android 11–17（含 Android 14+ `DisplayControl` + `SurfaceControl.setDisplayPowerMode`），仅关闭手机内置屏幕电源并内置 **1.5s HDMI 看门狗**（若部分 ROM 的 HWC 联动断外屏会自动恢复并无感降级）；连按两次音量下键或拔线立即唤醒。
- **OLED 纯黑省电遮罩**：零权限兜底，AMOLED 纯黑像素不发光、防烧屏、防误触。

### 6. 正式 Release 签名 & App 内置 Shizuku 免密码静默更新
- **正式 Release 签名**：使用项目固定正式签名证书构建，去除 `Android Debug` 标识，后续版本永久平滑覆盖升级不丢主机配置与配对证书。
- **免密码静默自更新**：在 **「诊断适配」** 页支持一键检查 GitHub 最新 Release（可选 **GitHub 国内加速镜像 `gh-proxy`**）、实时进度下载，并通过 Shizuku 执行 `pm install -r -d` **彻底绕过 ColorOS 等系统安装器的“未知发行者”弹窗与锁屏密码校验**，约 2 秒完成覆盖安装并自动重启。

---

## 多品牌 Android 机型适配矩阵

| 品牌 / ROM | 外接屏后台 Overlay | 隐私防镜像黑屏 | Shizuku 蓝牙独占 (免Root) | USB HID 独占 (免Root) | 罗技 Easy-Switch (Shizuku) | 手机息屏 | 建议配置 |
| :--- | :---: | :---: | :---: | :---: | :---: | :---: | :--- |
| **OPPO / 一加 / 真我 (ColorOS)** | ✅ 已实测 | ✅ 已实测 | ✅ 已实测 (Android 17) | ✅ | ✅ 已实测 (0.2s) | Shizuku / OLED 黑屏 | 耗电管理设为允许后台完全运行 |
| **小米 / 红米 (HyperOS / MIUI)** | ✅ | ✅ | ✅ | ✅ | ✅ | Shizuku / OLED 黑屏 | 开启「悬浮窗」「后台弹出界面」「省电无限制」 |
| **三星 (OneUI)** | ✅ | ✅ | ✅ | ✅ | ✅ | Shizuku / OLED 黑屏 | 建议关闭「连接 HDMI 时自动启动 DeX」 |
| **vivo / iQOO (OriginOS)** | ✅ | ✅ | ✅ | ✅ | ✅ | Shizuku / OLED 黑屏 | 允许悬浮窗与后台高耗电 |
| **荣耀 (MagicOS)** | ✅ | ✅ | ✅ | ✅ | ✅ | Shizuku / OLED 黑屏 | 切回非电脑模式后由 ExtDesk 接管 |
| **Google Pixel / 原生 AOSP** | ✅ | ✅ | ✅ | ✅ | ✅ | Shizuku / OLED 黑屏 | 原生 Android 15–17 兼容性最佳 |

> 欢迎在 GitHub Issues 贴出 App 内「诊断适配 → 复制诊断报告」的结果，帮助完善更多机型适配！

---

## 快速上手（推荐搭配 Apollo）

### 1. 下载安装
前往 **[GitHub Releases](https://github.com/dtdzsf/extdesk-remote/releases/latest)** 下载最新 `ExtDesk-Remote-vX.Y.Z-release.apk` 安装到手机。  
后续更新直接在 App 内 **「诊断适配 → 检查 GitHub 新版本 → Shizuku 免密码静默更新」** 即可。

### 2. 家里电脑端准备
1. 安装 **[Apollo](https://github.com/ClassicOldSong/Apollo)**（强烈推荐，原生内置虚拟显示器，自动匹配你外接显示器的 1080p / 2K / 4K 分辨率）或 **[Sunshine](https://github.com/LizardByte/Sunshine)**；
2. 推荐在 Apollo 的 **Configuration → Audio/Video** 将虚拟屏策略设为 **仅在虚拟屏显示（`ensure_only_display`）**，避免连接后桌面留在家里物理主屏上只看到空白壁纸；
3. 如需跨网远程（办公室连家里无公网 IP），在电脑和手机安装 **EasyTier** / **Tailscale** 组网即可直连；家庭宽带有公网 IPv6 也可直接填 IPv6 地址。

### 3. 手机端连接与使用
1. 打开 **ExtDesk Remote → 诊断适配**，完成 **悬浮窗权限** 与 **Shizuku** 授权；
2. 切到 **主机串流**，输入家里电脑 IP（默认端口 `47989`），点击 **PIN 配对**，在电脑端 Apollo/Sunshine 网页 PIN 页面输入 4 位数字完成配对；
3. 手机通过 Type-C 转 HDMI 线接入显示器（此时自动进入纯黑隐私待机，不镜像手机内容），点击 **选择应用投外接屏 → Desktop** 即可满屏开干；
4. 切到 **键鼠独占**，勾选你的蓝牙鼠标/键盘启动 **Shizuku 蓝牙独占**；如使用 **罗技 MX Master 3S** 等鼠标，顺手打开底部 **「罗技 Easy-Switch 快捷键切设备」**（默认后退键 → 通道 1），即可享受免翻鼠标的无缝双机切换！

---

## 从源码编译

本项目会自动通过 Gradle `:app:setupMoonlightDeps` 任务下载并校验 SHA-256 的官方预编译原生依赖（`opus`、`openssl`、`libexpat`），无需手动准备 C 库：

* 环境要求：**JDK 17**、**Android SDK Platform 35**、**CMake 3.22.1**、**NDK 26 / 27**
* 运行单元测试与构建 Debug 包：
  ```bash
  gradle testDebugUnitTest assembleDebug
  ```
* 构建正式签名 Release 包：在项目根目录创建 `signing.properties`（已被 `.gitignore` 忽略）或设置环境变量 `EXTDESK_KEYSTORE_PATH` / `EXTDESK_KEYSTORE_PASSWORD` / `EXTDESK_KEY_ALIAS` / `EXTDESK_KEY_PASSWORD` 后运行：
  ```bash
  gradle testDebugUnitTest assembleRelease
  ```
* 产物路径：`app/build/outputs/apk/release/app-release.apk`

---

## 开源协议与致谢

本项目基于 **[GNU General Public License v3.0 (GPL-3.0)](LICENSE)** 开源。

* 串流协议与底层 C 核心集成自开源项目 [moonlight-stream/moonlight-common-c](https://github.com/moonlight-stream/moonlight-common-c) 与 [moonlight-stream/moonlight-android](https://github.com/moonlight-stream/moonlight-android)（GPL-3.0）。
* 内屏物理电源控制思路参考自开源项目 [Genymobile/scrcpy](https://github.com/Genymobile/scrcpy) 与 [RikkaApps/Shizuku](https://github.com/RikkaApps/Shizuku)。
* 罗技 HID++ 2.0 协议参考自社区开源项目 [Solaar](https://github.com/pwr-Solaar/Solaar) / [logiops](https://github.com/PixlOne/logiops)。

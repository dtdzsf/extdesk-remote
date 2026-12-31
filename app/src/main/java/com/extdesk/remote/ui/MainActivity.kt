package com.extdesk.remote.ui

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import android.view.KeyEvent
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.extdesk.remote.BuildConfig
import com.extdesk.remote.diag.DiagLogger
import com.extdesk.remote.display.ExternalContentMode
import com.extdesk.remote.display.OemCompatibilityProfile
import com.extdesk.remote.display.SecondaryDisplayService
import com.extdesk.remote.input.InputMode
import com.extdesk.remote.input.LogiEasySwitchTrigger
import com.extdesk.remote.input.RemoteInputEvent
import com.extdesk.remote.power.InternalDisplayPowerController
import com.extdesk.remote.stream.ExternalWindowStrategy
import com.extdesk.remote.stream.FpsPreset
import com.extdesk.remote.stream.ResolutionPreset
import com.extdesk.remote.stream.SavedHost
import com.extdesk.remote.stream.StreamStatus
import com.extdesk.remote.stream.SunshineHostManager
import com.extdesk.remote.stream.TrafficStatsRepository
import com.extdesk.remote.stream.VideoCodecPref
import com.extdesk.remote.update.AppUpdateManager
import com.extdesk.remote.update.UpdateStage
import com.limelight.nvstream.http.NvApp
import kotlinx.coroutines.launch
import rikka.shizuku.Shizuku
import kotlin.math.roundToInt

class MainActivity : ComponentActivity() {

    private var lastVolDownMs = 0L
    private lateinit var hostManager: SunshineHostManager

    private val shizukuPermissionListener =
        Shizuku.OnRequestPermissionResultListener { _, grantResult ->
            DiagLogger.i("Main", "Shizuku permission result: $grantResult")
            InternalDisplayPowerController.refreshShizukuStatus()
        }

    private val notifPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        DiagLogger.i("Main", "Notification permission granted=$granted")
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        hostManager = SunshineHostManager(applicationContext)
        Shizuku.addRequestPermissionResultListener(shizukuPermissionListener)
        InternalDisplayPowerController.refreshShizukuStatus()

        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }

        if (Settings.canDrawOverlays(this)) {
            SecondaryDisplayService.ensureStarted(this)
        }
        hostManager.startLanDiscovery()

        setContent {
            val colors = darkColorScheme(
                primary = Color(0xFF38BDF8),
                secondary = Color(0xFF4ADE80),
                background = Color(0xFF090E1A),
                surface = Color(0xFF111827),
                onBackground = Color(0xFFF8FAFC),
                onSurface = Color(0xFFE2E8F0)
            )
            MaterialTheme(colorScheme = colors) {
                Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                    ExtDeskAppRoot(
                        hostManager = hostManager,
                        onRequestOverlayPermission = { openOverlayPermissionSettings() }
                    )
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        DiagLogger.i("Main", "MainActivity resumed (foreground)")
        InternalDisplayPowerController.refreshShizukuStatus()
        if (Settings.canDrawOverlays(this)) {
            SecondaryDisplayService.ensureStarted(this)
        }
    }

    override fun onStop() {
        DiagLogger.i("Main", "MainActivity stopped (background)")
        super.onStop()
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_VOLUME_DOWN &&
            InternalDisplayPowerController.state.value.internalPanelPhysicallyOff
        ) {
            val now = SystemClock.elapsedRealtime()
            if (now - lastVolDownMs < 450L) {
                DiagLogger.i("Main", "Double Volume-Down emergency wake triggered")
                InternalDisplayPowerController.restoreInternalPanel()
                return true
            }
            lastVolDownMs = now
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onDestroy() {
        hostManager.stopLanDiscovery()
        Shizuku.removeRequestPermissionResultListener(shizukuPermissionListener)
        super.onDestroy()
    }

    private fun openOverlayPermissionSettings() {
        val intent = Intent(
            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
            Uri.parse("package:$packageName")
        )
        startActivity(intent)
    }
}

@Composable
private fun ExtDeskAppRoot(
    hostManager: SunshineHostManager,
    onRequestOverlayPermission: () -> Unit
) {
    var selectedTab by remember { mutableIntStateOf(0) }
    val tabs = listOf("主机串流", "大屏控制", "键鼠独占", "诊断适配")

    Scaffold(
        containerColor = Color(0xFF090E1A),
        bottomBar = {
            NavigationBar(containerColor = Color(0xFF0F172A)) {
                tabs.forEachIndexed { idx, label ->
                    NavigationBarItem(
                        selected = selectedTab == idx,
                        onClick = { selectedTab = idx },
                        icon = {
                            Text(
                                text = when (idx) {
                                    0 -> "PC"
                                    1 -> "HDMI"
                                    2 -> "HID"
                                    else -> "LOG"
                                },
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Bold,
                                color = if (selectedTab == idx) Color(0xFF38BDF8) else Color(0xFF94A3B8)
                            )
                        },
                        label = { Text(label, fontSize = 11.sp) }
                    )
                }
            }
        }
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
        ) {
            when (selectedTab) {
                0 -> HostsTab(
                    hostManager = hostManager,
                    onRequestOverlayPermission = onRequestOverlayPermission,
                    onStreamLaunched = { selectedTab = 1 }
                )
                1 -> ControlTab(hostManager = hostManager)
                2 -> InputTab(hostManager = hostManager)
                3 -> DiagnosticsTab(
                    hostManager = hostManager,
                    onRequestOverlayPermission = onRequestOverlayPermission
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun HostsTab(
    hostManager: SunshineHostManager,
    onRequestOverlayPermission: () -> Unit,
    onStreamLaunched: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val hosts by hostManager.hosts.collectAsState()
    val discovered by hostManager.discoveredHosts.collectAsState()
    val prefs by hostManager.preferences.collectAsState()
    val serviceState by SecondaryDisplayService.serviceState.collectAsState()
    val hasOverlayPerm = Settings.canDrawOverlays(context)

    var newHostAddr by remember { mutableStateOf("") }
    var newHostPort by remember { mutableStateOf("47989") }
    var pairingPinDialog by remember { mutableStateOf<Pair<SavedHost, String>?>(null) }
    var appPickerHost by remember { mutableStateOf<SavedHost?>(null) }
    var appList by remember { mutableStateOf<List<NvApp>>(emptyList()) }
    var busyMessage by remember { mutableStateOf<String?>(null) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        Text(
            text = "ExtDesk Remote v${BuildConfig.VERSION_NAME}",
            fontSize = 22.sp,
            fontWeight = FontWeight.Bold
        )
        Text(
            text = "Android 外接显示器独立 Sunshine / Apollo 远程桌面（免 DeX、双焦点、可息屏）",
            fontSize = 12.sp,
            color = Color(0xFF94A3B8)
        )

        // External Display Quick Banner
        SectionCard(title = "外接显示器状态") {
            val ext = serviceState.externalDisplay
            if (ext != null) {
                Text(
                    text = "已接入 Display #${ext.displayId} (${ext.name}) · ${ext.width}×${ext.height} @ ${"%.0f".format(ext.refreshRate)}Hz",
                    color = Color(0xFF4ADE80),
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 13.sp
                )
            } else {
                Text(
                    text = "尚未检测到外接 HDMI/DP 显示器（你仍可先添加并配对家里电脑的 Sunshine / Apollo）。",
                    color = Color(0xFFFBBF24),
                    fontSize = 12.sp
                )
            }
            if (!hasOverlayPerm) {
                Spacer(Modifier.height(8.dp))
                Button(onClick = onRequestOverlayPermission) {
                    Text("先授予悬浮窗权限（后台外接屏必需）")
                }
            }
        }

        // Add Host Card
        SectionCard(title = "添加 Sunshine / Apollo 主机") {
            Text(
                text = "支持局域网 IP、Tailscale / EasyTier 组网 IP 或 IPv6 地址（默认端口 47989）",
                fontSize = 12.sp,
                color = Color(0xFF94A3B8)
            )
            Spacer(Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(
                    value = newHostAddr,
                    onValueChange = { newHostAddr = it },
                    label = { Text("IP 或域名") },
                    singleLine = true,
                    modifier = Modifier.weight(1f)
                )
                OutlinedTextField(
                    value = newHostPort,
                    onValueChange = { newHostPort = it.filter { ch -> ch.isDigit() } },
                    label = { Text("端口") },
                    singleLine = true,
                    modifier = Modifier.width(88.dp)
                )
            }
            Spacer(Modifier.height(8.dp))
            Button(
                onClick = {
                    val addr = newHostAddr.trim()
                    if (addr.isBlank()) return@Button
                    val port = newHostPort.toIntOrNull() ?: 47989
                    val added = hostManager.addOrUpdateHost(addr, httpPort = port)
                    newHostAddr = ""
                    scope.launch {
                        busyMessage = "正在探测 ${added.address}..."
                        val res = hostManager.probeHost(added)
                        busyMessage = null
                        if (res.isFailure) {
                            Toast.makeText(context, "已保存，但暂未连上: ${res.exceptionOrNull()?.message}", Toast.LENGTH_SHORT).show()
                        } else {
                            Toast.makeText(context, "主机在线: ${res.getOrNull()?.name}", Toast.LENGTH_SHORT).show()
                        }
                    }
                },
                enabled = newHostAddr.isNotBlank()
            ) {
                Text("添加并探测主机")
            }

            if (discovered.isNotEmpty()) {
                Spacer(Modifier.height(10.dp))
                Text("局域网自动发现的主机 (mDNS):", fontSize = 12.sp, color = Color(0xFF38BDF8))
                Spacer(Modifier.height(4.dp))
                discovered.forEach { d ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 3.dp)
                            .background(Color(0xFF1E293B), RoundedCornerShape(8.dp))
                            .padding(8.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(d.name, fontSize = 13.sp, fontWeight = FontWeight.Medium)
                            Text("${d.address}:${d.port}", fontSize = 11.sp, color = Color(0xFF94A3B8))
                        }
                        OutlinedButton(onClick = {
                            val h = hostManager.addOrUpdateHost(d.address, d.name, d.port)
                            scope.launch { hostManager.probeHost(h) }
                        }) {
                            Text("添加")
                        }
                    }
                }
            }
        }

        // Saved Hosts Card
        SectionCard(title = "已保存的主机 (${hosts.size})") {
            if (busyMessage != null) {
                Text(busyMessage!!, fontSize = 12.sp, color = Color(0xFF38BDF8))
                Spacer(Modifier.height(6.dp))
            }
            if (hosts.isEmpty()) {
                Text("暂无已保存主机，请在上方输入家里电脑 IP 添加。", fontSize = 12.sp, color = Color(0xFF94A3B8))
            } else {
                hosts.forEach { host ->
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 5.dp)
                            .background(Color(0xFF1E293B), RoundedCornerShape(10.dp))
                            .padding(12.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(host.name, fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
                                Text(
                                    "${host.address}:${host.httpPort} ${if (host.gpuType.isNotBlank()) "| ${host.gpuType}" else ""}",
                                    fontSize = 11.sp,
                                    color = Color(0xFF94A3B8)
                                )
                            }
                            StatusBadge(
                                label = if (host.paired) "已配对" else "未配对",
                                ok = host.paired
                            )
                        }
                        Spacer(Modifier.height(8.dp))
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            OutlinedButton(onClick = {
                                scope.launch {
                                    busyMessage = "正在探测 ${host.name}..."
                                    val r = hostManager.probeHost(host)
                                    busyMessage = null
                                    Toast.makeText(
                                        context,
                                        if (r.isSuccess) "在线 (${r.getOrNull()?.name})" else "连接失败: ${r.exceptionOrNull()?.message}",
                                        Toast.LENGTH_SHORT
                                    ).show()
                                }
                            }) { Text("探测") }

                            if (!host.paired) {
                                Button(onClick = {
                                    scope.launch {
                                        val r = hostManager.pairHost(host) { pin ->
                                            pairingPinDialog = host to pin
                                        }
                                        pairingPinDialog = null
                                        if (r.isSuccess) {
                                            Toast.makeText(context, "配对成功！", Toast.LENGTH_SHORT).show()
                                        } else {
                                            Toast.makeText(context, r.exceptionOrNull()?.message ?: "配对失败", Toast.LENGTH_LONG).show()
                                        }
                                    }
                                }) { Text("PIN 配对") }
                            } else {
                                Button(onClick = {
                                    scope.launch {
                                        busyMessage = "正在获取 ${host.name} 应用列表..."
                                        val res = hostManager.fetchAppList(host)
                                        busyMessage = null
                                        if (res.isSuccess) {
                                            appList = res.getOrDefault(emptyList())
                                            appPickerHost = host
                                        } else {
                                            Toast.makeText(context, "获取应用列表失败: ${res.exceptionOrNull()?.message}", Toast.LENGTH_LONG).show()
                                        }
                                    }
                                }) { Text("选择应用投外接屏") }

                                OutlinedButton(onClick = {
                                    scope.launch {
                                        busyMessage = "正在关闭 ${host.name} 远程会话与虚拟屏..."
                                        SecondaryDisplayService.stopRemoteStream()
                                        val ok = hostManager.quitApp(host)
                                        busyMessage = null
                                        Toast.makeText(
                                            context,
                                            if (ok) "已关闭远程会话并卸载虚拟显示器" else "主机当前没有运行中的会话或关闭失败",
                                            Toast.LENGTH_SHORT
                                        ).show()
                                    }
                                }) { Text("结束会话(关虚拟屏)") }
                            }

                            TextButton(onClick = { hostManager.removeHost(host.id) }) {
                                Text("删除", color = Color(0xFFF87171))
                            }
                        }
                    }
                }
            }
        }

        // Stream Quality Preferences Card
        SectionCard(title = "串流画质与兼容设置") {
            Text("分辨率 (推荐自动匹配外接屏，搭配 Apollo 自动建虚拟屏)", fontSize = 12.sp, color = Color(0xFF94A3B8))
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                ResolutionPreset.entries.forEach { preset ->
                    FilterChip(
                        selected = prefs.resolution == preset,
                        onClick = { hostManager.updatePreferences(prefs.copy(resolution = preset)) },
                        label = { Text(preset.label, fontSize = 11.sp) }
                    )
                }
            }

            Spacer(Modifier.height(6.dp))
            Text("帧率", fontSize = 12.sp, color = Color(0xFF94A3B8))
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                FpsPreset.entries.forEach { preset ->
                    FilterChip(
                        selected = prefs.fps == preset,
                        onClick = { hostManager.updatePreferences(prefs.copy(fps = preset)) },
                        label = { Text(preset.label, fontSize = 11.sp) }
                    )
                }
            }

            Spacer(Modifier.height(6.dp))
            Text("视频码率: ${prefs.bitrateMbps} Mbps", fontSize = 12.sp, color = Color(0xFFCBD5E1))
            Slider(
                value = prefs.bitrateMbps.toFloat(),
                onValueChange = { hostManager.updatePreferences(prefs.copy(bitrateMbps = it.roundToInt())) },
                onValueChangeFinished = { SecondaryDisplayService.applyLiveBitrate(prefs.bitrateMbps) },
                valueRange = 5f..100f
            )

            Text("编码器偏好", fontSize = 12.sp, color = Color(0xFF94A3B8))
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                VideoCodecPref.entries.forEach { c ->
                    FilterChip(
                        selected = prefs.codec == c,
                        onClick = { hostManager.updatePreferences(prefs.copy(codec = c)) },
                        label = { Text(c.label, fontSize = 11.sp) }
                    )
                }
            }

            Spacer(Modifier.height(6.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(Modifier.weight(1f)) {
                    Text("在手机/蓝牙耳机播放远程电脑声音", fontSize = 13.sp)
                    Text("关闭则声音保留在家里电脑本地", fontSize = 11.sp, color = Color(0xFF94A3B8))
                }
                Switch(
                    checked = prefs.playAudioOnPhone,
                    onCheckedChange = { hostManager.updatePreferences(prefs.copy(playAudioOnPhone = it)) }
                )
            }

            Spacer(Modifier.height(6.dp))
            Text("多品牌外接屏窗口模式", fontSize = 12.sp, color = Color(0xFF94A3B8))
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                ExternalWindowStrategy.entries.forEach { s ->
                    FilterChip(
                        selected = prefs.windowStrategy == s,
                        onClick = { hostManager.updatePreferences(prefs.copy(windowStrategy = s)) },
                        label = { Text(s.label, fontSize = 11.sp) }
                    )
                }
            }
        }
    }

    // 4-Digit PIN Pairing Modal
    pairingPinDialog?.let { (host, pin) ->
        AlertDialog(
            onDismissRequest = {},
            title = { Text("Sunshine / Apollo PIN 配对") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("请在家里电脑打开 Sunshine / Apollo 网页端 (PIN 页面)，输入以下 4 位配对码：")
                    Text(
                        text = pin,
                        fontSize = 36.sp,
                        fontWeight = FontWeight.Bold,
                        fontFamily = FontFamily.Monospace,
                        color = Color(0xFF38BDF8)
                    )
                    Text("目标主机: ${host.name} (${host.address})", fontSize = 12.sp, color = Color(0xFF94A3B8))
                }
            },
            confirmButton = {
                TextButton(onClick = { pairingPinDialog = null }) { Text("后台等待") }
            }
        )
    }

    // App Picker Modal
    appPickerHost?.let { host ->
        AlertDialog(
            onDismissRequest = { appPickerHost = null },
            title = { Text("选择要投到外接屏的应用 (${host.name})") },
            text = {
                Column(
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    if (appList.isEmpty()) {
                        Text("主机未返回任何应用。")
                    } else {
                        appList.forEach { app ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .background(Color(0xFF1E293B), RoundedCornerShape(8.dp))
                                    .clickable {
                                        appPickerHost = null
                                        SecondaryDisplayService.startRemoteStream(
                                            context = context,
                                            host = host,
                                            app = app,
                                            prefs = prefs,
                                            uniqueId = hostManager.uniqueId,
                                            cryptoProvider = hostManager.cryptoProvider
                                        )
                                        onStreamLaunched()
                                    }
                                    .padding(12.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(app.appName, fontWeight = FontWeight.Medium, fontSize = 14.sp)
                                Text("投外接屏 →", fontSize = 12.sp, color = Color(0xFF38BDF8))
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { appPickerHost = null }) { Text("关闭") }
            }
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ControlTab(hostManager: SunshineHostManager) {
    val context = LocalContext.current
    val serviceState by SecondaryDisplayService.serviceState.collectAsState()
    val streamState by SecondaryDisplayService.streamState.collectAsState()
    val trafficSummary by SecondaryDisplayService.trafficSummary.collectAsState()
    val powerState by InternalDisplayPowerController.state.collectAsState()
    val inputState by SecondaryDisplayService.inputState.collectAsState()
    val prefs by hostManager.preferences.collectAsState()
    var textToSend by remember { mutableStateOf("") }
    var liveBitrateSlider by remember(prefs.bitrateMbps) { mutableStateOf(prefs.bitrateMbps.toFloat()) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        Text("大屏控制台", fontSize = 20.sp, fontWeight = FontWeight.Bold)

        // Live Stream Status Card
        SectionCard(title = "外接屏输出与串流状态") {
            val ext = serviceState.externalDisplay
            Text(
                text = if (ext != null) "显示器: #${ext.displayId} ${ext.width}×${ext.height}@${"%.0f".format(ext.refreshRate)}Hz" else "显示器: 未连接",
                fontSize = 13.sp,
                color = if (ext != null) Color(0xFF4ADE80) else Color(0xFFFBBF24)
            )
            Spacer(Modifier.height(4.dp))
            Text(
                text = "当前模式: ${
                    when (serviceState.contentMode) {
                        ExternalContentMode.REMOTE_STREAM -> "Sunshine / Apollo 远程桌面"
                        ExternalContentMode.DIAGNOSTIC_CANVAS -> "离线硬件自检画布 (${serviceState.diagnosticFps} FPS)"
                        ExternalContentMode.PRIVACY_CURTAIN -> "纯黑隐私待机 (已阻止手机镜像，等待手动连接)"
                        ExternalContentMode.NONE -> "空闲"
                    }
                }",
                fontSize = 13.sp
            )
            if (streamState.status != StreamStatus.IDLE) {
                Spacer(Modifier.height(4.dp))
                val actualMbps = "%.1f".format(streamState.actualBitrateMbps)
                val rttStr = if (streamState.rttMs > 0) "${streamState.rttMs}ms (±${streamState.rttVarMs}ms)" else "--"
                val decStr = if (streamState.decodeTimeMs > 0.05f) "%.1fms".format(streamState.decodeTimeMs) else "--"
                val sessTraffic = TrafficStatsRepository.formatBytes(streamState.sessionBytes)
                val sessDur = TrafficStatsRepository.formatDuration(streamState.sessionDurationSec)
                Text(
                    text = "${streamState.stageMessage}\n帧率: ${streamState.decodedFps}/${streamState.targetFps} FPS | 码率: $actualMbps / ${streamState.bitrateMbps} Mbps\n延迟: $rttStr | 解码: $decStr | 本次流量: $sessTraffic ($sessDur)",
                    fontSize = 12.sp,
                    fontFamily = FontFamily.Monospace,
                    color = if (streamState.status == StreamStatus.ERROR) Color(0xFFF87171) else Color(0xFF38BDF8)
                )
            }
            Text(
                text = "键鼠独占: ${inputState.statusText}",
                fontSize = 12.sp,
                color = if (inputState.active) Color(0xFF4ADE80) else Color(0xFF94A3B8)
            )
            Spacer(Modifier.height(8.dp))

            // Auto Pure-Black Privacy Curtain (blocks phone screen mirroring on HDMI plug-in / disconnect)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(Modifier.weight(1f)) {
                    Text("插入即黑屏防镜像 (隐私待机幕布)", fontSize = 13.sp, fontWeight = FontWeight.Medium)
                    Text("接入 HDMI 未连接电脑前或断开串流后自动黑屏，绝不镜像手机桌面/微信", fontSize = 11.sp, color = Color(0xFF94A3B8))
                }
                Switch(
                    checked = prefs.autoPrivacyCurtain,
                    onCheckedChange = { enabled ->
                        hostManager.updatePreferences(prefs.copy(autoPrivacyCurtain = enabled))
                        SecondaryDisplayService.setAutoPrivacyCurtain(enabled)
                    }
                )
            }

            Spacer(Modifier.height(8.dp))

            // Toggleable External Monitor Performance HUD
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(Modifier.weight(1f)) {
                    Text("外接屏右上角性能浮层 (HUD)", fontSize = 13.sp, fontWeight = FontWeight.Medium)
                    Text("精致小字显示帧率、实时码率、延迟、解码耗时与本次流量", fontSize = 11.sp, color = Color(0xFF94A3B8))
                }
                Switch(
                    checked = prefs.showPerformanceHud,
                    onCheckedChange = { enabled ->
                        hostManager.updatePreferences(prefs.copy(showPerformanceHud = enabled))
                        SecondaryDisplayService.setHudVisible(enabled)
                    }
                )
            }

            Spacer(Modifier.height(8.dp))
            // Live Bitrate Adjustment (seamless /resume in ~0.5s)
            val targetMbps = liveBitrateSlider.roundToInt()
            Text(
                text = "实时码率调节: $targetMbps Mbps (松手或点预设立即无缝生效)",
                fontSize = 12.sp,
                color = Color(0xFFCBD5E1)
            )
            Slider(
                value = liveBitrateSlider,
                onValueChange = { liveBitrateSlider = it },
                onValueChangeFinished = {
                    val mbps = liveBitrateSlider.roundToInt()
                    hostManager.updatePreferences(prefs.copy(bitrateMbps = mbps))
                    if (streamState.status == StreamStatus.STREAMING || streamState.status == StreamStatus.CONNECTING) {
                        SecondaryDisplayService.applyLiveBitrate(mbps)
                    }
                },
                valueRange = 5f..100f
            )
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                listOf(10, 20, 35, 50, 80).forEach { preset ->
                    FilterChip(
                        selected = prefs.bitrateMbps == preset,
                        onClick = {
                            liveBitrateSlider = preset.toFloat()
                            hostManager.updatePreferences(prefs.copy(bitrateMbps = preset))
                            if (streamState.status == StreamStatus.STREAMING || streamState.status == StreamStatus.CONNECTING) {
                                SecondaryDisplayService.applyLiveBitrate(preset)
                            }
                        },
                        label = { Text("${preset}M", fontSize = 11.sp) }
                    )
                }
            }

            Spacer(Modifier.height(10.dp))
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                if (serviceState.contentMode == ExternalContentMode.REMOTE_STREAM || streamState.status != StreamStatus.IDLE) {
                    Button(
                        onClick = { SecondaryDisplayService.quitRemoteSession() },
                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFEF4444))
                    ) { Text("断开并关闭虚拟屏") }

                    OutlinedButton(
                        onClick = { SecondaryDisplayService.stopRemoteStream() }
                    ) { Text("仅暂停串流") }
                } else if (serviceState.contentMode == ExternalContentMode.DIAGNOSTIC_CANVAS) {
                    Button(
                        onClick = { SecondaryDisplayService.stopRemoteStream() },
                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFEF4444))
                    ) { Text("关闭外接屏画布") }
                }
                OutlinedButton(onClick = { SecondaryDisplayService.ensureStarted(context) }) {
                    Text("重新扫描显示器")
                }
            }
        }

        // Remote Traffic Statistics Card (Session / Today / Month / History)
        SectionCard(title = "远程流量统计") {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                TrafficMetricTile(
                    modifier = Modifier.weight(1f),
                    label = "本次会话",
                    value = TrafficStatsRepository.formatBytes(trafficSummary.sessionBytes),
                    sub = if (trafficSummary.sessionDurationSec > 0L) {
                        val gbh = trafficSummary.estimatedGbPerHour()
                        if (gbh > 0.05f) "约 %.1f GB/h".format(gbh)
                        else TrafficStatsRepository.formatDuration(trafficSummary.sessionDurationSec)
                    } else "未串流",
                    accent = Color(0xFF38BDF8)
                )
                TrafficMetricTile(
                    modifier = Modifier.weight(1f),
                    label = "今日累计",
                    value = TrafficStatsRepository.formatBytes(trafficSummary.todayBytes),
                    sub = "自动跨天清零",
                    accent = Color(0xFF4ADE80)
                )
                TrafficMetricTile(
                    modifier = Modifier.weight(1f),
                    label = "本月累计",
                    value = TrafficStatsRepository.formatBytes(trafficSummary.monthBytes),
                    sub = "含音视频+控制",
                    accent = Color(0xFFC084FC)
                )
            }

            if (trafficSummary.recentSessions.isNotEmpty()) {
                Spacer(Modifier.height(10.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("最近远程记录", fontSize = 12.sp, color = Color(0xFF94A3B8))
                    TextButton(onClick = { SecondaryDisplayService.resetTrafficStats() }) {
                        Text("清零累计", fontSize = 11.sp, color = Color(0xFFF87171))
                    }
                }
                trafficSummary.recentSessions.take(5).forEach { rec ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 2.dp)
                            .background(Color(0xFF0F172A), RoundedCornerShape(8.dp))
                            .padding(horizontal = 10.dp, vertical = 6.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "${rec.timestampLabel} · ${rec.appName} (${TrafficStatsRepository.formatDuration(rec.durationSec)})",
                            fontSize = 11.sp,
                            color = Color(0xFFCBD5E1),
                            modifier = Modifier.weight(1f)
                        )
                        Text(
                            text = TrafficStatsRepository.formatBytes(rec.totalBytes),
                            fontSize = 12.sp,
                            fontFamily = FontFamily.Monospace,
                            fontWeight = FontWeight.SemiBold,
                            color = Color(0xFF38BDF8)
                        )
                    }
                }
            } else {
                Spacer(Modifier.height(6.dp))
                Text(
                    text = "每次结束远程会话后自动记录消耗流量与时长（统计基于系统 UID 真实收发字节，含视频/音频/键鼠）。",
                    fontSize = 11.sp,
                    color = Color(0xFF94A3B8)
                )
            }
        }

        // Dual-mode Screen Off Card
        SectionCard(title = "双模式手机息屏 (不断 HDMI)") {
            if (powerState.lastResult.isNotBlank()) {
                Text(powerState.lastResult, fontSize = 12.sp, color = Color(0xFF38BDF8))
                Spacer(Modifier.height(6.dp))
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    onClick = {
                        InternalDisplayPowerController.turnOffInternalPanelWithWatchdog(
                            context = context,
                            isExternalDisplayConnected = { SecondaryDisplayService.isExternalDisplayAttached() }
                        )
                    },
                    enabled = powerState.shizukuServiceBound
                ) { Text("Shizuku 真·关内屏") }

                OutlinedButton(
                    onClick = { InternalDisplayPowerController.restoreInternalPanel() },
                    enabled = powerState.shizukuServiceBound
                ) { Text("恢复亮屏") }
            }
            Spacer(Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = {
                    InternalDisplayPowerController.launchOledBlackout(context, enablePointerCapture = false)
                }) { Text("OLED 纯黑省电遮罩") }

                OutlinedButton(onClick = {
                    InternalDisplayPowerController.launchOledBlackout(context, enablePointerCapture = true)
                }) { Text("OLED 黑屏 + 锁蓝牙鼠标") }
            }
            Spacer(Modifier.height(6.dp))
            Text(
                text = "提示：若 Shizuku 真息屏被 ROM HWC 联动断外屏，1.5s 看门狗会自动恢复并降级到 OLED 黑屏；也可连按两次「音量下键」随时亮屏。",
                fontSize = 11.sp,
                color = Color(0xFF94A3B8)
            )
        }

        // Send Text / Clipboard to Remote PC
        SectionCard(title = "文字 / 剪贴板直发远程电脑") {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(
                    value = textToSend,
                    onValueChange = { textToSend = it },
                    label = { Text("支持中文/密码/命令直接输入到 PC") },
                    singleLine = true,
                    modifier = Modifier.weight(1f)
                )
                Button(
                    onClick = {
                        SecondaryDisplayService.sendUtf8Text(textToSend)
                        textToSend = ""
                    },
                    enabled = textToSend.isNotEmpty() && streamState.status == StreamStatus.STREAMING
                ) { Text("发送") }
            }
        }

        // Emergency Virtual Touchpad on Phone Screen
        SectionCard(title = "手机应急虚拟触控板") {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(140.dp)
                    .background(Color(0xFF0F172A), RoundedCornerShape(10.dp))
                    .border(1.dp, Color(0xFF334155), RoundedCornerShape(10.dp))
                    .pointerInput(Unit) {
                        detectDragGestures { change, dragAmount ->
                            change.consume()
                            SecondaryDisplayService.dispatchInputEvent(
                                RemoteInputEvent.MouseMove(
                                    dragAmount.x.roundToInt(),
                                    dragAmount.y.roundToInt(),
                                    "TOUCHPAD"
                                )
                            )
                        }
                    },
                contentAlignment = Alignment.Center
            ) {
                Text("单指滑动移动大屏光标", color = Color(0xFF64748B), fontSize = 13.sp)
            }
            Spacer(Modifier.height(8.dp))
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(
                    modifier = Modifier.weight(1f),
                    onClick = {
                        SecondaryDisplayService.dispatchInputEvent(RemoteInputEvent.MouseButton(RemoteInputEvent.BUTTON_LEFT, true, "TOUCHPAD"))
                        SecondaryDisplayService.dispatchInputEvent(RemoteInputEvent.MouseButton(RemoteInputEvent.BUTTON_LEFT, false, "TOUCHPAD"))
                    }
                ) { Text("左键") }
                OutlinedButton(
                    modifier = Modifier.weight(1f),
                    onClick = {
                        SecondaryDisplayService.dispatchInputEvent(RemoteInputEvent.MouseButton(RemoteInputEvent.BUTTON_RIGHT, true, "TOUCHPAD"))
                        SecondaryDisplayService.dispatchInputEvent(RemoteInputEvent.MouseButton(RemoteInputEvent.BUTTON_RIGHT, false, "TOUCHPAD"))
                    }
                ) { Text("右键") }
                OutlinedButton(
                    onClick = { SecondaryDisplayService.dispatchInputEvent(RemoteInputEvent.MouseScroll(2, 0, "TOUCHPAD")) }
                ) { Text("↑滚") }
                OutlinedButton(
                    onClick = { SecondaryDisplayService.dispatchInputEvent(RemoteInputEvent.MouseScroll(-2, 0, "TOUCHPAD")) }
                ) { Text("↓滚") }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun InputTab(hostManager: SunshineHostManager) {
    val context = LocalContext.current
    val inputState by SecondaryDisplayService.inputState.collectAsState()
    val serviceState by SecondaryDisplayService.serviceState.collectAsState()
    val prefs by hostManager.preferences.collectAsState()
    var selectedEvdevPaths by remember { mutableStateOf(setOf<String>()) }

    val btPermLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        DiagLogger.i("InputTab", "BLUETOOTH_CONNECT granted=$granted")
    }

    fun ensureBtConnectPerm() {
        if (Build.VERSION.SDK_INT >= 31 &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED
        ) {
            btPermLauncher.launch(Manifest.permission.BLUETOOTH_CONNECT)
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        Text("双路线键鼠独占引擎", fontSize = 20.sp, fontWeight = FontWeight.Bold)

        SectionCard(title = "选择独占模式") {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                InputMode.entries.forEach { mode ->
                    FilterChip(
                        selected = inputState.selectedMode == mode,
                        onClick = { SecondaryDisplayService.selectInputMode(mode) },
                        label = { Text(mode.title, fontSize = 12.sp) }
                    )
                }
            }
            Spacer(Modifier.height(6.dp))
            Text(inputState.selectedMode.subtitle, fontSize = 12.sp, color = Color(0xFF94A3B8))
            Spacer(Modifier.height(6.dp))
            Text(
                text = "状态: ${inputState.statusText}",
                fontSize = 13.sp,
                color = if (inputState.active) Color(0xFF4ADE80) else Color(0xFFCBD5E1)
            )
            Spacer(Modifier.height(8.dp))

            Text("鼠标灵敏度: ${"%.1f".format(prefs.mouseSensitivity)}x", fontSize = 12.sp)
            Slider(
                value = prefs.mouseSensitivity,
                onValueChange = {
                    hostManager.updatePreferences(prefs.copy(mouseSensitivity = it))
                    SecondaryDisplayService.updateMouseSensitivity(it)
                },
                valueRange = 0.3f..3.0f
            )

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(
                    onClick = { SecondaryDisplayService.refreshInputDevices() },
                    enabled = serviceState.serviceRunning
                ) { Text("刷新外设列表") }

                if (inputState.active) {
                    Button(
                        onClick = { SecondaryDisplayService.stopInputGrab() },
                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFEF4444))
                    ) { Text("紧急释放独占") }
                }
            }

            if (inputState.selectedMode == InputMode.SHIZUKU_EVDEV || inputState.selectedMode == InputMode.ROOT_EVDEV) {
                Spacer(Modifier.height(10.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(Modifier.weight(1f)) {
                        Text("蓝牙切回自动重新独占", fontSize = 13.sp, fontWeight = FontWeight.Medium)
                        Text(
                            if (inputState.autoRegrabPausedByUser) {
                                "当前已手动释放；再次点「启动独占」后恢复自动重连"
                            } else {
                                "双模键鼠从办公电脑切回手机蓝牙时自动重新 EVIOCGRAB，免碰手机"
                            },
                            fontSize = 11.sp,
                            color = Color(0xFF94A3B8)
                        )
                    }
                    Switch(
                        checked = inputState.autoRegrabEnabled,
                        onCheckedChange = { SecondaryDisplayService.setAutoRegrabEnabled(it) }
                    )
                }

                if (inputState.rememberedEvdevSignatures.isNotEmpty()) {
                    Spacer(Modifier.height(6.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "已记住设备: ${inputState.rememberedEvdevSignatures.joinToString(", ") { it.substringBefore('|') }}",
                            fontSize = 11.sp,
                            color = Color(0xFF38BDF8),
                            modifier = Modifier.weight(1f)
                        )
                        TextButton(onClick = { SecondaryDisplayService.clearRememberedDevices() }) {
                            Text("清除记忆", fontSize = 11.sp, color = Color(0xFFF87171))
                        }
                    }
                }
            }
        }

        SectionCard(title = "外设列表") {
            when (inputState.selectedMode) {
                InputMode.USB_HID -> {
                    Text(
                        text = "已内置通用 USB HID Report Descriptor 解析器，兼容罗技/雷蛇/雷柏/Keychron 等各品牌 2.4G 接收器与有线键鼠（免 Root）。",
                        fontSize = 12.sp,
                        color = Color(0xFF94A3B8)
                    )
                    Spacer(Modifier.height(8.dp))
                    if (inputState.usbDevices.isEmpty()) {
                        Text("未发现 USB HID 设备，请将 2.4G 接收器/切换器插到扩展坞后刷新。", fontSize = 12.sp, color = Color(0xFFFBBF24))
                    } else {
                        inputState.usbDevices.forEach { dev ->
                            val grabbed = dev.id in inputState.grabbedDeviceIds && inputState.active
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 4.dp)
                                    .background(Color(0xFF1E293B), RoundedCornerShape(10.dp))
                                    .padding(10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Column(Modifier.weight(1f)) {
                                    Text(dev.name, fontWeight = FontWeight.Medium, fontSize = 14.sp)
                                    Text(dev.details, fontSize = 11.sp, color = Color(0xFF94A3B8))
                                }
                                Spacer(Modifier.width(8.dp))
                                Button(onClick = {
                                    if (grabbed) SecondaryDisplayService.stopInputGrab()
                                    else SecondaryDisplayService.startUsbGrab(dev.id)
                                }) { Text(if (grabbed) "释放" else "独占") }
                            }
                        }
                    }
                }

                InputMode.SHIZUKU_EVDEV, InputMode.ROOT_EVDEV -> {
                    val isShizukuMode = inputState.selectedMode == InputMode.SHIZUKU_EVDEV
                    val backendReady = if (isShizukuMode) inputState.shizukuReady else inputState.rootAvailable
                    if (!backendReady) {
                        Text(
                            text = if (isShizukuMode) {
                                "Shizuku 服务尚未就绪。请先在「诊断适配」页完成 Shizuku 授权，即可免 Root 尝试独占蓝牙鼠标。"
                            } else {
                                "未检测到 Root (su) 权限。授予 Root 权限后即可用纯蓝牙鼠标实现与 USB 相同的零跑屏真双焦点。"
                            },
                            fontSize = 12.sp,
                            color = Color(0xFFFBBF24)
                        )
                    } else if (inputState.evdevDevices.isEmpty()) {
                        Text(
                            text = if (isShizukuMode) {
                                "未扫描到蓝牙/USB 键鼠节点。请先连接蓝牙鼠标后点「刷新外设列表」（部分新系统若限制 Shell 访问 /dev/input，可切到 Root 模式或查看诊断日志）。"
                            } else {
                                "未发现蓝牙/USB 键鼠节点，请连接蓝牙键鼠后刷新。"
                            },
                            fontSize = 12.sp,
                            color = Color(0xFF94A3B8)
                        )
                    } else {
                        val modeLabel = if (isShizukuMode) "Shizuku (免Root)" else "Root"
                        Text(
                            text = "已通过 $modeLabel 扫描到以下键鼠节点，可多选蓝牙鼠标 + 键盘同时独占（支持高精度滚轮，启动后自动记住用于蓝牙重连；Ctrl+Alt+Esc 随时释放）：",
                            fontSize = 12.sp,
                            color = Color(0xFF94A3B8)
                        )
                        Spacer(Modifier.height(6.dp))
                        inputState.evdevDevices.forEach { dev ->
                            val isGrabbedNow = dev.id in inputState.grabbedDeviceIds && inputState.active
                            val isRemembered = dev.signature in inputState.rememberedEvdevSignatures
                            val checked = dev.id in selectedEvdevPaths || isGrabbedNow
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 3.dp)
                                    .background(
                                        if (isGrabbedNow) Color(0xFF064E3B) else Color(0xFF1E293B),
                                        RoundedCornerShape(10.dp)
                                    )
                                    .clickable {
                                        selectedEvdevPaths = if (dev.id in selectedEvdevPaths) {
                                            selectedEvdevPaths - dev.id
                                        } else {
                                            selectedEvdevPaths + dev.id
                                        }
                                    }
                                    .padding(horizontal = 8.dp, vertical = 6.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Checkbox(
                                    checked = checked,
                                    onCheckedChange = {
                                        selectedEvdevPaths = if (it) selectedEvdevPaths + dev.id else selectedEvdevPaths - dev.id
                                    }
                                )
                                Column(Modifier.weight(1f)) {
                                    Text(
                                        text = dev.name + when {
                                            isGrabbedNow -> " [独占中]"
                                            isRemembered -> " [已记忆]"
                                            else -> ""
                                        },
                                        fontWeight = FontWeight.Medium,
                                        fontSize = 14.sp
                                    )
                                    Text(dev.details, fontSize = 11.sp, color = Color(0xFF94A3B8))
                                }
                            }
                        }
                        Spacer(Modifier.height(8.dp))
                        Button(
                            onClick = {
                                SecondaryDisplayService.startEvdevGrab(
                                    selectedEvdevPaths.toList(),
                                    inputState.selectedMode
                                )
                            },
                            enabled = selectedEvdevPaths.isNotEmpty()
                        ) { Text("启动 $modeLabel EVIOCGRAB 独占 (${selectedEvdevPaths.size} 设备)") }
                    }
                }

                InputMode.POINTER_CAPTURE -> {
                    Text(
                        text = "在「大屏控制」页点击「OLED 黑屏 + 锁蓝牙鼠标」即可在免 Root 环境下锁死蓝牙鼠标不跑回手机屏。",
                        fontSize = 12.sp,
                        color = Color(0xFF94A3B8)
                    )
                }
            }
        }

        // Logitech MX Master 3S Easy-Switch Hardware KVM Shortcut Card
        SectionCard(title = "罗技 Easy-Switch 快捷键切设备 (免翻鼠标)") {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(Modifier.weight(1f)) {
                    Text("按鼠标功能键直接切回电脑通道", fontSize = 13.sp, fontWeight = FontWeight.Medium)
                    Text(
                        "独占期间拦截所选按键（不误触远程桌面），通过 Shizuku 蓝牙 HID++ 0.2s 极速跳到目标通道",
                        fontSize = 11.sp,
                        color = Color(0xFF94A3B8)
                    )
                }
                Switch(
                    checked = inputState.logiEasySwitchEnabled,
                    onCheckedChange = { enabled ->
                        if (enabled) ensureBtConnectPerm()
                        SecondaryDisplayService.setLogiEasySwitchEnabled(enabled)
                    }
                )
            }

            Spacer(Modifier.height(8.dp))
            Text("触发按键", fontSize = 12.sp, color = Color(0xFF94A3B8))
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                LogiEasySwitchTrigger.entries.forEach { trig ->
                    FilterChip(
                        selected = inputState.logiEasySwitchTrigger == trig,
                        onClick = { SecondaryDisplayService.setLogiEasySwitchTrigger(trig) },
                        label = { Text(trig.label, fontSize = 11.sp) }
                    )
                }
            }

            Spacer(Modifier.height(6.dp))
            Text("按下后切换到目标通道（例如公司电脑在通道 1）", fontSize = 12.sp, color = Color(0xFF94A3B8))
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                listOf(0, 1, 2).forEach { hostIdx ->
                    FilterChip(
                        selected = inputState.logiEasySwitchTargetHost == hostIdx,
                        onClick = { SecondaryDisplayService.setLogiEasySwitchTargetHost(hostIdx) },
                        label = { Text("通道 ${hostIdx + 1}", fontSize = 11.sp) }
                    )
                }
            }

            Spacer(Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(
                    onClick = {
                        ensureBtConnectPerm()
                        SecondaryDisplayService.triggerLogiEasySwitchNow(inputState.logiEasySwitchTargetHost)
                    },
                    enabled = inputState.shizukuReady
                ) { Text("立即切至通道 ${inputState.logiEasySwitchTargetHost + 1}") }
            }

            if (inputState.logiEasySwitchLastStatus.isNotBlank()) {
                Spacer(Modifier.height(6.dp))
                Text(
                    text = inputState.logiEasySwitchLastStatus,
                    fontSize = 11.sp,
                    fontFamily = FontFamily.Monospace,
                    color = Color(0xFF38BDF8)
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun DiagnosticsTab(
    hostManager: SunshineHostManager,
    onRequestOverlayPermission: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val serviceState by SecondaryDisplayService.serviceState.collectAsState()
    val inputState by SecondaryDisplayService.inputState.collectAsState()
    val powerState by InternalDisplayPowerController.state.collectAsState()
    val updateState by AppUpdateManager.state.collectAsState()
    val prefs by hostManager.preferences.collectAsState()
    val logs by DiagLogger.logs.collectAsState()
    val oemProfile = remember { OemCompatibilityProfile.detect() }
    val hasOverlayPerm = Settings.canDrawOverlays(context)

    var logiProbeRunning by remember { mutableStateOf(false) }
    var logiProbeOutput by remember { mutableStateOf("") }
    var pendingLogiTargetHost by remember { mutableStateOf<Int?>(null) }

    fun launchLogiProbe(targetHostIndex: Int) {
        if (logiProbeRunning) return
        logiProbeRunning = true
        logiProbeOutput = if (targetHostIndex in 0..2) {
            "正在探测并尝试切换到通道 ${targetHostIndex + 1}（App GATT + Shizuku 特权 GATT）..."
        } else {
            "正在只读探测 MX Master 3S BLE HID++ 通道（App GATT + Shizuku 特权 GATT + hidraw）..."
        }
        scope.launch {
            val out = InternalDisplayPowerController.probeOrSwitchLogitechMouse(context, targetHostIndex)
            logiProbeOutput = out
            logiProbeRunning = false
        }
    }

    val btConnectPermLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        DiagLogger.i("LogiHidpp", "BLUETOOTH_CONNECT permission granted=$granted")
        val target = pendingLogiTargetHost
        pendingLogiTargetHost = null
        if (target != null) {
            launchLogiProbe(target)
        }
    }

    fun triggerLogiAction(targetHostIndex: Int) {
        val needsBtPerm = Build.VERSION.SDK_INT >= 31 &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED
        if (needsBtPerm) {
            pendingLogiTargetHost = targetHostIndex
            btConnectPermLauncher.launch(Manifest.permission.BLUETOOTH_CONNECT)
        } else {
            launchLogiProbe(targetHostIndex)
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        Text("诊断与多品牌机型适配", fontSize = 20.sp, fontWeight = FontWeight.Bold)

        // In-App GitHub Updater + Shizuku Password-Free Silent Installer Card
        SectionCard(title = "应用更新 (Shizuku 免密码静默升级)") {
            val buildLabel = if (BuildConfig.DEBUG) "Debug 调试签名" else "正式 Release 签名"
            Text(
                text = "当前版本: v${BuildConfig.VERSION_NAME} ($buildLabel) · 仓库: dtdzsf/extdesk-remote",
                fontSize = 12.sp,
                fontFamily = FontFamily.Monospace,
                color = Color(0xFF94A3B8)
            )
            Spacer(Modifier.height(6.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(Modifier.weight(1f)) {
                    Text("下载使用 GitHub 国内加速镜像", fontSize = 12.sp)
                    Text("直连下载慢或超时时开启", fontSize = 11.sp, color = Color(0xFF64748B))
                }
                Switch(
                    checked = updateState.useMirrorProxy,
                    onCheckedChange = { AppUpdateManager.setUseMirrorProxy(it) }
                )
            }
            Spacer(Modifier.height(6.dp))
            if (updateState.message.isNotBlank()) {
                Text(
                    text = updateState.message,
                    fontSize = 12.sp,
                    color = when (updateState.stage) {
                        UpdateStage.ERROR -> Color(0xFFF87171)
                        UpdateStage.AVAILABLE, UpdateStage.SUCCESS -> Color(0xFF4ADE80)
                        else -> Color(0xFF38BDF8)
                    }
                )
                Spacer(Modifier.height(6.dp))
            }
            if (updateState.stage == UpdateStage.DOWNLOADING) {
                LinearProgressIndicator(
                    progress = { updateState.downloadProgress },
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(Modifier.height(8.dp))
            }
            val busy = updateState.stage == UpdateStage.CHECKING ||
                updateState.stage == UpdateStage.DOWNLOADING ||
                updateState.stage == UpdateStage.INSTALLING
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Button(
                    onClick = { scope.launch { AppUpdateManager.checkForUpdate() } },
                    enabled = !busy
                ) { Text(if (updateState.stage == UpdateStage.CHECKING) "检查中..." else "检查 GitHub 新版本") }

                updateState.release?.let { rel ->
                    val isNewer = AppUpdateManager.compareVersions(rel.tagName, BuildConfig.VERSION_NAME) > 0
                    if (isNewer || updateState.stage == UpdateStage.UP_TO_DATE) {
                        Button(
                            onClick = {
                                scope.launch {
                                    AppUpdateManager.downloadAndInstall(
                                        context = context,
                                        release = rel,
                                        preferShizukuSilent = true
                                    )
                                }
                            },
                            enabled = !busy,
                            colors = ButtonDefaults.buttonColors(
                                containerColor = if (isNewer) Color(0xFF10B981) else Color(0xFF334155)
                            )
                        ) {
                            Text(
                                if (powerState.shizukuServiceBound) {
                                    if (isNewer) "Shizuku 免密码静默更新 ${rel.tagName}" else "重装 ${rel.tagName} (静默)"
                                } else {
                                    "下载并安装 ${rel.tagName}"
                                }
                            )
                        }
                    }
                }

                updateState.downloadedFile?.takeIf { it.exists() }?.let { file ->
                    OutlinedButton(
                        onClick = { AppUpdateManager.launchSystemInstaller(context, file) },
                        enabled = !busy
                    ) { Text("系统安装器") }
                }
            }
            updateState.release?.notes?.takeIf { it.isNotBlank() }?.let { notes ->
                Spacer(Modifier.height(8.dp))
                Text(
                    text = notes.lines().take(6).joinToString("\n"),
                    fontSize = 11.sp,
                    color = Color(0xFFCBD5E1)
                )
            }
        }

        // Permissions Card
        SectionCard(title = "权限与底层状态") {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                StatusBadge("悬浮窗", hasOverlayPerm)
                StatusBadge("Shizuku", powerState.shizukuServiceBound)
                StatusBadge("Root", inputState.rootAvailable)
                StatusBadge("外接屏", serviceState.externalDisplay != null)
            }
            Spacer(Modifier.height(10.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (!hasOverlayPerm) {
                    Button(onClick = onRequestOverlayPermission) { Text("授权悬浮窗") }
                }
                OutlinedButton(onClick = { InternalDisplayPowerController.requestShizukuPermission() }) {
                    Text(if (powerState.shizukuPermissionGranted) "刷新 Shizuku" else "授权 Shizuku")
                }
            }
            if (powerState.physicalDisplaySummary != "未检测") {
                Spacer(Modifier.height(6.dp))
                Text(
                    "物理屏: ${powerState.physicalDisplaySummary}",
                    fontSize = 11.sp,
                    fontFamily = FontFamily.Monospace,
                    color = Color(0xFF94A3B8)
                )
            }
        }

        // OEM Compatibility Advisor Card
        SectionCard(title = "机型 ROM 适配建议 (${oemProfile.family.displayName})") {
            Text(
                "${oemProfile.manufacturer} ${oemProfile.model} | Android ${oemProfile.androidVersion} (SDK ${oemProfile.sdkInt})",
                fontSize = 12.sp,
                fontFamily = FontFamily.Monospace,
                color = Color(0xFF38BDF8)
            )
            Spacer(Modifier.height(6.dp))
            oemProfile.recommendations.forEach { tip ->
                Text("• $tip", fontSize = 12.sp, color = Color(0xFFCBD5E1))
                Spacer(Modifier.height(4.dp))
            }
        }

        // Logitech MX Master 3S BLE HID++ Easy-Switch Feasibility Probe
        SectionCard(title = "罗技 MX Master 3S Easy-Switch 探测与试切 (实验)") {
            Text(
                "连接鼠标蓝牙后点「探测 HID++ 通道」：同时检测 App 直连罗技私有 GATT、Shizuku 特权 GATT (0x1812) 与 /dev/hidraw，验证不 Root 能否下发 0x1814 切通道指令。",
                fontSize = 12.sp,
                color = Color(0xFF94A3B8)
            )
            Spacer(Modifier.height(8.dp))
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Button(
                    onClick = { triggerLogiAction(-1) },
                    enabled = !logiProbeRunning
                ) { Text(if (logiProbeRunning) "探测中..." else "探测 HID++ 通道（只读）") }

                OutlinedButton(
                    onClick = { triggerLogiAction(0) },
                    enabled = !logiProbeRunning
                ) { Text("试切通道 1") }

                OutlinedButton(
                    onClick = { triggerLogiAction(1) },
                    enabled = !logiProbeRunning
                ) { Text("试切通道 2") }

                OutlinedButton(
                    onClick = { triggerLogiAction(2) },
                    enabled = !logiProbeRunning
                ) { Text("试切通道 3") }
            }
            if (logiProbeOutput.isNotBlank()) {
                Spacer(Modifier.height(8.dp))
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(Color(0xFF020617), RoundedCornerShape(8.dp))
                        .border(1.dp, Color(0xFF1E293B), RoundedCornerShape(8.dp))
                        .padding(10.dp)
                ) {
                    Text(
                        text = logiProbeOutput,
                        fontSize = 10.sp,
                        lineHeight = 14.sp,
                        fontFamily = FontFamily.Monospace,
                        color = Color(0xFF38BDF8)
                    )
                }
            }
        }

        // Offline Hardware Test Canvas Card
        SectionCard(title = "无主机离线硬件自检 (HDMI + 键鼠 + 息屏)") {
            Text(
                "无需连接家里电脑，直接在外接显示器输出 60/120fps 测试画布和虚拟光标，用于验证线材分辨率、切微信后台保活与键鼠独占。",
                fontSize = 12.sp,
                color = Color(0xFF94A3B8)
            )
            Spacer(Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    onClick = { SecondaryDisplayService.startDiagnosticCanvas(context, prefs.windowStrategy) },
                    enabled = hasOverlayPerm
                ) { Text("启动外接屏自检画布") }
                if (serviceState.contentMode == ExternalContentMode.DIAGNOSTIC_CANVAS) {
                    OutlinedButton(onClick = { SecondaryDisplayService.stopRemoteStream() }) {
                        Text("关闭画布")
                    }
                }
            }
        }

        // Logs & Copy Report
        SectionCard(title = "诊断日志 (GitHub Issue 反馈)") {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = {
                    val header = buildString {
                        appendLine("Version: ${BuildConfig.VERSION_NAME}")
                        appendLine("OEM: ${oemProfile.family.displayName}")
                        appendLine("OverlayPerm: $hasOverlayPerm | WindowStrategy: ${prefs.windowStrategy}")
                        appendLine("Shizuku: avail=${powerState.shizukuAvailable}, bound=${powerState.shizukuServiceBound}")
                        appendLine("PhysicalDisplays: ${powerState.physicalDisplaySummary}")
                        appendLine("HwcCoupling: ${powerState.colorOsCouplingDetected} | Root: ${inputState.rootAvailable}")
                        appendLine("ExternalDisplay: ${serviceState.externalDisplay}")
                    }
                    val report = DiagLogger.exportReport(header)
                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    cm.setPrimaryClip(ClipData.newPlainText("ExtDesk Diagnostic Report", report))
                    Toast.makeText(context, "已复制完整诊断报告到剪贴板", Toast.LENGTH_SHORT).show()
                }) { Text("复制诊断报告") }

                OutlinedButton(onClick = { DiagLogger.clear() }) { Text("清空") }
            }
            Spacer(Modifier.height(8.dp))
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(Color(0xFF020617), RoundedCornerShape(8.dp))
                    .border(1.dp, Color(0xFF1E293B), RoundedCornerShape(8.dp))
                    .padding(10.dp)
            ) {
                val recent = logs.takeLast(30)
                Text(
                    text = if (recent.isEmpty()) "暂无日志" else recent.joinToString("\n") { it.format() },
                    fontSize = 11.sp,
                    lineHeight = 15.sp,
                    fontFamily = FontFamily.Monospace,
                    color = Color(0xFFCBD5E1)
                )
            }
        }
    }
}

@Composable
private fun SectionCard(title: String, content: @Composable () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(Color(0xFF111827), RoundedCornerShape(14.dp))
            .border(1.dp, Color(0xFF1F2937), RoundedCornerShape(14.dp))
            .padding(14.dp)
    ) {
        Text(
            text = title,
            fontSize = 15.sp,
            fontWeight = FontWeight.SemiBold,
            color = Color(0xFF38BDF8)
        )
        Spacer(Modifier.height(10.dp))
        content()
    }
}

@Composable
private fun TrafficMetricTile(
    modifier: Modifier = Modifier,
    label: String,
    value: String,
    sub: String,
    accent: Color
) {
    Column(
        modifier = modifier
            .background(Color(0xFF0F172A), RoundedCornerShape(10.dp))
            .border(1.dp, Color(0xFF1E293B), RoundedCornerShape(10.dp))
            .padding(10.dp)
    ) {
        Text(label, fontSize = 11.sp, color = Color(0xFF94A3B8))
        Spacer(Modifier.height(3.dp))
        Text(
            text = value,
            fontSize = 14.sp,
            fontWeight = FontWeight.Bold,
            fontFamily = FontFamily.Monospace,
            color = accent
        )
        Text(sub, fontSize = 10.sp, color = Color(0xFF64748B))
    }
}

@Composable
private fun StatusBadge(label: String, ok: Boolean) {
    val bg = if (ok) Color(0xFF064E3B) else Color(0xFF3F1D2B)
    val fg = if (ok) Color(0xFF6EE7B7) else Color(0xFFFCA5A5)
    Box(
        modifier = Modifier
            .background(bg, RoundedCornerShape(8.dp))
            .padding(horizontal = 10.dp, vertical = 5.dp)
    ) {
        Text(
            text = "$label: ${if (ok) "OK" else "未就绪"}",
            fontSize = 12.sp,
            color = fg,
            fontWeight = FontWeight.Medium
        )
    }
}

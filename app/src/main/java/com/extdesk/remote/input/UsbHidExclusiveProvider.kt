package com.extdesk.remote.input

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.os.Build
import com.extdesk.remote.diag.DiagLogger
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Route 1 (Zero-Root): Exclusively claims USB HID interfaces (e.g. 2.4G wireless receiver
 * or wired mouse/keyboard plugged into the Type-C HDMI Hub) via claimInterface(intf, true).
 *
 * This detaches the Linux kernel usbhid driver so Android InputFlinger never sees the
 * mouse/keyboard — giving true dual-focus isolation while the user uses the phone screen.
 */
class UsbHidExclusiveProvider(
    private val context: Context,
    private val onEvent: (RemoteInputEvent) -> Unit,
    private val onStatusChanged: (Boolean, String) -> Unit
) {
    companion object {
        private const val TAG = "UsbHid"
        private const val ACTION_USB_PERMISSION = "com.extdesk.remote.USB_HID_PERMISSION"
    }

    private val usbManager = context.getSystemService(Context.USB_SERVICE) as UsbManager
    private val running = AtomicBoolean(false)
    private var connection: UsbDeviceConnection? = null
    private val claimedInterfaces = mutableListOf<UsbInterface>()
    private val workerThreads = mutableListOf<Thread>()
    private var pendingDevice: UsbDevice? = null

    private val permissionReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            if (intent?.action != ACTION_USB_PERMISSION) return
            val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
            val device = if (Build.VERSION.SDK_INT >= 33) {
                intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)
            } ?: pendingDevice

            if (granted && device != null) {
                DiagLogger.i(TAG, "USB permission granted for ${device.deviceName}")
                openAndClaim(device)
            } else {
                DiagLogger.w(TAG, "USB permission denied for ${device?.deviceName}")
                onStatusChanged(false, "USB 权限被拒绝")
            }
        }
    }

    private var receiverRegistered = false

    fun listHidDevices(): List<InputDeviceCandidate> {
        val result = mutableListOf<InputDeviceCandidate>()
        for (device in usbManager.deviceList.values) {
            val hidInterfaces = findHidInterfaces(device)
            if (hidInterfaces.isEmpty()) continue
            val roles = hidInterfaces.map { iface ->
                when (iface.interfaceProtocol) {
                    1 -> "Keyboard"
                    2 -> "Mouse"
                    else -> "HID(${iface.interfaceProtocol})"
                }
            }.distinct().joinToString("+")

            val label = listOfNotNull(device.manufacturerName, device.productName)
                .joinToString(" ")
                .ifBlank { "USB HID ${device.vendorId.toString(16)}:${device.productId.toString(16)}" }

            result.add(
                InputDeviceCandidate(
                    id = device.deviceName,
                    name = label,
                    transport = "USB",
                    details = "${device.deviceName} | VID:PID=${"%04x:%04x".format(device.vendorId, device.productId)} | $roles",
                    mode = InputMode.USB_HID
                )
            )
        }
        return result
    }

    fun start(deviceName: String) {
        stop()
        val device = usbManager.deviceList.values.firstOrNull { it.deviceName == deviceName }
        if (device == null) {
            DiagLogger.w(TAG, "USB device not found: $deviceName")
            onStatusChanged(false, "未找到 USB 设备")
            return
        }

        ensureReceiverRegistered()
        if (usbManager.hasPermission(device)) {
            openAndClaim(device)
        } else {
            pendingDevice = device
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
            val permIntent = Intent(ACTION_USB_PERMISSION).apply {
                setPackage(context.packageName)
            }
            val pi = PendingIntent.getBroadcast(context, 0, permIntent, flags)
            DiagLogger.i(TAG, "Requesting USB permission for ${device.deviceName}...")
            usbManager.requestPermission(device, pi)
        }
    }

    fun stop() {
        running.set(false)
        workerThreads.forEach { it.interrupt() }
        workerThreads.clear()
        val conn = connection
        if (conn != null) {
            claimedInterfaces.forEach { intf ->
                try {
                    conn.releaseInterface(intf)
                } catch (_: Throwable) {
                }
            }
            try {
                conn.close()
            } catch (_: Throwable) {
            }
        }
        claimedInterfaces.clear()
        connection = null
        onStatusChanged(false, "USB HID 已释放")
    }

    fun destroy() {
        stop()
        if (receiverRegistered) {
            try {
                context.unregisterReceiver(permissionReceiver)
            } catch (_: Throwable) {
            }
            receiverRegistered = false
        }
    }

    private fun ensureReceiverRegistered() {
        if (receiverRegistered) return
        val filter = IntentFilter(ACTION_USB_PERMISSION)
        if (Build.VERSION.SDK_INT >= 33) {
            context.registerReceiver(permissionReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            context.registerReceiver(permissionReceiver, filter)
        }
        receiverRegistered = true
    }

    private fun findHidInterfaces(device: UsbDevice): List<UsbInterface> {
        val list = mutableListOf<UsbInterface>()
        for (i in 0 until device.interfaceCount) {
            val intf = device.getInterface(i)
            if (intf.interfaceClass == UsbConstants.USB_CLASS_HID) {
                list.add(intf)
            }
        }
        return list
    }

    private fun openAndClaim(device: UsbDevice) {
        val hidInterfaces = findHidInterfaces(device)
        if (hidInterfaces.isEmpty()) {
            onStatusChanged(false, "设备无 HID 接口")
            return
        }

        val conn = usbManager.openDevice(device)
        if (conn == null) {
            DiagLogger.e(TAG, "openDevice failed for ${device.deviceName}")
            onStatusChanged(false, "无法打开 USB 设备")
            return
        }

        connection = conn
        claimedInterfaces.clear()
        running.set(true)

        var startedWorkers = 0
        for (intf in hidInterfaces) {
            val endpoint = findInterruptInEndpoint(intf) ?: continue
            // force = true detaches Linux usbhid kernel driver -> Android cursor disappears completely!
            val claimed = conn.claimInterface(intf, true)
            if (!claimed) {
                DiagLogger.w(TAG, "claimInterface failed on iface #${intf.id} proto=${intf.interfaceProtocol}")
                continue
            }
            claimedInterfaces.add(intf)
            DiagLogger.i(
                TAG,
                "EXCLUSIVELY CLAIMED USB HID iface #${intf.id} (proto=${intf.interfaceProtocol}, maxPacket=${endpoint.maxPacketSize})"
            )

            // Best-effort SET_PROTOCOL(Boot=0) for standard boot mouse/keyboard interfaces
            if (intf.interfaceSubclass == 1 && (intf.interfaceProtocol == 1 || intf.interfaceProtocol == 2)) {
                val res = conn.controlTransfer(0x21, 0x0B, 0, intf.id, null, 0, 200)
                DiagLogger.i(TAG, "SET_PROTOCOL(Boot) on iface #${intf.id} -> $res")
            }

            val worker = Thread({
                readLoop(conn, intf, endpoint)
            }, "UsbHidReader-${intf.id}")
            worker.start()
            workerThreads.add(worker)
            startedWorkers++
        }

        if (startedWorkers == 0) {
            DiagLogger.e(TAG, "No HID interrupt endpoints could be claimed on ${device.deviceName}")
            stop()
            onStatusChanged(false, "未能独占任何 HID 接口")
        } else {
            val name = device.productName ?: device.deviceName
            onStatusChanged(true, "USB HID 独占中: $name ($startedWorkers 接口)")
        }
    }

    private fun findInterruptInEndpoint(intf: UsbInterface): UsbEndpoint? {
        for (i in 0 until intf.endpointCount) {
            val ep = intf.getEndpoint(i)
            if (ep.direction == UsbConstants.USB_DIR_IN &&
                ep.type == UsbConstants.USB_ENDPOINT_XFER_INT
            ) {
                return ep
            }
        }
        return null
    }

    private fun readLoop(conn: UsbDeviceConnection, intf: UsbInterface, ep: UsbEndpoint) {
        val packetSize = ep.maxPacketSize.coerceIn(8, 64)
        val buf = ByteArray(packetSize)
        val parsedMouseLayouts = if (intf.interfaceProtocol != 1) {
            HidReportDescriptorParser.fetchMouseLayouts(conn, intf.id)
        } else {
            emptyMap()
        }
        var prevButtons = 0
        val prevKeys = HashSet<Int>()
        var prevModifiers = 0
        var loggedSample = false

        while (running.get()) {
            val len = conn.bulkTransfer(ep, buf, buf.size, 150)
            if (len <= 0) continue

            if (!loggedSample) {
                val hex = buf.take(len).joinToString(" ") { "%02X".format(it) }
                DiagLogger.i(TAG, "First HID report iface #${intf.id} proto=${intf.interfaceProtocol} len=$len: [$hex]")
                loggedSample = true
            }

            when (intf.interfaceProtocol) {
                1 -> { // HID Boot Keyboard (8 bytes: [mod, reserved, k1..k6])
                    if (len >= 8) {
                        val mod = buf[0].toInt() and 0xFF
                        prevModifiers = dispatchModifierDiff(prevModifiers, mod)
                        val currentKeys = HashSet<Int>()
                        for (i in 2 until 8) {
                            val usage = buf[i].toInt() and 0xFF
                            if (usage != 0 && usage != 1) currentKeys.add(usage)
                        }
                        for (k in currentKeys) {
                            if (k !in prevKeys) {
                                onEvent(RemoteInputEvent.KeyEvent(k, true, mod, "HID_0x${k.toString(16)}", "USB-KB"))
                            }
                        }
                        for (k in prevKeys) {
                            if (k !in currentKeys) {
                                onEvent(RemoteInputEvent.KeyEvent(k, false, mod, "HID_0x${k.toString(16)}", "USB-KB"))
                            }
                        }
                        prevKeys.clear()
                        prevKeys.addAll(currentKeys)
                    }
                }
                else -> { // Mouse: prefer real HID Report Descriptor layout, fall back to heuristic parser
                    val descPacket = HidReportDescriptorParser.decodeWithLayout(buf, len, parsedMouseLayouts)
                    val buttons: Int
                    val dx: Int
                    val dy: Int
                    val wheel: Int
                    val hWheel: Int
                    if (descPacket != null) {
                        buttons = descPacket.buttons
                        dx = descPacket.dx
                        dy = descPacket.dy
                        wheel = descPacket.vWheel
                        hWheel = descPacket.hWheel
                    } else {
                        val fallback = parseMouseReport(buf, len) ?: continue
                        buttons = fallback.buttons
                        dx = fallback.dx
                        dy = fallback.dy
                        wheel = fallback.wheel
                        hWheel = 0
                    }

                    val changed = buttons xor prevButtons
                    if (changed != 0) {
                        for (bit in 0..4) {
                            val mask = 1 shl bit
                            if ((changed and mask) != 0) {
                                val btnId = when (bit) {
                                    0 -> RemoteInputEvent.BUTTON_LEFT
                                    1 -> RemoteInputEvent.BUTTON_RIGHT
                                    2 -> RemoteInputEvent.BUTTON_MIDDLE
                                    3 -> RemoteInputEvent.BUTTON_SIDE_1
                                    else -> RemoteInputEvent.BUTTON_SIDE_2
                                }
                                onEvent(RemoteInputEvent.MouseButton(btnId, (buttons and mask) != 0, "USB-M"))
                            }
                        }
                        prevButtons = buttons
                    }

                    if (dx != 0 || dy != 0) {
                        onEvent(RemoteInputEvent.MouseMove(dx, dy, "USB-M"))
                    }
                    if (wheel != 0 || hWheel != 0) {
                        onEvent(RemoteInputEvent.MouseScroll(wheel, hWheel, "USB-M"))
                    }
                }
            }
        }
    }

    private fun dispatchModifierDiff(prev: Int, curr: Int): Int {
        val diff = prev xor curr
        if (diff == 0) return curr
        val labels = arrayOf("L-Ctrl", "L-Shift", "L-Alt", "L-Meta", "R-Ctrl", "R-Shift", "R-Alt", "R-Meta")
        for (bit in 0..7) {
            val mask = 1 shl bit
            if ((diff and mask) != 0) {
                onEvent(
                    RemoteInputEvent.KeyEvent(
                        code = 0xE0 + bit,
                        pressed = (curr and mask) != 0,
                        modifiers = curr,
                        label = labels[bit],
                        source = "USB-KB"
                    )
                )
            }
        }
        return curr
    }

    private data class ParsedMouse(val buttons: Int, val dx: Int, val dy: Int, val wheel: Int)

    /**
     * Heuristic parser for standard HID Boot Mouse (3-4 bytes) and common 2.4G wireless
     * mouse reports (5-8 bytes with optional Report ID or 16-bit LE signed deltas).
     */
    private fun parseMouseReport(buf: ByteArray, len: Int): ParsedMouse? {
        if (len < 3) return null
        return when (len) {
            3 -> ParsedMouse(buf[0].toInt() and 0x1F, buf[1].toInt(), buf[2].toInt(), 0)
            4 -> ParsedMouse(buf[0].toInt() and 0x1F, buf[1].toInt(), buf[2].toInt(), buf[3].toInt())
            5 -> {
                // Often [reportId, buttons, dx8, dy8, wheel8]
                ParsedMouse(buf[1].toInt() and 0x1F, buf[2].toInt(), buf[3].toInt(), buf[4].toInt())
            }
            6, 7 -> {
                // Common gaming/2.4G format: [buttons, dx16_lo, dx16_hi, dy16_lo, dy16_hi, wheel]
                val dx = (buf[1].toInt() and 0xFF) or (buf[2].toInt() shl 8)
                val dy = (buf[3].toInt() and 0xFF) or (buf[4].toInt() shl 8)
                val wheel = buf[5].toInt()
                ParsedMouse(buf[0].toInt() and 0x1F, dx, dy, wheel)
            }
            else -> {
                // 8+ byte format with reportId: [reportId, buttons, dx16_lo, dx16_hi, dy16_lo, dy16_hi, wheel]
                val dx = (buf[2].toInt() and 0xFF) or (buf[3].toInt() shl 8)
                val dy = (buf[4].toInt() and 0xFF) or (buf[5].toInt() shl 8)
                val wheel = buf[6].toInt()
                ParsedMouse(buf[1].toInt() and 0x1F, dx, dy, wheel)
            }
        }
    }
}

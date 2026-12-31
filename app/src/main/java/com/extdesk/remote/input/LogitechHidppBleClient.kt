package com.extdesk.remote.input

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.os.Build
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Serialized Bluetooth LE GATT client for probing and executing Logitech HID++ 2.0
 * Easy-Switch (Feature 0x1814 CHANGE_HOST).
 *
 * Designed to run cleanly in BOTH:
 * - Path B: Standard App Context (probes Logitech vendor service 00010000-... without Shizuku)
 * - Path C: Shizuku UserService Context (com.android.shell, UID 2000 with BLUETOOTH_PRIVILEGED,
 *           which may unlock standard HOGP HID service 0x1812 / 0x2A4D!)
 */
object LogitechHidppBleClient {

    val UUID_LOGI_VENDOR_SERVICE: UUID = UUID.fromString("00010000-0000-1000-8000-011f2000046d")
    val UUID_LOGI_VENDOR_CHAR: UUID = UUID.fromString("00010001-0000-1000-8000-011f2000046d")

    val UUID_HID_SERVICE: UUID = UUID.fromString("00001812-0000-1000-8000-00805f9b34fb")
    val UUID_HID_REPORT_CHAR: UUID = UUID.fromString("00002a4d-0000-1000-8000-00805f9b34fb")
    val UUID_CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
    val UUID_REPORT_REF: UUID = UUID.fromString("00002908-0000-1000-8000-00805f9b34fb")

    private data class CandidateChannel(
        val label: String,
        val writeChar: BluetoothGattCharacteristic,
        val notifyChar: BluetoothGattCharacteristic?,
        val preferIncludeReportId: Boolean
    )

    private data class ReportCharMeta(
        val ch: BluetoothGattCharacteristic,
        val reportId: Int?,
        val reportType: Int? // 1=Input, 2=Output, 3=Feature
    )

    /**
     * Probes bonded Logitech BLE mouse (preferring MX Master) and optionally executes
     * Easy-Switch to [targetHostIndex] (0 = Ch1, 1 = Ch2, 2 = Ch3; pass -1 for read-only probe).
     *
     * Must be called from a background thread (blocks for up to ~8s during BLE GATT handshake).
     */
    @SuppressLint("MissingPermission")
    fun probeAndSwitch(
        context: Context,
        modeLabel: String,
        targetHostIndex: Int = -1
    ): String {
        val sb = StringBuilder()
        fun log(msg: String) {
            sb.appendLine("[$modeLabel] $msg")
        }

        val privPerm = try {
            context.checkSelfPermission("android.permission.BLUETOOTH_PRIVILEGED") == 0
        } catch (_: Throwable) {
            false
        }
        val connPerm = try {
            if (Build.VERSION.SDK_INT >= 31) {
                context.checkSelfPermission("android.permission.BLUETOOTH_CONNECT") == 0
            } else true
        } catch (_: Throwable) {
            false
        }
        log("pkg=${context.packageName} | BLUETOOTH_CONNECT=$connPerm | BLUETOOTH_PRIVILEGED=$privPerm")

        val bm = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        val adapter: BluetoothAdapter? = bm?.adapter ?: @Suppress("DEPRECATION") BluetoothAdapter.getDefaultAdapter()
        if (adapter == null || !adapter.isEnabled) {
            log("ERR: BluetoothAdapter unavailable or disabled")
            return sb.toString().trim()
        }

        val bonded = try {
            adapter.bondedDevices?.toList().orEmpty()
        } catch (se: SecurityException) {
            log("ERR: bondedDevices SecurityException: ${se.message}")
            return sb.toString().trim()
        } catch (t: Throwable) {
            log("ERR: bondedDevices failed: ${t.javaClass.simpleName}: ${t.message}")
            return sb.toString().trim()
        }

        val targetDevice = pickLogitechDevice(bonded)
        if (targetDevice == null) {
            val names = bonded.joinToString(", ") { runCatching { "${it.name}(${it.address})" }.getOrDefault("?") }
            log("WARN: No Logitech/Master mouse found in ${bonded.size} bonded devices: [$names]")
            return sb.toString().trim()
        }

        val devName = runCatching { targetDevice.name }.getOrDefault("Unknown")
        log("Target BLE device: $devName (${targetDevice.address}, type=${targetDevice.type})")

        val connectLatch = CountDownLatch(1)
        val servicesLatch = CountDownLatch(1)
        val connected = AtomicReference(false)
        val connectStatus = AtomicInteger(-1)
        val servicesStatus = AtomicInteger(-1)

        val opLatchRef = AtomicReference<CountDownLatch?>(null)
        val opStatusRef = AtomicInteger(-1)
        val opBytesRef = AtomicReference<ByteArray?>(null)
        val notifyQueue = LinkedBlockingQueue<Pair<UUID, ByteArray>>()

        val callback = object : BluetoothGattCallback() {
            override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
                connectStatus.set(status)
                if (newState == BluetoothProfile.STATE_CONNECTED) {
                    connected.set(true)
                    connectLatch.countDown()
                    try {
                        gatt.discoverServices()
                    } catch (t: Throwable) {
                        log("ERR: discoverServices threw ${t.javaClass.simpleName}: ${t.message}")
                        servicesLatch.countDown()
                    }
                } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                    connected.set(false)
                    connectLatch.countDown()
                    servicesLatch.countDown()
                    opLatchRef.get()?.countDown()
                }
            }

            override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
                servicesStatus.set(status)
                servicesLatch.countDown()
            }

            @Deprecated("Deprecated in API 33")
            override fun onDescriptorRead(
                gatt: BluetoothGatt,
                descriptor: BluetoothGattDescriptor,
                status: Int
            ) {
                if (Build.VERSION.SDK_INT < 33) {
                    opStatusRef.set(status)
                    @Suppress("DEPRECATION")
                    opBytesRef.set(descriptor.value?.clone())
                    opLatchRef.get()?.countDown()
                }
            }

            override fun onDescriptorRead(
                gatt: BluetoothGatt,
                descriptor: BluetoothGattDescriptor,
                status: Int,
                value: ByteArray
            ) {
                opStatusRef.set(status)
                opBytesRef.set(value.clone())
                opLatchRef.get()?.countDown()
            }

            override fun onDescriptorWrite(
                gatt: BluetoothGatt,
                descriptor: BluetoothGattDescriptor,
                status: Int
            ) {
                opStatusRef.set(status)
                opLatchRef.get()?.countDown()
            }

            override fun onCharacteristicWrite(
                gatt: BluetoothGatt,
                characteristic: BluetoothGattCharacteristic,
                status: Int
            ) {
                opStatusRef.set(status)
                opLatchRef.get()?.countDown()
            }

            @Deprecated("Deprecated in API 33")
            override fun onCharacteristicChanged(
                gatt: BluetoothGatt,
                characteristic: BluetoothGattCharacteristic
            ) {
                if (Build.VERSION.SDK_INT < 33) {
                    @Suppress("DEPRECATION")
                    val bytes = characteristic.value?.clone() ?: return
                    notifyQueue.offer(characteristic.uuid to bytes)
                }
            }

            override fun onCharacteristicChanged(
                gatt: BluetoothGatt,
                characteristic: BluetoothGattCharacteristic,
                value: ByteArray
            ) {
                notifyQueue.offer(characteristic.uuid to value.clone())
            }
        }

        val gatt = try {
            targetDevice.connectGatt(context, false, callback, BluetoothDevice.TRANSPORT_LE)
        } catch (t: Throwable) {
            log("ERR: connectGatt threw ${t.javaClass.simpleName}: ${t.message}")
            return sb.toString().trim()
        }

        if (gatt == null) {
            log("ERR: connectGatt returned null")
            return sb.toString().trim()
        }

        try {
            if (!connectLatch.await(4500, TimeUnit.MILLISECONDS) || !connected.get()) {
                log("ERR: GATT connect timeout/failed (status=${connectStatus.get()}, connected=${connected.get()})")
                return sb.toString().trim()
            }
            if (!servicesLatch.await(4500, TimeUnit.MILLISECONDS) || servicesStatus.get() != BluetoothGatt.GATT_SUCCESS) {
                log("ERR: discoverServices failed (status=${servicesStatus.get()})")
                return sb.toString().trim()
            }

            val services = gatt.services.orEmpty()
            log("Connected! Discovered ${services.size} GATT service(s): " +
                services.joinToString(", ") { shortUuid(it.uuid) })

            fun readDescSync(desc: BluetoothGattDescriptor): Pair<Int, ByteArray?> {
                val latch = CountDownLatch(1)
                opStatusRef.set(-999)
                opBytesRef.set(null)
                opLatchRef.set(latch)
                val started = try {
                    gatt.readDescriptor(desc)
                } catch (t: Throwable) {
                    log("  readDescriptor(${shortUuid(desc.uuid)}) threw ${t.javaClass.simpleName}: ${t.message}")
                    opLatchRef.set(null)
                    return -2 to null
                }
                if (!started) {
                    opLatchRef.set(null)
                    return -1 to null
                }
                latch.await(1200, TimeUnit.MILLISECONDS)
                opLatchRef.set(null)
                return opStatusRef.get() to opBytesRef.get()
            }

            fun writeDescSync(desc: BluetoothGattDescriptor, value: ByteArray): Int {
                val latch = CountDownLatch(1)
                opStatusRef.set(-999)
                opLatchRef.set(latch)
                val started = try {
                    if (Build.VERSION.SDK_INT >= 33) {
                        gatt.writeDescriptor(desc, value) == 0
                    } else {
                        @Suppress("DEPRECATION")
                        desc.value = value
                        @Suppress("DEPRECATION")
                        gatt.writeDescriptor(desc)
                    }
                } catch (t: Throwable) {
                    log("  writeDescriptor(${shortUuid(desc.uuid)}) threw ${t.javaClass.simpleName}: ${t.message}")
                    opLatchRef.set(null)
                    return -2
                }
                if (!started) {
                    opLatchRef.set(null)
                    return -1
                }
                latch.await(1500, TimeUnit.MILLISECONDS)
                opLatchRef.set(null)
                return opStatusRef.get()
            }

            fun writeCharSync(
                ch: BluetoothGattCharacteristic,
                payload: ByteArray,
                writeType: Int
            ): Int {
                val latch = CountDownLatch(1)
                opStatusRef.set(-999)
                opLatchRef.set(latch)
                val started = try {
                    if (Build.VERSION.SDK_INT >= 33) {
                        gatt.writeCharacteristic(ch, payload, writeType) == 0
                    } else {
                        @Suppress("DEPRECATION")
                        ch.writeType = writeType
                        @Suppress("DEPRECATION")
                        ch.value = payload
                        @Suppress("DEPRECATION")
                        gatt.writeCharacteristic(ch)
                    }
                } catch (t: Throwable) {
                    log("  writeCharacteristic(${shortUuid(ch.uuid)}) threw ${t.javaClass.simpleName}: ${t.message}")
                    opLatchRef.set(null)
                    return -2
                }
                if (!started) {
                    opLatchRef.set(null)
                    return -1
                }
                latch.await(1500, TimeUnit.MILLISECONDS)
                opLatchRef.set(null)
                return opStatusRef.get()
            }

            val candidates = mutableListOf<CandidateChannel>()

            // 1) Inspect Logitech Vendor Service (00010000-0000-1000-8000-011f2000046d)
            val vendorService = gatt.getService(UUID_LOGI_VENDOR_SERVICE)
            if (vendorService != null) {
                log("Found Logitech Vendor Service (${shortUuid(vendorService.uuid)}) with ${vendorService.characteristics.size} char(s):")
                for (c in vendorService.characteristics) {
                    log("  VendorChar ${shortUuid(c.uuid)} inst=${c.instanceId} props=0x${c.properties.toString(16)}")
                }
                val vChar = vendorService.getCharacteristic(UUID_LOGI_VENDOR_CHAR)
                    ?: vendorService.characteristics.firstOrNull {
                        (it.properties and (BluetoothGattCharacteristic.PROPERTY_WRITE or BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE)) != 0
                    }
                if (vChar != null) {
                    candidates += CandidateChannel(
                        label = "LogiVendor(00010001)",
                        writeChar = vChar,
                        notifyChar = vChar,
                        preferIncludeReportId = true
                    )
                }
            } else {
                log("Logitech Vendor Service 00010000-... not exposed")
            }

            // 2) Inspect Standard HOGP HID Service (0x1812 -> 0x2A4D Report chars)
            val hidService = gatt.getService(UUID_HID_SERVICE)
            if (hidService != null) {
                val reportChars = hidService.characteristics.filter { it.uuid == UUID_HID_REPORT_CHAR }
                log("Found HOGP HID Service (0x1812) with ${reportChars.size} Report(0x2A4D) char(s):")
                val metas = mutableListOf<ReportCharMeta>()
                for (rc in reportChars) {
                    val refDesc = rc.getDescriptor(UUID_REPORT_REF)
                    var repId: Int? = null
                    var repType: Int? = null
                    if (refDesc != null) {
                        val (st, bytes) = readDescSync(refDesc)
                        if (st == BluetoothGatt.GATT_SUCCESS && bytes != null && bytes.size >= 2) {
                            repId = bytes[0].toInt() and 0xFF
                            repType = bytes[1].toInt() and 0xFF
                        } else {
                            log("  0x2A4D inst=${rc.instanceId} props=0x${rc.properties.toString(16)} read(0x2908) status=$st")
                        }
                    }
                    metas += ReportCharMeta(rc, repId, repType)
                    if (repId != null) {
                        val typeStr = when (repType) {
                            1 -> "IN"
                            2 -> "OUT"
                            3 -> "FEAT"
                            else -> "T$repType"
                        }
                        log("  0x2A4D inst=${rc.instanceId} props=0x${rc.properties.toString(16)} ReportID=0x${"%02X".format(repId)} ($typeStr)")
                    }
                }

                // Prefer ReportID 0x11 (Long HID++), then 0x10 (Short HID++), then any writable 0x2A4D
                val longOut = metas.firstOrNull {
                    it.reportId == 0x11 && (it.reportType == 2 || (it.ch.properties and (BluetoothGattCharacteristic.PROPERTY_WRITE or BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE)) != 0)
                }?.ch
                val longIn = metas.firstOrNull {
                    it.reportId == 0x11 && (it.reportType == 1 || (it.ch.properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY) != 0)
                }?.ch

                if (longOut != null) {
                    candidates += CandidateChannel(
                        label = "HOGP-0x1812(Rep0x11)",
                        writeChar = longOut,
                        notifyChar = longIn ?: longOut,
                        preferIncludeReportId = false
                    )
                } else {
                    val anyWritable = metas.firstOrNull {
                        (it.ch.properties and (BluetoothGattCharacteristic.PROPERTY_WRITE or BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE)) != 0
                    }?.ch
                    val anyNotify = metas.lastOrNull {
                        (it.ch.properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY) != 0
                    }?.ch
                    if (anyWritable != null) {
                        candidates += CandidateChannel(
                            label = "HOGP-0x1812(Writable2A4D)",
                            writeChar = anyWritable,
                            notifyChar = anyNotify ?: anyWritable,
                            preferIncludeReportId = false
                        )
                    }
                }
            } else {
                log("HOGP HID Service 0x1812 not exposed by Bluetooth stack")
            }

            if (candidates.isEmpty()) {
                log("RESULT: No writable HID++ candidate GATT characteristic available in this mode.")
                return sb.toString().trim()
            }

            // 3) Probe each candidate with read-only IROOT::GetFeature(0x1814 CHANGE_HOST)
            for (cand in candidates) {
                log("--- Testing channel: ${cand.label} ---")
                val notifyChar = cand.notifyChar
                if (notifyChar != null) {
                    val setNotifOk = try {
                        gatt.setCharacteristicNotification(notifyChar, true)
                    } catch (t: Throwable) {
                        log("  setCharacteristicNotification threw ${t.javaClass.simpleName}: ${t.message}")
                        false
                    }
                    val cccd = notifyChar.getDescriptor(UUID_CCCD)
                    if (cccd != null) {
                        val cccdSt = writeDescSync(cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
                        log("  Enable notify: local=$setNotifOk, CCCD write status=$cccdSt")
                    } else {
                        log("  Enable notify: local=$setNotifOk (no CCCD descriptor)")
                    }
                }

                val writeType = if ((cand.writeChar.properties and BluetoothGattCharacteristic.PROPERTY_WRITE) != 0) {
                    BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                } else {
                    BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
                }

                // Try preferred framing first, then alternate framing (19-byte vs 20-byte)
                val framings = if (cand.preferIncludeReportId) listOf(true, false) else listOf(false, true)
                var changeHostFeatIdx: Int? = null
                var workingIncludeReportId = cand.preferIncludeReportId

                for (includeRepId in framings) {
                    notifyQueue.clear()
                    val req = LogitechHidppProtocol.buildGetFeatureRequest(
                        LogitechHidppProtocol.FEATURE_ID_CHANGE_HOST,
                        includeReportId = includeRepId
                    )
                    val wrSt = writeCharSync(cand.writeChar, req, writeType)
                    log("  TX GetFeature(0x1814) len=${req.size} writeStatus=$wrSt")
                    if (wrSt != BluetoothGatt.GATT_SUCCESS && wrSt != -999) {
                        // -999 can occur for WRITE_NO_RESPONSE on some stacks if callback isn't fired
                        if (writeType == BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT) continue
                    }

                    val deadline = System.currentTimeMillis() + 900L
                    while (System.currentTimeMillis() < deadline) {
                        val remain = (deadline - System.currentTimeMillis()).coerceAtLeast(10L)
                        val item = notifyQueue.poll(remain, TimeUnit.MILLISECONDS) ?: break
                        val bytes = item.second
                        log("  RX (${bytes.size}B): ${LogitechHidppProtocol.toHex(bytes)}")
                        val parsed = LogitechHidppProtocol.parseResponse(bytes)
                        if (parsed != null && parsed.swId == LogitechHidppProtocol.SW_ID) {
                            val idx = LogitechHidppProtocol.parseGetFeatureIndex(parsed)
                            if (idx != null) {
                                changeHostFeatIdx = idx
                                workingIncludeReportId = includeRepId
                                log("  SUCCESS! Discovered CHANGE_HOST (0x1814) at featureIndex=0x${"%02X".format(idx)} (includeReportId=$includeRepId)")
                                break
                            } else if (parsed.isError) {
                                log("  HID++ error frame: errCode=0x${"%02X".format(parsed.errorCode)}")
                            }
                        }
                    }
                    if (changeHostFeatIdx != null) break
                }

                if (changeHostFeatIdx != null) {
                    // Query current host channel (read-only)
                    notifyQueue.clear()
                    val infoReq = LogitechHidppProtocol.buildGetHostInfoRequest(changeHostFeatIdx, workingIncludeReportId)
                    val infoWr = writeCharSync(cand.writeChar, infoReq, writeType)
                    log("  TX GetHostInfo(feat=0x${"%02X".format(changeHostFeatIdx)}) writeStatus=$infoWr")
                    val infoItem = notifyQueue.poll(900, TimeUnit.MILLISECONDS)
                    if (infoItem != null) {
                        log("  RX HostInfo: ${LogitechHidppProtocol.toHex(infoItem.second)}")
                        val parsedInfo = LogitechHidppProtocol.parseResponse(infoItem.second)
                            ?.let { LogitechHidppProtocol.parseHostInfo(it, changeHostFeatIdx) }
                        if (parsedInfo != null) {
                            log("  ACTIVE CHANNEL: #${parsedInfo.currentChannelNumber} / ${parsedInfo.hostCount} (flags=0x${"%02X".format(parsedInfo.flags)})")
                        }
                    }

                    // If user requested switching to a target channel (0=Ch1, 1=Ch2, 2=Ch3), send it!
                    if (targetHostIndex in 0..2) {
                        val swReq = LogitechHidppProtocol.buildSetCurrentHostRequest(
                            changeHostFeatureIndex = changeHostFeatIdx,
                            targetHostIndex = targetHostIndex,
                            includeReportId = workingIncludeReportId
                        )
                        val swWr = writeCharSync(cand.writeChar, swReq, writeType)
                        log("  >>> TX SetCurrentHost(Ch${targetHostIndex + 1}) len=${swReq.size} writeStatus=$swWr <<<")
                        log("RESULT: SWITCH_SENT via ${cand.label} -> Channel ${targetHostIndex + 1}!")
                    } else {
                        log("RESULT: READY via ${cand.label} (0x1814 idx=0x${"%02X".format(changeHostFeatIdx)}, ${if (workingIncludeReportId) 20 else 19}B)!")
                    }
                    return sb.toString().trim()
                }
            }

            log("RESULT: Connected to GATT, but no HID++ 0x1814 reply received on any candidate.")
            return sb.toString().trim()
        } finally {
            try {
                gatt.disconnect()
            } catch (_: Throwable) {
            }
            try {
                gatt.close()
            } catch (_: Throwable) {
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun pickLogitechDevice(devices: List<BluetoothDevice>): BluetoothDevice? {
        val priorities = listOf("mx master", "master 3", "mx anywhere", "logi", "m720", "pebble")
        for (kw in priorities) {
            val hit = devices.firstOrNull { dev ->
                runCatching { dev.name?.lowercase()?.contains(kw) == true }.getOrDefault(false)
            }
            if (hit != null) return hit
        }
        return null
    }

    private fun shortUuid(uuid: UUID): String {
        val s = uuid.toString().lowercase()
        return if (s.startsWith("0000") && s.endsWith("-0000-1000-8000-00805f9b34fb")) {
            "0x" + s.substring(4, 8).uppercase()
        } else {
            s
        }
    }
}

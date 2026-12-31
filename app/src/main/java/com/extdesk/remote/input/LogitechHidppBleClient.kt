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
import android.content.AttributionSource
import android.content.Context
import android.content.ContextWrapper
import android.os.Build
import android.os.IBinder
import android.os.Process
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
 * Key Android BluetoothGatt quirk handled here:
 * - On Android, throwing a SecurityException inside readDescriptor/writeCharacteristic on 0x1812
 *   leaves BluetoothGatt's internal `mDeviceBusy` flag stuck at `true` forever for that GATT object.
 * - Therefore we ALWAYS probe Logitech Vendor Service (00010000-...) FIRST before touching 0x1812,
 *   and we only probe 0x1812 when BLUETOOTH_PRIVILEGED is actually held (Shizuku shell UID).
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

    /** Finds the bonded Logitech mouse MAC address from the standard app context. */
    @SuppressLint("MissingPermission")
    fun findBondedLogitechMac(context: Context): String? {
        return try {
            val bm = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
            val adapter = bm?.adapter ?: @Suppress("DEPRECATION") BluetoothAdapter.getDefaultAdapter()
            val bonded = adapter?.bondedDevices?.toList().orEmpty()
            pickLogitechDevice(bonded)?.address
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * Probes bonded Logitech BLE mouse (preferring MX Master) and optionally executes
     * Easy-Switch to [targetHostIndex] (0 = Ch1, 1 = Ch2, 2 = Ch3; pass -1 for read-only probe).
     *
     * Must be called from a background thread.
     */
    @SuppressLint("MissingPermission")
    fun probeAndSwitch(
        context: Context,
        modeLabel: String,
        targetHostIndex: Int = -1,
        knownMacAddress: String? = null
    ): String {
        val sb = StringBuilder()
        fun log(msg: String) {
            sb.appendLine("[$modeLabel] $msg")
        }

        val myUid = Process.myUid()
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
        log("uid=$myUid pkg=${context.packageName} | BLUETOOTH_CONNECT=$connPerm | BLUETOOTH_PRIVILEGED=$privPerm")

        val effectiveCtx = wrapAttributionContextIfNeeded(context, myUid, ::log)
        val adapter = obtainBluetoothAdapter(effectiveCtx, myUid, ::log)
        if (adapter == null) {
            log("ERR: Could not obtain BluetoothAdapter via any method")
            return sb.toString().trim()
        }

        val adapterState = runCatching { adapter.state }.getOrDefault(-1)
        val adapterEnabled = runCatching { adapter.isEnabled }.getOrDefault(false)
        log("BluetoothAdapter obtained | state=$adapterState isEnabled=$adapterEnabled")

        val targetDevice: BluetoothDevice? = if (!knownMacAddress.isNullOrBlank()) {
            try {
                adapter.getRemoteDevice(knownMacAddress)
            } catch (t: Throwable) {
                log("WARN: getRemoteDevice($knownMacAddress) failed: ${t.message}")
                null
            }
        } else {
            null
        } ?: run {
            val bonded = try {
                adapter.bondedDevices?.toList().orEmpty()
            } catch (t: Throwable) {
                log("ERR: bondedDevices failed: ${t.javaClass.simpleName}: ${t.message}")
                emptyList()
            }
            pickLogitechDevice(bonded).also { hit ->
                if (hit == null) {
                    val names = bonded.joinToString(", ") { runCatching { "${it.name}(${it.address})" }.getOrDefault("?") }
                    log("WARN: No Logitech/Master mouse found in ${bonded.size} bonded devices: [$names]")
                }
            }
        }

        if (targetDevice == null) {
            return sb.toString().trim()
        }

        val devName = runCatching { targetDevice.name }.getOrDefault("Unknown")
        val devType = runCatching { targetDevice.type }.getOrDefault(-1)
        log("Target BLE device: $devName (${targetDevice.address}, type=$devType)")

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
            override fun onCharacteristicRead(
                gatt: BluetoothGatt,
                characteristic: BluetoothGattCharacteristic,
                status: Int
            ) {
                if (Build.VERSION.SDK_INT < 33) {
                    opStatusRef.set(status)
                    @Suppress("DEPRECATION")
                    opBytesRef.set(characteristic.value?.clone())
                    opLatchRef.get()?.countDown()
                }
            }

            override fun onCharacteristicRead(
                gatt: BluetoothGatt,
                characteristic: BluetoothGattCharacteristic,
                value: ByteArray,
                status: Int
            ) {
                opStatusRef.set(status)
                opBytesRef.set(value.clone())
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
            targetDevice.connectGatt(effectiveCtx, false, callback, BluetoothDevice.TRANSPORT_LE)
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
                latch.await(1500, TimeUnit.MILLISECONDS)
                opLatchRef.set(null)
                return opStatusRef.get() to opBytesRef.get()
            }

            fun readCharSync(ch: BluetoothGattCharacteristic): Pair<Int, ByteArray?> {
                val latch = CountDownLatch(1)
                opStatusRef.set(-999)
                opBytesRef.set(null)
                opLatchRef.set(latch)
                val started = try {
                    gatt.readCharacteristic(ch)
                } catch (t: Throwable) {
                    log("  readCharacteristic(${shortUuid(ch.uuid)}) threw ${t.javaClass.simpleName}: ${t.message}")
                    opLatchRef.set(null)
                    return -2 to null
                }
                if (!started) {
                    opLatchRef.set(null)
                    return -1 to null
                }
                latch.await(1500, TimeUnit.MILLISECONDS)
                opLatchRef.set(null)
                return opStatusRef.get() to opBytesRef.get()
            }

            fun writeDescSync(desc: BluetoothGattDescriptor, value: ByteArray): Int {
                val latch = CountDownLatch(1)
                opStatusRef.set(-999)
                opLatchRef.set(latch)
                val started = try {
                    if (Build.VERSION.SDK_INT >= 33) {
                        val rc = gatt.writeDescriptor(desc, value)
                        if (rc != 0) {
                            log("  writeDescriptor(${shortUuid(desc.uuid)}) rc=$rc")
                            opLatchRef.set(null)
                            return -100 - rc
                        }
                        true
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
                        val rc = gatt.writeCharacteristic(ch, payload, writeType)
                        if (rc != 0) {
                            log("  writeCharacteristic(${shortUuid(ch.uuid)}, type=$writeType) rc=$rc")
                            opLatchRef.set(null)
                            return -100 - rc
                        }
                        true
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

            fun probeCandidate(cand: CandidateChannel): Boolean {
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

                val writeTypes = buildList {
                    if ((cand.writeChar.properties and BluetoothGattCharacteristic.PROPERTY_WRITE) != 0) {
                        add(BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT)
                    }
                    if ((cand.writeChar.properties and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0) {
                        add(BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE)
                    }
                }.ifEmpty { listOf(BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT) }

                val framings = if (cand.preferIncludeReportId) listOf(true, false) else listOf(false, true)
                var changeHostFeatIdx: Int? = null
                var workingIncludeReportId = cand.preferIncludeReportId
                var workingWriteType = writeTypes.first()

                outer@ for (wt in writeTypes) {
                    for (includeRepId in framings) {
                        notifyQueue.clear()
                        val req = LogitechHidppProtocol.buildGetFeatureRequest(
                            LogitechHidppProtocol.FEATURE_ID_CHANGE_HOST,
                            includeReportId = includeRepId
                        )
                        val wrSt = writeCharSync(cand.writeChar, req, wt)
                        log("  TX GetFeature(0x1814) len=${req.size} wt=$wt writeStatus=$wrSt")
                        if (wrSt < 0 && wrSt != -999) {
                            continue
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
                                    workingWriteType = wt
                                    log("  SUCCESS! Discovered CHANGE_HOST (0x1814) at featureIndex=0x${"%02X".format(idx)} (includeReportId=$includeRepId, wt=$wt)")
                                    break@outer
                                } else if (parsed.isError) {
                                    log("  HID++ error frame: errCode=0x${"%02X".format(parsed.errorCode)}")
                                }
                            }
                        }
                    }
                }

                if (changeHostFeatIdx != null) {
                    // Query current host channel only during read-only probes (skip during active switch for ~100ms faster jump)
                    if (targetHostIndex !in 0..2) {
                        notifyQueue.clear()
                        val infoReq = LogitechHidppProtocol.buildGetHostInfoRequest(changeHostFeatIdx, workingIncludeReportId)
                        val infoWr = writeCharSync(cand.writeChar, infoReq, workingWriteType)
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
                    }

                    if (targetHostIndex in 0..2) {
                        val swReq = LogitechHidppProtocol.buildSetCurrentHostRequest(
                            changeHostFeatureIndex = changeHostFeatIdx,
                            targetHostIndex = targetHostIndex,
                            includeReportId = workingIncludeReportId
                        )
                        val swWr = writeCharSync(cand.writeChar, swReq, workingWriteType)
                        log("  >>> TX SetCurrentHost(Ch${targetHostIndex + 1}) len=${swReq.size} writeStatus=$swWr <<<")
                        log("RESULT: SWITCH_SENT via ${cand.label} -> Channel ${targetHostIndex + 1}!")
                    } else {
                        log("RESULT: READY via ${cand.label} (0x1814 idx=0x${"%02X".format(changeHostFeatIdx)}, ${if (workingIncludeReportId) 20 else 19}B)!")
                    }
                    return true
                }
                return false
            }

            // STEP 1: In unprivileged mode, test Logitech Vendor Service (00010000-...) FIRST while mDeviceBusy is clean.
            // In privileged mode (Shizuku BLUETOOTH_PRIVILEGED=true), skip straight to HOGP 0x1812 first!
            if (!privPerm) {
                val vendorService = gatt.getService(UUID_LOGI_VENDOR_SERVICE)
                if (vendorService != null) {
                    log("Found Logitech Vendor Service (${shortUuid(vendorService.uuid)}) with ${vendorService.characteristics.size} char(s):")
                    for (c in vendorService.characteristics) {
                        val descs = c.descriptors.joinToString(",") { shortUuid(it.uuid) }
                        log("  VendorChar ${shortUuid(c.uuid)} inst=${c.instanceId} props=0x${c.properties.toString(16)} descs=[$descs]")
                    }
                    val vChar = vendorService.getCharacteristic(UUID_LOGI_VENDOR_CHAR)
                        ?: vendorService.characteristics.firstOrNull {
                            (it.properties and (BluetoothGattCharacteristic.PROPERTY_WRITE or BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE)) != 0
                        }
                    if (vChar != null) {
                        // Quick read & short-report (7B 0x10) check on vendor char to see what it actually accepts
                        val (rdSt, rdBytes) = readCharSync(vChar)
                        log("  VendorChar read status=$rdSt bytes=${rdBytes?.let { LogitechHidppProtocol.toHex(it) } ?: "null"}")
                        val ok = probeCandidate(
                            CandidateChannel(
                                label = "LogiVendor(00010001)",
                                writeChar = vChar,
                                notifyChar = vChar,
                                preferIncludeReportId = false
                            )
                        )
                        if (ok) return sb.toString().trim()
                        val short7 = byteArrayOf(
                            LogitechHidppProtocol.REPORT_ID_SHORT,
                            LogitechHidppProtocol.DEVICE_INDEX_DIRECT,
                            0x00,
                            LogitechHidppProtocol.SW_ID.toByte(),
                            0x18, 0x14, 0x00
                        )
                        val s7St = writeCharSync(vChar, short7, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT)
                        log("  VendorChar TX short7(0x10) writeStatus=$s7St")
                        val s7Reply = notifyQueue.poll(400, TimeUnit.MILLISECONDS)
                        if (s7Reply != null) {
                            log("  VendorChar RX short7: ${LogitechHidppProtocol.toHex(s7Reply.second)}")
                        }
                    }
                } else {
                    log("Logitech Vendor Service 00010000-... not exposed")
                }
            }

            // STEP 2: Test Standard HOGP HID Service (0x1812 -> 0x2A4D) ONLY when BLUETOOTH_PRIVILEGED is held
            val hidService = gatt.getService(UUID_HID_SERVICE)
            if (hidService != null) {
                val reportChars = hidService.characteristics.filter { it.uuid == UUID_HID_REPORT_CHAR }
                if (!privPerm) {
                    log("Found HOGP HID Service (0x1812, ${reportChars.size}x 0x2A4D) -> skipping in unprivileged mode (needs BLUETOOTH_PRIVILEGED)")
                } else {
                    log("Found HOGP HID Service (0x1812) with ${reportChars.size} Report(0x2A4D) char(s) [PRIVILEGED]:")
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

                    val longOut = metas.firstOrNull {
                        it.reportId == 0x11 && (it.reportType == 2 || (it.ch.properties and (BluetoothGattCharacteristic.PROPERTY_WRITE or BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE)) != 0)
                    }?.ch ?: metas.firstOrNull {
                        (it.ch.properties and (BluetoothGattCharacteristic.PROPERTY_WRITE or BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE)) != 0
                    }?.ch

                    val longIn = metas.firstOrNull {
                        it.reportId == 0x11 && (it.reportType == 1 || (it.ch.properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY) != 0)
                    }?.ch ?: metas.lastOrNull {
                        (it.ch.properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY) != 0
                    }?.ch

                    if (longOut != null) {
                        val ok = probeCandidate(
                            CandidateChannel(
                                label = "HOGP-0x1812(out=${longOut.instanceId},in=${longIn?.instanceId})",
                                writeChar = longOut,
                                notifyChar = longIn ?: longOut,
                                preferIncludeReportId = false
                            )
                        )
                        if (ok) return sb.toString().trim()
                    }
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

    /**
     * In a Shizuku UserService (uid=2000), ContextImpl created from systemContext may still carry
     * uid=1000 / pkg="android" in its AttributionSource, which causes BluetoothManager to reject
     * adapter registration. Wrap with an AttributionSource explicitly bound to (myUid, packageName).
     */
    private fun wrapAttributionContextIfNeeded(
        context: Context,
        myUid: Int,
        log: (String) -> Unit
    ): Context {
        if (Build.VERSION.SDK_INT < 31) return context
        return try {
            val cur = context.attributionSource
            val appCtxNull = context.applicationContext == null
            if (cur.uid == myUid && cur.packageName == context.packageName && !appCtxNull) {
                context
            } else {
                val fixed = AttributionSource.Builder(myUid)
                    .setPackageName(context.packageName)
                    .build()
                log("Rebuilding ContextWrapper: attr(uid=${cur.uid},pkg=${cur.packageName})->(uid=${fixed.uid},pkg=${fixed.packageName}), appCtxNull=$appCtxNull")
                object : ContextWrapper(context) {
                    override fun getAttributionSource(): AttributionSource = fixed
                    override fun getApplicationContext(): Context = context.applicationContext ?: this
                }
            }
        } catch (t: Throwable) {
            log("WARN: AttributionSource wrap skipped: ${t.message}")
            context
        }
    }

    @SuppressLint("PrivateApi", "DiscouragedPrivateApi")
    private fun obtainBluetoothAdapter(
        context: Context,
        myUid: Int,
        log: (String) -> Unit
    ): BluetoothAdapter? {
        // 1) Standard Context.BLUETOOTH_SERVICE
        try {
            val bm = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
            val a = bm?.adapter
            if (a != null) {
                log("Adapter source: BluetoothManager(context)")
                return a
            }
            log("BluetoothManager(context).adapter was null (bm=$bm)")
        } catch (t: Throwable) {
            log("BluetoothManager(context) threw ${t.javaClass.simpleName}: ${t.message}")
        }

        // 2) Construct BluetoothManager(effectiveCtx) directly via reflection
        try {
            val ctor = BluetoothManager::class.java.getDeclaredConstructor(Context::class.java)
            ctor.isAccessible = true
            val bm = ctor.newInstance(context)
            val a = bm.adapter
            if (a != null) {
                log("Adapter source: new BluetoothManager(effectiveCtx)")
                return a
            }
            log("new BluetoothManager(effectiveCtx).adapter was null")
        } catch (t: Throwable) {
            val cause = t.cause ?: t
            log("new BluetoothManager(ctx) threw ${cause.javaClass.simpleName}: ${cause.message}")
        }

        // 3) Inspect ServiceManager("bluetooth_manager") + IBluetoothManager + dynamic BluetoothAdapter creation (Android 14-17)
        val attr: AttributionSource? = if (Build.VERSION.SDK_INT >= 31) {
            AttributionSource.Builder(myUid).setPackageName(context.packageName).build()
        } else null

        var iBtManager: Any? = null
        var iBtManagerClass: Class<*>? = null
        try {
            val smClass = Class.forName("android.os.ServiceManager")
            val getService = smClass.getMethod("getService", String::class.java)
            val binder = getService.invoke(null, "bluetooth_manager") as? IBinder
            log("ServiceManager.getService(bluetooth_manager) -> ${if (binder != null) "NON-NULL (${binder.interfaceDescriptor})" else "NULL"}")
            if (binder != null) {
                val stubClass = Class.forName("android.bluetooth.IBluetoothManager\$Stub")
                val asInterface = stubClass.getMethod("asInterface", IBinder::class.java)
                iBtManager = asInterface.invoke(null, binder)
                iBtManagerClass = Class.forName("android.bluetooth.IBluetoothManager")
            }
        } catch (t: Throwable) {
            val cause = t.cause ?: t
            log("IBluetoothManager lookup threw ${cause.javaClass.simpleName}: ${cause.message}")
        }

        // Helper to match arguments for any BluetoothAdapter factory method / constructor
        fun resolveArgs(paramTypes: Array<Class<*>>): Array<Any?>? {
            val args = arrayOfNulls<Any>(paramTypes.size)
            for (i in paramTypes.indices) {
                val pt = paramTypes[i]
                args[i] = when {
                    iBtManager != null && iBtManagerClass != null && pt.isAssignableFrom(iBtManagerClass) -> iBtManager
                    attr != null && pt.isAssignableFrom(AttributionSource::class.java) -> attr
                    pt.isAssignableFrom(Context::class.java) -> context
                    else -> return null
                }
            }
            return args
        }

        // 3a) Try any static factory method on BluetoothAdapter returning BluetoothAdapter (e.g., createAdapter(Context), createAdapter(IBluetoothManager, AttributionSource), etc.)
        val staticFactories = BluetoothAdapter::class.java.declaredMethods.filter { m ->
            java.lang.reflect.Modifier.isStatic(m.modifiers) &&
                m.returnType == BluetoothAdapter::class.java &&
                m.name != "getDefaultAdapter"
        }
        for (m in staticFactories) {
            val args = resolveArgs(m.parameterTypes) ?: continue
            try {
                m.isAccessible = true
                val a = m.invoke(null, *args) as? BluetoothAdapter
                if (a != null) {
                    log("Adapter source: BluetoothAdapter.${m.name}(${m.parameterTypes.joinToString { it.simpleName }})")
                    return a
                }
            } catch (t: Throwable) {
                val cause = t.cause ?: t
                log("BluetoothAdapter.${m.name} threw ${cause.javaClass.simpleName}: ${cause.message}")
            }
        }

        // 3b) Try any declared constructor on BluetoothAdapter matching (IBluetoothManager, AttributionSource, Context)
        for (ctor in BluetoothAdapter::class.java.declaredConstructors) {
            val args = resolveArgs(ctor.parameterTypes) ?: continue
            try {
                ctor.isAccessible = true
                val a = ctor.newInstance(*args) as? BluetoothAdapter
                if (a != null) {
                    log("Adapter source: new BluetoothAdapter(${ctor.parameterTypes.joinToString { it.simpleName }})")
                    return a
                }
            } catch (t: Throwable) {
                val cause = t.cause ?: t
                log("new BluetoothAdapter(${ctor.parameterTypes.joinToString { it.simpleName }}) threw ${cause.javaClass.simpleName}: ${cause.message}")
            }
        }

        // 4) Legacy getDefaultAdapter() fallback
        try {
            @Suppress("DEPRECATION")
            val a = BluetoothAdapter.getDefaultAdapter()
            if (a != null) {
                log("Adapter source: getDefaultAdapter()")
                return a
            }
        } catch (t: Throwable) {
            log("getDefaultAdapter() threw ${t.javaClass.simpleName}: ${t.message}")
        }

        // Dump exact Android 17 signatures if all methods failed so next fix is 1-shot
        val ctorSigs = BluetoothAdapter::class.java.declaredConstructors.joinToString("; ") { c ->
            "(${c.parameterTypes.joinToString(",") { it.simpleName }})"
        }
        val facSigs = staticFactories.joinToString("; ") { m ->
            "${m.name}(${m.parameterTypes.joinToString(",") { it.simpleName }})"
        }
        log("DEBUG BluetoothAdapter ctors=[$ctorSigs] | staticFactories=[$facSigs]")
        return null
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

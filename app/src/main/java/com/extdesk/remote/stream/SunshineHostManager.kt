package com.extdesk.remote.stream

import android.content.Context
import android.net.wifi.WifiManager
import android.util.Base64
import com.extdesk.remote.diag.DiagLogger
import com.limelight.binding.crypto.AndroidCryptoProvider
import com.limelight.nvstream.http.ComputerDetails
import com.limelight.nvstream.http.NvApp
import com.limelight.nvstream.http.NvHTTP
import com.limelight.nvstream.http.PairingManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import java.net.Inet4Address
import java.net.NetworkInterface
import javax.jmdns.JmDNS
import javax.jmdns.ServiceEvent
import javax.jmdns.ServiceListener

data class DiscoveredHost(
    val name: String,
    val address: String,
    val port: Int
)

/**
 * Manages Sunshine / Apollo / NVIDIA GameStream host discovery, probing,
 * 4-digit PIN pairing, and application listing.
 */
class SunshineHostManager(private val context: Context) {

    companion object {
        private const val TAG = "SunshineMgr"
        private const val MDNS_SERVICE_TYPE = "_nvstream._tcp.local."
    }

    val repository = HostRepository(context.applicationContext)
    val cryptoProvider = AndroidCryptoProvider(context.applicationContext)
    val uniqueId: String = repository.getOrCreateUniqueId()

    private val _hosts = MutableStateFlow(repository.loadHosts())
    val hosts: StateFlow<List<SavedHost>> = _hosts.asStateFlow()

    private val _discoveredHosts = MutableStateFlow<List<DiscoveredHost>>(emptyList())
    val discoveredHosts: StateFlow<List<DiscoveredHost>> = _discoveredHosts.asStateFlow()

    private val _preferences = MutableStateFlow(repository.loadStreamPreferences())
    val preferences: StateFlow<StreamPreferences> = _preferences.asStateFlow()

    private var jmDns: JmDNS? = null
    private var multicastLock: WifiManager.MulticastLock? = null

    fun updatePreferences(newPrefs: StreamPreferences) {
        repository.saveStreamPreferences(newPrefs)
        _preferences.value = newPrefs
    }

    fun addOrUpdateHost(address: String, name: String? = null, httpPort: Int = 47989): SavedHost {
        val cleanAddr = address.trim()
        val existing = _hosts.value.firstOrNull {
            it.address.equals(cleanAddr, ignoreCase = true) && it.httpPort == httpPort
        }
        if (existing != null) return existing

        val host = SavedHost(
            name = name?.takeIf { it.isNotBlank() } ?: cleanAddr,
            address = cleanAddr,
            httpPort = httpPort
        )
        val updated = _hosts.value + host
        repository.saveHosts(updated)
        _hosts.value = updated
        DiagLogger.i(TAG, "Added host: ${host.name} (${host.address}:${host.httpPort})")
        return host
    }

    fun removeHost(hostId: String) {
        val updated = _hosts.value.filterNot { it.id == hostId }
        repository.saveHosts(updated)
        _hosts.value = updated
    }

    suspend fun probeHost(host: SavedHost): Result<SavedHost> = withContext(Dispatchers.IO) {
        try {
            val http = NvHTTP(
                ComputerDetails.AddressTuple(host.address, host.httpPort),
                host.httpsPort,
                uniqueId,
                host.getServerCertificate(),
                cryptoProvider
            )
            val serverInfo = http.getServerInfo(true)
            val details = http.getComputerDetails(serverInfo)
            val pairState = http.getPairState(serverInfo)
            val httpsPort = http.getHttpsPort(serverInfo).takeIf { it > 0 } ?: host.httpsPort

            val updatedHost = host.copy(
                name = details.name?.takeIf { it.isNotBlank() } ?: host.name,
                httpsPort = httpsPort,
                paired = pairState == PairingManager.PairState.PAIRED,
                macAddress = details.macAddress ?: host.macAddress,
                gpuType = http.getGpuType(serverInfo) ?: host.gpuType,
                online = true
            )
            replaceHost(updatedHost)
            DiagLogger.i(
                TAG,
                "Probed ${updatedHost.name} (${updatedHost.address}) | paired=${updatedHost.paired} | https=$httpsPort | gpu=${updatedHost.gpuType}"
            )
            Result.success(updatedHost)
        } catch (t: Throwable) {
            DiagLogger.w(TAG, "Probe failed for ${host.address}: ${t.message}")
            replaceHost(host.copy(online = false))
            Result.failure(t)
        }
    }

    suspend fun pairHost(
        host: SavedHost,
        onPinGenerated: (String) -> Unit
    ): Result<SavedHost> = withContext(Dispatchers.IO) {
        try {
            val http = NvHTTP(
                ComputerDetails.AddressTuple(host.address, host.httpPort),
                host.httpsPort,
                uniqueId,
                null,
                cryptoProvider
            )
            val serverInfo = http.getServerInfo(true)
            val httpsPort = http.getHttpsPort(serverInfo).takeIf { it > 0 } ?: host.httpsPort
            http.httpsPort = httpsPort

            val pin = PairingManager.generatePinString()
            DiagLogger.i(TAG, "Starting Sunshine/Apollo pairing with ${host.address}, PIN=$pin")
            withContext(Dispatchers.Main) { onPinGenerated(pin) }

            val pm = http.pairingManager
            val state = pm.pair(serverInfo, pin)
            DiagLogger.i(TAG, "Pairing result for ${host.address}: $state")

            if (state == PairingManager.PairState.PAIRED) {
                val cert = pm.pairedCert
                val certB64 = cert?.encoded?.let { Base64.encodeToString(it, Base64.NO_WRAP) }
                val details = http.getComputerDetails(serverInfo)
                val pairedHost = host.copy(
                    name = details.name?.takeIf { it.isNotBlank() } ?: host.name,
                    httpsPort = httpsPort,
                    paired = true,
                    serverCertBase64 = certB64 ?: host.serverCertBase64,
                    macAddress = details.macAddress ?: host.macAddress,
                    online = true
                )
                replaceHost(pairedHost)
                Result.success(pairedHost)
            } else {
                Result.failure(IllegalStateException("配对失败: $state (请确认在 Sunshine/Apollo 网页端输入了正确的 4 位 PIN 码)"))
            }
        } catch (t: Throwable) {
            DiagLogger.e(TAG, "Pairing failed for ${host.address}", t)
            Result.failure(t)
        }
    }

    suspend fun fetchAppList(host: SavedHost): Result<List<NvApp>> = withContext(Dispatchers.IO) {
        try {
            val http = NvHTTP(
                ComputerDetails.AddressTuple(host.address, host.httpPort),
                host.httpsPort,
                uniqueId,
                host.getServerCertificate(),
                cryptoProvider
            )
            val apps = http.appList.toList()
            DiagLogger.i(TAG, "Fetched ${apps.size} apps from ${host.name}: ${apps.joinToString { it.appName }}")
            Result.success(apps)
        } catch (t: Throwable) {
            DiagLogger.e(TAG, "fetchAppList failed for ${host.name}", t)
            Result.failure(t)
        }
    }

    suspend fun quitApp(host: SavedHost): Boolean = withContext(Dispatchers.IO) {
        try {
            val http = NvHTTP(
                ComputerDetails.AddressTuple(host.address, host.httpPort),
                host.httpsPort,
                uniqueId,
                host.getServerCertificate(),
                cryptoProvider
            )
            http.quitApp()
        } catch (t: Throwable) {
            DiagLogger.w(TAG, "quitApp failed: ${t.message}")
            false
        }
    }

    fun startLanDiscovery() {
        stopLanDiscovery()
        Thread({
            try {
                val wifiMgr = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
                multicastLock = wifiMgr?.createMulticastLock("extdesk_mdns")?.apply {
                    setReferenceCounted(true)
                    acquire()
                }
                val localAddr = findLocalIpv4Address()
                val dns = if (localAddr != null) JmDNS.create(localAddr) else JmDNS.create()
                jmDns = dns
                dns.addServiceListener(MDNS_SERVICE_TYPE, object : ServiceListener {
                    override fun serviceAdded(event: ServiceEvent) {
                        dns.requestServiceInfo(event.type, event.name, 2000)
                    }

                    override fun serviceRemoved(event: ServiceEvent) {
                        _discoveredHosts.value = _discoveredHosts.value.filterNot { it.name == event.name }
                    }

                    override fun serviceResolved(event: ServiceEvent) {
                        val info = event.info
                        val ip = info.inet4Addresses.firstOrNull()?.hostAddress
                            ?: info.inetAddresses.firstOrNull()?.hostAddress
                            ?: return
                        val port = info.port.takeIf { it > 0 } ?: 47989
                        val item = DiscoveredHost(name = info.name, address = ip, port = port)
                        val cur = _discoveredHosts.value
                        if (cur.none { it.address == ip && it.port == port }) {
                            _discoveredHosts.value = cur + item
                            DiagLogger.i(TAG, "mDNS discovered Sunshine/Apollo host: ${item.name} ($ip:$port)")
                        }
                    }
                })
                DiagLogger.i(TAG, "mDNS LAN discovery started on ${localAddr?.hostAddress ?: "default"}")
            } catch (t: Throwable) {
                DiagLogger.w(TAG, "mDNS discovery unavailable: ${t.message}")
            }
        }, "ExtDeskMdns").start()
    }

    fun stopLanDiscovery() {
        try {
            jmDns?.close()
        } catch (_: Throwable) {
        }
        jmDns = null
        try {
            if (multicastLock?.isHeld == true) multicastLock?.release()
        } catch (_: Throwable) {
        }
        multicastLock = null
    }

    private fun replaceHost(updated: SavedHost) {
        val list = _hosts.value.map { if (it.id == updated.id) updated else it }
        repository.saveHosts(list)
        _hosts.value = list
    }

    private fun findLocalIpv4Address(): Inet4Address? {
        return try {
            val ifaces = NetworkInterface.getNetworkInterfaces()
            while (ifaces.hasMoreElements()) {
                val nif = ifaces.nextElement()
                if (!nif.isUp || nif.isLoopback) continue
                val addrs = nif.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        return addr
                    }
                }
            }
            null
        } catch (_: Throwable) {
            null
        }
    }
}

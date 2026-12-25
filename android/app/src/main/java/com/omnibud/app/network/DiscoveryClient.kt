package com.omnibud.app.network

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import com.google.gson.JsonParser
import com.omnibud.app.protocol.DiscoveredPc
import com.omnibud.app.protocol.ProtocolConstants
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.nio.charset.StandardCharsets

/**
 * Discovers Windows OmniBud companions on the Wi-Fi LAN using:
 * 1) Android NsdManager (mDNS _omnibud._tcp.)
 * 2) UDP broadcast fallback on port 49152
 */
class DiscoveryClient(context: Context) {
    private val appContext = context.applicationContext
    private val nsdManager = appContext.getSystemService(Context.NSD_SERVICE) as NsdManager
    private val wifiManager = appContext.getSystemService(Context.WIFI_SERVICE) as WifiManager

    private var discoveryListener: NsdManager.DiscoveryListener? = null
    private var multicastLock: WifiManager.MulticastLock? = null
    private val found = LinkedHashMap<String, DiscoveredPc>()

    fun startMdns(onUpdate: (List<DiscoveredPc>) -> Unit) {
        stopMdns()
        synchronized(found) { found.clear() }

        runCatching {
            multicastLock = wifiManager.createMulticastLock("OmniBudMdns").apply {
                setReferenceCounted(false)
                acquire()
            }
        }

        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(serviceType: String) {}
            override fun onDiscoveryStopped(serviceType: String) {}
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {}
            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {}

            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                if (!serviceInfo.serviceType.contains("_omnibud._tcp")) return
                runCatching {
                    nsdManager.resolveService(serviceInfo, object : NsdManager.ResolveListener {
                        override fun onResolveFailed(info: NsdServiceInfo, errorCode: Int) {}
                        override fun onServiceResolved(info: NsdServiceInfo) {
                            val rawAddr = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                                info.hostAddresses.firstOrNull { it is Inet4Address } ?: info.hostAddresses.firstOrNull()
                            } else {
                                @Suppress("DEPRECATION")
                                info.host
                            }
                            val host = sanitizeHost(rawAddr?.hostAddress) ?: return
                            val attrs = info.attributes
                            val pcId = attrs["pcId"]?.toString(StandardCharsets.UTF_8) ?: host
                            val pcName = attrs["pcName"]?.toString(StandardCharsets.UTF_8) ?: info.serviceName
                            val wsPort = attrs["wsPort"]?.toString(StandardCharsets.UTF_8)?.toIntOrNull()
                                ?: info.port.takeIf { it > 0 }
                                ?: ProtocolConstants.CONTROL_WS_PORT

                            val pc = DiscoveredPc(pcId, pcName, host, wsPort, via = "mDNS")
                            val snapshot = synchronized(found) {
                                val existing = found[pc.pcId]
                                // Always prefer IPv4 over IPv6 when both resolve for the same PC.
                                if (existing == null || (!host.contains(':') && existing.host.contains(':'))) {
                                    found[pc.pcId] = pc
                                }
                                found.values.toList()
                            }
                            onUpdate(snapshot)
                        }
                    })
                }
            }

            override fun onServiceLost(serviceInfo: NsdServiceInfo) {}
        }

        discoveryListener = listener
        runCatching {
            nsdManager.discoverServices(
                ProtocolConstants.MDNS_SERVICE_TYPE,
                NsdManager.PROTOCOL_DNS_SD,
                listener
            )
        }
    }

    suspend fun runUdpBroadcastFallback(onUpdate: (List<DiscoveredPc>) -> Unit) =
        withContext(Dispatchers.IO) {
            runCatching {
                DatagramSocket().use { socket ->
                    socket.broadcast = true
                    socket.soTimeout = 700
                    val payload = ProtocolConstants.DISCOVER_REQUEST_MAGIC.toByteArray(StandardCharsets.UTF_8)
                    val targets = buildBroadcastTargets()
                    for (target in targets) {
                        runCatching {
                            socket.send(DatagramPacket(payload, payload.size, target, ProtocolConstants.DISCOVERY_UDP_PORT))
                        }
                    }

                    val deadline = System.currentTimeMillis() + 2000L
                    val buf = ByteArray(1024)
                    while (System.currentTimeMillis() < deadline) {
                        try {
                            val packet = DatagramPacket(buf, buf.size)
                            socket.receive(packet)
                            val text = String(packet.data, 0, packet.length, StandardCharsets.UTF_8)
                            val obj = JsonParser.parseString(text).asJsonObject
                            if (obj.get("type")?.asString != "discover_reply") continue

                            val host = sanitizeHost(packet.address.hostAddress) ?: continue
                            val pcId = obj.get("pcId")?.asString ?: host
                            val pcName = obj.get("pcName")?.asString ?: host
                            val wsPort = obj.get("wsPort")?.asInt ?: ProtocolConstants.CONTROL_WS_PORT

                            val pc = DiscoveredPc(pcId, pcName, host, wsPort, via = "UDP")
                            val snapshot = synchronized(found) {
                                val existing = found[pc.pcId]
                                if (existing == null || (!host.contains(':') && existing.host.contains(':'))) {
                                    found[pc.pcId] = pc
                                }
                                found.values.toList()
                            }
                            onUpdate(snapshot)
                        } catch (_: SocketTimeoutException) {
                            break
                        }
                    }
                }
            }
        }

    private fun buildBroadcastTargets(): List<InetAddress> {
        val list = mutableListOf<InetAddress>()
        runCatching { list.add(InetAddress.getByName("255.255.255.255")) }
        runCatching {
            @Suppress("DEPRECATION")
            val dhcp = wifiManager.dhcpInfo
            if (dhcp != null && dhcp.ipAddress != 0) {
                val broadcast = (dhcp.ipAddress and dhcp.netmask) or dhcp.netmask.inv()
                val bytes = ByteArray(4) { i -> ((broadcast shr (i * 8)) and 0xFF).toByte() }
                list.add(InetAddress.getByAddress(bytes))
            }
        }
        return list.distinct()
    }

    private fun sanitizeHost(raw: String?): String? {
        val cleaned = raw?.substringBefore('%')?.trim()?.removeSurrounding("[", "]")
        return cleaned?.takeIf { it.isNotEmpty() }
    }

    fun stopMdns() {
        discoveryListener?.let { listener ->
            runCatching { nsdManager.stopServiceDiscovery(listener) }
        }
        discoveryListener = null
        multicastLock?.let { lock ->
            if (lock.isHeld) runCatching { lock.release() }
        }
        multicastLock = null
    }
}

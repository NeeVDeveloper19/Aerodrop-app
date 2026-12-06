package com.example.sendanywhere.network

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import com.example.sendanywhere.model.DevicePlatform
import com.example.sendanywhere.model.NearbyPeer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

class NsdDiscoveryManager(context: Context) {

    private val appContext = context.applicationContext
    private val nsdManager = appContext.getSystemService(Context.NSD_SERVICE) as? NsdManager
    private val wifiManager = appContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
    private var multicastLock: WifiManager.MulticastLock? = null

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val resolveQueue = Channel<NsdServiceInfo>(capacity = Channel.UNLIMITED)

    private val _peers = MutableStateFlow<List<NearbyPeer>>(emptyList())
    val peers: StateFlow<List<NearbyPeer>> = _peers.asStateFlow()

    private val instanceId = UUID.randomUUID().toString().take(8)
    private val peerMap = ConcurrentHashMap<String, NearbyPeer>()
    private val peerLastSeen = ConcurrentHashMap<String, Long>()

    private var registrationListener: NsdManager.RegistrationListener? = null
    private var discoveryListener: NsdManager.DiscoveryListener? = null
    private var registeredServiceName: String? = null

    @Volatile private var currentName: String = NetworkUtils.getDefaultDeviceName()
    @Volatile private var currentPort: Int = LocalPortalServer.DEFAULT_PORT
    @Volatile private var currentCode: String? = null

    private var udpSenderJob: Job? = null
    private var udpReceiverJob: Job? = null
    private var resolveWorkerJob: Job? = null
    private var receiveSocket: DatagramSocket? = null

    fun start(deviceName: String, port: Int, activeCode: String? = null) {
        currentName = deviceName
        currentPort = port
        currentCode = activeCode
        acquireMulticastLock()
        ensureResolveWorker()
        registerService(deviceName, port, activeCode)
        startDiscovery()
        startUdpLanDiscovery()
    }

    fun registerService(deviceName: String, port: Int, activeCode: String? = null) {
        currentName = deviceName
        currentPort = port
        currentCode = activeCode
        unregisterService()
        val manager = nsdManager ?: return
        val safeName = "SA_${deviceName.take(18)}_$instanceId"
        val serviceInfo = NsdServiceInfo().apply {
            serviceName = safeName
            serviceType = SERVICE_TYPE
            setPort(port)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                setAttribute("platform", "ANDROID")
                setAttribute("name", deviceName.take(28))
                setAttribute("id", instanceId)
                if (!activeCode.isNullOrBlank()) {
                    setAttribute("code", activeCode)
                }
            }
        }
        val listener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(info: NsdServiceInfo) {
                registeredServiceName = info.serviceName
            }
            override fun onRegistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {}
            override fun onServiceUnregistered(arg0: NsdServiceInfo) {
                registeredServiceName = null
            }
            override fun onUnregistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {}
        }
        registrationListener = listener
        try {
            manager.registerService(serviceInfo, NsdManager.PROTOCOL_DNS_SD, listener)
        } catch (_: Exception) {
        }
        scope.launch { sendSingleUdpBeacon() }
    }

    fun startDiscovery() {
        stopDiscovery()
        val manager = nsdManager ?: return
        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(regType: String) {}
            override fun onServiceFound(service: NsdServiceInfo) {
                if (service.serviceType != SERVICE_TYPE) return
                if (service.serviceName == registeredServiceName) return
                resolveQueue.trySend(service)
            }
            override fun onServiceLost(service: NsdServiceInfo) {
                peerMap.remove(service.serviceName)
                peerLastSeen.remove(service.serviceName)
                emitPeers()
            }
            override fun onDiscoveryStopped(serviceType: String) {}
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                stopDiscovery()
            }
            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {}
        }
        discoveryListener = listener
        try {
            manager.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener)
        } catch (_: Exception) {
        }
    }

    private fun ensureResolveWorker() {
        if (resolveWorkerJob?.isActive == true) return
        resolveWorkerJob = scope.launch {
            for (service in resolveQueue) {
                resolveSinglePeerBlocking(service)
            }
        }
    }

    @Suppress("DEPRECATION")
    private suspend fun resolveSinglePeerBlocking(service: NsdServiceInfo) {
        val manager = nsdManager ?: return
        val latch = kotlinx.coroutines.CompletableDeferred<Unit>()
        try {
            manager.resolveService(service, object : NsdManager.ResolveListener {
                override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                    latch.complete(Unit)
                }

                override fun onServiceResolved(info: NsdServiceInfo) {
                    try {
                        if (info.serviceName != registeredServiceName) {
                            val host = info.host?.hostAddress
                            val localIp = NetworkUtils.getLocalIpAddress()
                            val attrs = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) info.attributes else emptyMap()
                            val peerId = attrs["id"]?.decodeToString()
                            if (host != null && (localIp == null || host != localIp) && peerId != instanceId) {
                                val displayName = attrs["name"]?.decodeToString()
                                    ?: info.serviceName.removePrefix("SA_")
                                val platRaw = attrs["platform"]?.decodeToString()?.uppercase().orEmpty()
                                val platform = when {
                                    "IOS" in platRaw || "IPHONE" in platRaw -> DevicePlatform.APPLE_IOS
                                    "MAC" in platRaw -> DevicePlatform.APPLE_MAC
                                    "ANDROID" in platRaw -> DevicePlatform.ANDROID
                                    else -> DevicePlatform.UNKNOWN
                                }
                                val code = attrs["code"]?.decodeToString()
                                val key = host
                                peerMap[key] = NearbyPeer(
                                    id = key,
                                    name = displayName,
                                    host = host,
                                    port = info.port,
                                    platform = platform,
                                    isOfferingFiles = !code.isNullOrBlank(),
                                    activeCode = code
                                )
                                peerLastSeen[key] = System.currentTimeMillis()
                                emitPeers()
                            }
                        }
                    } finally {
                        latch.complete(Unit)
                    }
                }
            })
        } catch (_: Exception) {
            latch.complete(Unit)
        }
        latch.await()
    }

    private fun startUdpLanDiscovery() {
        if (udpReceiverJob?.isActive != true) {
            udpReceiverJob = scope.launch {
                try {
                    val sock = DatagramSocket(null).apply {
                        reuseAddress = true
                        broadcast = true
                        soTimeout = 4000
                        bind(InetSocketAddress(UDP_DISCOVERY_PORT))
                    }
                    receiveSocket = sock
                    val buf = ByteArray(1024)
                    while (isActive) {
                        try {
                            val packet = DatagramPacket(buf, buf.size)
                            sock.receive(packet)
                            val senderIp = packet.address?.hostAddress ?: continue
                            val localIp = NetworkUtils.getLocalIpAddress()
                            if (localIp != null && senderIp == localIp) continue
                            val raw = String(packet.data, 0, packet.length, Charsets.UTF_8)
                            val json = runCatching { JSONObject(raw) }.getOrNull() ?: continue
                            if (json.optString("id") == instanceId) continue
                            val name = json.optString("name", senderIp)
                            val port = json.optInt("port", LocalPortalServer.DEFAULT_PORT)
                            val code = json.optString("code").takeIf { it.isNotBlank() }
                            val platRaw = json.optString("platform", "ANDROID").uppercase()
                            val platform = runCatching { DevicePlatform.valueOf(platRaw) }.getOrDefault(DevicePlatform.ANDROID)

                            peerMap[senderIp] = NearbyPeer(
                                id = senderIp,
                                name = name,
                                host = senderIp,
                                port = port,
                                platform = platform,
                                isOfferingFiles = code != null,
                                activeCode = code
                            )
                            peerLastSeen[senderIp] = System.currentTimeMillis()
                            emitPeers()
                        } catch (_: Exception) {
                            pruneStalePeers()
                        }
                    }
                } catch (_: Exception) {
                }
            }
        }

        if (udpSenderJob?.isActive != true) {
            udpSenderJob = scope.launch {
                while (isActive) {
                    sendSingleUdpBeacon()
                    pruneStalePeers()
                    delay(1800L)
                }
            }
        }
    }

    private fun sendSingleUdpBeacon() {
        try {
            val payload = JSONObject().apply {
                put("id", instanceId)
                put("name", currentName)
                put("port", currentPort)
                put("platform", DevicePlatform.ANDROID.name)
                if (!currentCode.isNullOrBlank()) {
                    put("code", currentCode)
                }
            }.toString().toByteArray(Charsets.UTF_8)

            DatagramSocket().use { sock ->
                sock.broadcast = true
                val targets = buildSet {
                    add(InetAddress.getByName("255.255.255.255"))
                    try {
                        val interfaces = NetworkInterface.getNetworkInterfaces()
                        while (interfaces.hasMoreElements()) {
                            val iface = interfaces.nextElement()
                            if (!iface.isUp || iface.isLoopback) continue
                            for (addr in iface.interfaceAddresses) {
                                if (addr.address is Inet4Address) {
                                    addr.broadcast?.let { add(it) }
                                }
                            }
                        }
                    } catch (_: Exception) {
                    }
                }
                for (target in targets) {
                    try {
                        sock.send(DatagramPacket(payload, payload.size, target, UDP_DISCOVERY_PORT))
                    } catch (_: Exception) {
                    }
                }
            }
        } catch (_: Exception) {
        }
    }

    private fun pruneStalePeers() {
        val now = System.currentTimeMillis()
        var changed = false
        val it = peerLastSeen.entries.iterator()
        while (it.hasNext()) {
            val entry = it.next()
            if (now - entry.value > PEER_TTL_MS) {
                peerMap.remove(entry.key)
                it.remove()
                changed = true
            }
        }
        if (changed) emitPeers()
    }

    private fun acquireMulticastLock() {
        try {
            if (multicastLock == null) {
                multicastLock = wifiManager?.createMulticastLock("SendAnywhereMulticast")?.apply {
                    setReferenceCounted(false)
                }
            }
            if (multicastLock?.isHeld == false) {
                multicastLock?.acquire()
            }
        } catch (_: Exception) {
        }
    }

    private fun releaseMulticastLock() {
        try {
            if (multicastLock?.isHeld == true) {
                multicastLock?.release()
            }
        } catch (_: Exception) {
        }
    }

    private fun emitPeers() {
        _peers.value = peerMap.values.sortedBy { it.name }
    }

    fun unregisterService() {
        val manager = nsdManager ?: return
        registrationListener?.let {
            try {
                manager.unregisterService(it)
            } catch (_: Exception) {
            }
        }
        registrationListener = null
    }

    fun stopDiscovery() {
        val manager = nsdManager ?: return
        discoveryListener?.let {
            try {
                manager.stopServiceDiscovery(it)
            } catch (_: Exception) {
            }
        }
        discoveryListener = null
    }

    fun stopAll() {
        stopDiscovery()
        unregisterService()
        udpSenderJob?.cancel()
        udpSenderJob = null
        udpReceiverJob?.cancel()
        udpReceiverJob = null
        resolveWorkerJob?.cancel()
        resolveWorkerJob = null
        try {
            receiveSocket?.close()
        } catch (_: Exception) {
        }
        receiveSocket = null
        releaseMulticastLock()
        peerMap.clear()
        peerLastSeen.clear()
        _peers.value = emptyList()
    }

    companion object {
        const val SERVICE_TYPE = "_sendanywhere._tcp."
        const val UDP_DISCOVERY_PORT = 8768
        private const val PEER_TTL_MS = 10_000L
    }
}

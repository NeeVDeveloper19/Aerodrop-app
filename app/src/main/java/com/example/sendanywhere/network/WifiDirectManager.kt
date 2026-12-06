package com.example.sendanywhere.network

import android.Manifest
import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.NetworkInfo
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pDevice
import android.net.wifi.p2p.WifiP2pGroup
import android.net.wifi.p2p.WifiP2pManager
import android.net.wifi.p2p.nsd.WifiP2pDnsSdServiceInfo
import android.net.wifi.p2p.nsd.WifiP2pDnsSdServiceRequest
import android.os.Build
import android.os.Looper
import androidx.core.content.ContextCompat
import com.example.sendanywhere.model.DevicePlatform
import com.example.sendanywhere.model.NearbyPeer
import com.example.sendanywhere.model.NearbyTransport
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap

data class WifiDirectGroupInfo(
    val ssid: String,
    val passphrase: String,
    val groupOwnerIp: String = DEFAULT_GO_IP,
    val frequencyMhz: Int = 0
) {
    companion object {
        const val DEFAULT_GO_IP = "192.168.49.1"
    }
}

class WifiDirectManager(context: Context) {

    private val appContext = context.applicationContext
    private val manager = appContext.getSystemService(Context.WIFI_P2P_SERVICE) as? WifiP2pManager
    private var channel: WifiP2pManager.Channel? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _activeGroup = MutableStateFlow<WifiDirectGroupInfo?>(null)
    val activeGroup: StateFlow<WifiDirectGroupInfo?> = _activeGroup.asStateFlow()

    private val _connectedGroupOwnerIp = MutableStateFlow<String?>(null)
    val connectedGroupOwnerIp: StateFlow<String?> = _connectedGroupOwnerIp.asStateFlow()

    private val _peers = MutableStateFlow<List<NearbyPeer>>(emptyList())
    val peers: StateFlow<List<NearbyPeer>> = _peers.asStateFlow()

    private val serviceRecordMap = ConcurrentHashMap<String, Map<String, String>>()
    private val deviceMap = ConcurrentHashMap<String, WifiP2pDevice>()
    private var receiverRegistered = false
    private var localServiceInfo: WifiP2pDnsSdServiceInfo? = null
    private var serviceRequest: WifiP2pDnsSdServiceRequest? = null
    private var discoveryRefreshJob: Job? = null

    @Volatile
    private var currentDeviceName: String = NetworkUtils.getDefaultDeviceName()

    @Volatile
    private var currentPort: Int = LocalPortalServer.DEFAULT_PORT

    @Volatile
    private var currentActiveCode: String? = null

    @Volatile
    private var connectedGroupSsid: String? = null

    @Volatile
    private var pendingGroupDeferred: CompletableDeferred<WifiDirectGroupInfo?>? = null

    @Volatile
    private var pendingConnectDeferred: CompletableDeferred<String?>? = null

    private val receiver = object : BroadcastReceiver() {
        @SuppressLint("MissingPermission")
        override fun onReceive(context: Context?, intent: Intent?) {
            val action = intent?.action ?: return
            when (action) {
                WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION -> {
                    if (!hasWifiDirectPermission()) return
                    val ch = channel ?: return
                    runCatching {
                        manager?.requestPeers(ch) { list ->
                            deviceMap.clear()
                            list.deviceList.forEach { dev ->
                                deviceMap[dev.deviceAddress] = dev
                            }
                            emitPeers()
                        }
                    }
                }

                WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION -> {
                    val ch = channel ?: return
                    @Suppress("DEPRECATION")
                    val netInfo = intent.getParcelableExtra<NetworkInfo>(WifiP2pManager.EXTRA_NETWORK_INFO)
                    val isConnected = netInfo?.isConnected == true
                    if (!isConnected) {
                        _connectedGroupOwnerIp.value = null
                        connectedGroupSsid = null
                        if (hasWifiDirectPermission()) {
                            runCatching {
                                manager?.requestGroupInfo(ch) { group ->
                                    if (group == null || !group.isGroupOwner || group.networkName.isNullOrBlank()) {
                                        _activeGroup.value = null
                                    } else {
                                        handleGroupSnapshot(group)
                                    }
                                }
                            }
                        } else {
                            _activeGroup.value = null
                        }
                        return
                    }
                    if (!hasWifiDirectPermission()) return
                    runCatching {
                        manager?.requestConnectionInfo(ch) { info ->
                            val ownerIp = info?.groupOwnerAddress?.hostAddress
                            if (info?.groupFormed == true) {
                                val resolvedIp = ownerIp ?: WifiDirectGroupInfo.DEFAULT_GO_IP
                                _connectedGroupOwnerIp.value = resolvedIp
                                if (!info.isGroupOwner) {
                                    pendingConnectDeferred?.complete(resolvedIp)
                                }
                            }
                        }
                        manager?.requestGroupInfo(ch) { group ->
                            handleGroupSnapshot(group)
                        }
                    }
                }
            }
        }
    }

    fun hasWifiDirectPermission(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(
                appContext,
                Manifest.permission.NEARBY_WIFI_DEVICES
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            ContextCompat.checkSelfPermission(
                appContext,
                Manifest.permission.ACCESS_FINE_LOCATION
            ) == PackageManager.PERMISSION_GRANTED
        }
    }

    @SuppressLint("MissingPermission")
    fun start(deviceName: String, port: Int, activeCode: String? = null) {
        currentDeviceName = deviceName
        currentPort = port
        currentActiveCode = activeCode
        val mgr = manager ?: return
        if (channel == null) {
            channel = runCatching {
                mgr.initialize(appContext, Looper.getMainLooper(), null)
            }.getOrNull()
        }
        registerReceiverIfNeeded()
        if (!hasWifiDirectPermission()) return

        setupDnsSdDiscovery()
        publishLocalService()

        if (discoveryRefreshJob?.isActive != true) {
            discoveryRefreshJob = scope.launch {
                while (isActive) {
                    if (hasWifiDirectPermission()) {
                        triggerDiscoveryPass()
                    }
                    delay(12_000L)
                }
            }
        } else {
            scope.launch { triggerDiscoveryPass() }
        }
    }

    @SuppressLint("MissingPermission")
    private fun setupDnsSdDiscovery() {
        val mgr = manager ?: return
        val ch = channel ?: return
        mgr.setDnsSdResponseListeners(
            ch,
            { _, _, _ -> },
            { _, txtRecordMap, srcDevice ->
                if (txtRecordMap != null && srcDevice != null) {
                    serviceRecordMap[srcDevice.deviceAddress] = txtRecordMap
                    deviceMap[srcDevice.deviceAddress] = srcDevice
                    emitPeers()
                }
            }
        )
    }

    @SuppressLint("MissingPermission")
    private fun publishLocalService() {
        val mgr = manager ?: return
        val ch = channel ?: return
        if (!hasWifiDirectPermission()) return

        localServiceInfo?.let { prev ->
            runCatching { mgr.removeLocalService(ch, prev, null) }
        }
        val group = _activeGroup.value
        val record = HashMap<String, String>().apply {
            put("name", currentDeviceName.take(24))
            put("port", currentPort.toString())
            currentActiveCode?.takeIf { it.isNotBlank() }?.let { put("code", it) }
            if (group != null) {
                put("wdSsid", group.ssid)
                put("wdPass", group.passphrase)
            }
        }
        val info = WifiP2pDnsSdServiceInfo.newInstance(
            "AeroDrop_${currentDeviceName.take(12)}",
            DNS_SD_SERVICE_TYPE,
            record
        )
        localServiceInfo = info
        runCatching { mgr.addLocalService(ch, info, null) }
    }

    @SuppressLint("MissingPermission")
    private fun triggerDiscoveryPass() {
        val mgr = manager ?: return
        val ch = channel ?: return
        if (!hasWifiDirectPermission()) return

        serviceRequest?.let { oldReq ->
            runCatching { mgr.removeServiceRequest(ch, oldReq, null) }
        }
        val req = WifiP2pDnsSdServiceRequest.newInstance()
        serviceRequest = req
        runCatching {
            mgr.addServiceRequest(ch, req, object : WifiP2pManager.ActionListener {
                override fun onSuccess() {
                    runCatching { mgr.discoverServices(ch, null) }
                }

                override fun onFailure(reason: Int) {
                    runCatching { mgr.discoverPeers(ch, null) }
                }
            })
        }
    }

    @SuppressLint("MissingPermission")
    suspend fun ensureGroupCreated(timeoutMs: Long = 5000L): WifiDirectGroupInfo? {
        _activeGroup.value?.let { return it }
        val mgr = manager ?: return null
        if (!hasWifiDirectPermission()) return null
        if (channel == null) {
            channel = runCatching {
                mgr.initialize(appContext, Looper.getMainLooper(), null)
            }.getOrNull()
        }
        val ch = channel ?: return null
        registerReceiverIfNeeded()

        val deferred = CompletableDeferred<WifiDirectGroupInfo?>()
        pendingGroupDeferred = deferred

        fun pollGroupUntilReady() {
            scope.launch {
                repeat(12) {
                    if (deferred.isCompleted) return@launch
                    delay(280L)
                    mgr.requestGroupInfo(ch) { g -> handleGroupSnapshot(g) }
                }
            }
        }

        fun createLegacyGroup() {
            runCatching {
                mgr.createGroup(ch, object : WifiP2pManager.ActionListener {
                    override fun onSuccess() = pollGroupUntilReady()
                    override fun onFailure(reason: Int) {
                        deferred.complete(null)
                    }
                })
            }.onFailure {
                deferred.complete(null)
            }
        }

        mgr.requestGroupInfo(ch) { existing ->
            if (existing != null && existing.isGroupOwner && !existing.networkName.isNullOrBlank()) {
                handleGroupSnapshot(existing)
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val config5G = build5GhzGroupConfig()
                if (config5G != null) {
                    runCatching {
                        mgr.createGroup(ch, config5G, object : WifiP2pManager.ActionListener {
                            override fun onSuccess() = pollGroupUntilReady()
                            override fun onFailure(reason: Int) {
                                // Some Wi-Fi chips reject explicit 5GHz/SSID config; fall back seamlessly.
                                createLegacyGroup()
                            }
                        })
                    }.onFailure {
                        createLegacyGroup()
                    }
                } else {
                    createLegacyGroup()
                }
            } else {
                createLegacyGroup()
            }
        }

        val created = withTimeoutOrNull(timeoutMs) { deferred.await() }
        if (pendingGroupDeferred === deferred) pendingGroupDeferred = null
        if (created != null) {
            publishLocalService()
        }
        return created
    }

    private fun build5GhzGroupConfig(): WifiP2pConfig? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
        val tagChars = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"
        val passChars = "ABCDEFGHJKLMNPQRSTUVWXYZabcdefghjkmnpqrstuvwxyz23456789"
        val tag = "${tagChars.random()}${tagChars.random()}"
        val pass = buildString {
            repeat(12) { append(passChars.random()) }
        }
        return runCatching {
            WifiP2pConfig.Builder()
                .setNetworkName("DIRECT-$tag-AeroDrop")
                .setPassphrase(pass)
                .setGroupOperatingBand(WifiP2pConfig.GROUP_OWNER_BAND_5GHZ)
                .build()
        }.getOrNull()
    }

    @SuppressLint("MissingPermission")
    suspend fun connectWithCredentials(
        ssid: String,
        passphrase: String,
        timeoutMs: Long = 5500L
    ): String? {
        val mgr = manager ?: return null
        if (!hasWifiDirectPermission()) return null
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
        if (channel == null) {
            channel = runCatching {
                mgr.initialize(appContext, Looper.getMainLooper(), null)
            }.getOrNull()
        }
        val ch = channel ?: return null
        registerReceiverIfNeeded()

        val currentGo = _connectedGroupOwnerIp.value
        if (!currentGo.isNullOrBlank() && connectedGroupSsid == ssid) {
            return currentGo
        }
        if (!currentGo.isNullOrBlank() && connectedGroupSsid != ssid) {
            runCatching { mgr.removeGroup(ch, null) }
            _connectedGroupOwnerIp.value = null
            connectedGroupSsid = null
            delay(200L)
        }

        val deferred = CompletableDeferred<String?>()
        pendingConnectDeferred = deferred

        val config = runCatching {
            WifiP2pConfig.Builder()
                .setNetworkName(ssid)
                .setPassphrase(passphrase)
                .build()
        }.getOrNull() ?: return null

        runCatching {
            mgr.connect(ch, config, object : WifiP2pManager.ActionListener {
                override fun onSuccess() {
                    scope.launch {
                        repeat(16) {
                            if (deferred.isCompleted) return@launch
                            delay(320L)
                            mgr.requestConnectionInfo(ch) { info ->
                                if (info?.groupFormed == true) {
                                    val ip = info.groupOwnerAddress?.hostAddress
                                        ?: WifiDirectGroupInfo.DEFAULT_GO_IP
                                    _connectedGroupOwnerIp.value = ip
                                    connectedGroupSsid = ssid
                                    deferred.complete(ip)
                                }
                            }
                        }
                    }
                }

                override fun onFailure(reason: Int) {
                    deferred.complete(null)
                }
            })
        }.onFailure {
            deferred.complete(null)
        }

        val result = withTimeoutOrNull(timeoutMs) { deferred.await() }
        if (pendingConnectDeferred === deferred) pendingConnectDeferred = null
        if (result != null) {
            connectedGroupSsid = ssid
        }
        return result
    }

    @SuppressLint("MissingPermission")
    suspend fun connectToPeerAddress(deviceAddress: String, timeoutMs: Long = 10_000L): String? {
        val mgr = manager ?: return null
        if (!hasWifiDirectPermission()) return null
        val ch = channel ?: return null
        registerReceiverIfNeeded()

        val deferred = CompletableDeferred<String?>()
        pendingConnectDeferred = deferred

        val config = WifiP2pConfig().apply {
            this.deviceAddress = deviceAddress
        }
        runCatching {
            mgr.connect(ch, config, object : WifiP2pManager.ActionListener {
                override fun onSuccess() {
                    scope.launch {
                        repeat(15) {
                            if (deferred.isCompleted) return@launch
                            delay(500L)
                            mgr.requestConnectionInfo(ch) { info ->
                                if (info?.groupFormed == true) {
                                    val ip = info.groupOwnerAddress?.hostAddress
                                        ?: WifiDirectGroupInfo.DEFAULT_GO_IP
                                    _connectedGroupOwnerIp.value = ip
                                    deferred.complete(ip)
                                }
                            }
                        }
                    }
                }

                override fun onFailure(reason: Int) {
                    deferred.complete(null)
                }
            })
        }.onFailure {
            deferred.complete(null)
        }

        val result = withTimeoutOrNull(timeoutMs) { deferred.await() }
        if (pendingConnectDeferred === deferred) pendingConnectDeferred = null
        return result
    }

    @SuppressLint("MissingPermission")
    fun stopGroup() {
        val mgr = manager ?: return
        val ch = channel ?: return
        _activeGroup.value = null
        _connectedGroupOwnerIp.value = null
        runCatching { mgr.removeGroup(ch, null) }
        publishLocalService()
    }

    fun stopAll() {
        discoveryRefreshJob?.cancel()
        discoveryRefreshJob = null
        val mgr = manager
        val ch = channel
        if (mgr != null && ch != null) {
            localServiceInfo?.let { runCatching { mgr.removeLocalService(ch, it, null) } }
            serviceRequest?.let { runCatching { mgr.removeServiceRequest(ch, it, null) } }
            runCatching { mgr.stopPeerDiscovery(ch, null) }
            runCatching { mgr.removeGroup(ch, null) }
        }
        unregisterReceiverIfNeeded()
        _activeGroup.value = null
        _connectedGroupOwnerIp.value = null
        serviceRecordMap.clear()
        deviceMap.clear()
        _peers.value = emptyList()
    }

    private fun handleGroupSnapshot(group: WifiP2pGroup?) {
        if (group == null) return
        val ssid = group.networkName.orEmpty()
        val pass = group.passphrase.orEmpty()
        val freq = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) group.frequency else 0
        if (group.isGroupOwner && ssid.isNotBlank() && pass.isNotBlank()) {
            val info = WifiDirectGroupInfo(
                ssid = ssid,
                passphrase = pass,
                groupOwnerIp = WifiDirectGroupInfo.DEFAULT_GO_IP,
                frequencyMhz = freq
            )
            _activeGroup.value = info
            pendingGroupDeferred?.complete(info)
        }
    }

    private fun emitPeers() {
        val result = serviceRecordMap.entries.mapNotNull { (address, txt) ->
            val name = txt["name"]?.takeIf { it.isNotBlank() }
                ?: deviceMap[address]?.deviceName
                ?: return@mapNotNull null
            val port = txt["port"]?.toIntOrNull() ?: LocalPortalServer.DEFAULT_PORT
            val code = txt["code"]?.takeIf { it.length == 6 }
            val wdSsid = txt["wdSsid"]?.takeIf { it.isNotBlank() }
            val wdPass = txt["wdPass"]?.takeIf { it.isNotBlank() }
            NearbyPeer(
                id = "wd_$address",
                name = name,
                host = WifiDirectGroupInfo.DEFAULT_GO_IP,
                port = port,
                platform = DevicePlatform.ANDROID,
                isOfferingFiles = code != null,
                activeCode = code,
                signalStrength = 96,
                transport = NearbyTransport.WIFI_DIRECT,
                wifiDirectSsid = wdSsid,
                wifiDirectPass = wdPass,
                deviceAddress = address
            )
        }
        _peers.value = result.sortedBy { it.name }
    }

    private fun registerReceiverIfNeeded() {
        if (receiverRegistered) return
        val filter = IntentFilter().apply {
            addAction(WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION)
            addAction(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION)
            addAction(WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION)
        }
        runCatching {
            ContextCompat.registerReceiver(
                appContext,
                receiver,
                filter,
                ContextCompat.RECEIVER_NOT_EXPORTED
            )
            receiverRegistered = true
        }
    }

    private fun unregisterReceiverIfNeeded() {
        if (!receiverRegistered) return
        runCatching { appContext.unregisterReceiver(receiver) }
        receiverRegistered = false
    }

    companion object {
        const val DNS_SD_SERVICE_TYPE = "_aerodrop_wd._tcp"
    }
}

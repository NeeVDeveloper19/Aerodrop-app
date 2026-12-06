package com.example.sendanywhere.viewmodel

import android.app.Application
import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.sendanywhere.model.ActiveTransferSession
import com.example.sendanywhere.model.DevicePlatform
import com.example.sendanywhere.model.FormatUtils
import com.example.sendanywhere.model.HistoryFileItem
import com.example.sendanywhere.model.IncomingTransferOffer
import com.example.sendanywhere.model.NearbyPeer
import com.example.sendanywhere.model.RelayTransportMode
import com.example.sendanywhere.model.RemoteFileDescriptor
import com.example.sendanywhere.model.SelectedFileItem
import com.example.sendanywhere.model.ShareMode
import com.example.sendanywhere.model.TransferHistoryItem
import com.example.sendanywhere.model.TransferState
import com.example.sendanywhere.network.LocalPortalServer
import com.example.sendanywhere.network.NetworkUtils
import com.example.sendanywhere.network.NsdDiscoveryManager
import com.example.sendanywhere.network.OfferCancelledException
import com.example.sendanywhere.network.StunProbe
import com.example.sendanywhere.network.UpnpPortMapper
import com.example.sendanywhere.network.ZeroWaitRelayClient
import com.example.sendanywhere.service.TransferForegroundService
import com.example.sendanywhere.service.TransferNotificationManager
import com.example.sendanywhere.ui.theme.AppThemeMode
import com.example.sendanywhere.utils.FileStorageHelper
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

enum class MainTab(val label: String) {
    SEND("Send"),
    RECEIVE("Receive"),
    HISTORY("Activity")
}

data class TransferUiState(
    val selectedTab: MainTab = MainTab.SEND,
    val shareMode: ShareMode = ShareMode.ANYWHERE,
    val themeMode: AppThemeMode = AppThemeMode.DARK,
    val deviceName: String = NetworkUtils.getDefaultDeviceName(),
    val relayServerUrl: String = "",
    val isTestingRelay: Boolean = false,
    val relayTestStatus: String? = null,
    val localIpAddress: String? = null,
    val portalPort: Int = LocalPortalServer.DEFAULT_PORT,
    val isWifiConnected: Boolean = false,
    val selectedFiles: List<SelectedFileItem> = emptyList(),
    val preStagedBytes: Long = 0L,
    val preStageTotalBytes: Long = 0L,
    val isPreStaging: Boolean = false,
    val activeSession: ActiveTransferSession? = null,
    val pendingIncomingOffer: IncomingTransferOffer? = null,
    val pendingOfferTransport: RelayTransportMode = RelayTransportMode.LOCAL_WIFI_PORTAL,
    val nearbyPeers: List<NearbyPeer> = emptyList(),
    val receiveCodeInput: String = "",
    val isLookingUpCode: Boolean = false,
    val history: List<TransferHistoryItem> = emptyList(),
    val snackbarMessage: String? = null,
    val showCrossPlatformSheet: Boolean = false
) {
    val webPortalBaseUrl: String
        get() = localIpAddress?.let { "http://$it:$portalPort" } ?: "Connect to Wi-Fi / Hotspot"

    val isGlobalRelayConfigured: Boolean
        get() = NetworkUtils.resolveEffectiveRelayUrl(relayServerUrl).isNotBlank()
}

class TransferViewModel(application: Application) : AndroidViewModel(application) {

    private val appContext = application.applicationContext
    private val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val _selectedTab = MutableStateFlow(MainTab.SEND)
    val selectedTab: StateFlow<MainTab> = _selectedTab.asStateFlow()

    private val _uiState = MutableStateFlow(
        TransferUiState(
            themeMode = runCatching {
                AppThemeMode.valueOf(prefs.getString(KEY_THEME, AppThemeMode.DARK.name) ?: AppThemeMode.DARK.name)
            }.getOrDefault(AppThemeMode.DARK),
            deviceName = prefs.getString(KEY_DEVICE_NAME, null)
                ?.takeIf { it.isNotBlank() }
                ?: NetworkUtils.getDefaultDeviceName(),
            relayServerUrl = prefs.getString(KEY_RELAY_URL, "").orEmpty(),
            history = loadHistoryFromPrefs()
        )
    )
    val uiState: StateFlow<TransferUiState> = _uiState.asStateFlow()

    private val nsdManager = NsdDiscoveryManager(appContext)
    private val relayClient = ZeroWaitRelayClient(appContext, viewModelScope)
    private val connectivityManager =
        appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
    private var networkCallbackRegistered = false

    @Volatile
    private var outgoingStartedAtMs: Long = 0L

    @Volatile
    private var fastestResolvedRelay: String? = null

    @Volatile
    private var pendingUploadDecision: CompletableDeferred<Boolean>? = null

    private var activeReceiveJob: Job? = null
    private var networkRefreshJob: Job? = null

    @Volatile
    private var activeIncomingSourceUrl: String? = null

    @Volatile
    private var draftShareCode: String? = null

    @Volatile
    private var activeIncomingOffer: IncomingTransferOffer? = null

    @Volatile
    private var pendingDirectUpgradeOffer: IncomingTransferOffer? = null

    private var directUpgradeProbeJob: Job? = null

    @Volatile
    private var lastTransportSignature: String = ""

    @Volatile
    private var lastLinkSignature: String = ""

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            scheduleNetworkRefresh()
        }

        override fun onLost(network: Network) {
            scheduleNetworkRefresh()
        }

        override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
            val sig = buildString {
                append(network.networkHandle)
                append(':')
                append(networkCapabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI))
                append(':')
                append(networkCapabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR))
                append(':')
                append(networkCapabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET))
            }
            if (sig != lastTransportSignature) {
                lastTransportSignature = sig
                scheduleNetworkRefresh()
            }
        }

        override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
            val addrs = linkProperties.linkAddresses.joinToString(",") { it.address?.hostAddress.orEmpty() }
            val sig = "${network.networkHandle}:${linkProperties.interfaceName}:$addrs"
            if (sig != lastLinkSignature) {
                lastLinkSignature = sig
                scheduleNetworkRefresh()
            }
        }
    }

    private val localServer: LocalPortalServer = LocalPortalServer(
        context = appContext,
        deviceNameProvider = { _uiState.value.deviceName },
        onReceiverAccepted = { code, platform ->
            if (outgoingStartedAtMs == 0L) outgoingStartedAtMs = System.currentTimeMillis()
            val current = _uiState.value.activeSession
            if (current != null && current.isSender && current.code6Digit == code) {
                _uiState.update {
                    it.copy(
                        activeSession = current.copy(
                            state = TransferState.STREAMING,
                            peerPlatform = platform,
                            peerName = platform.label,
                            statusMessage = "Streaming live to ${platform.label}..."
                        )
                    )
                }
                TransferForegroundService.updateProgress(
                    appContext,
                    "Streaming to ${platform.label}",
                    "0% • Preparing live stream...",
                    0,
                    indeterminate = true
                )
            }
        },
        onOutgoingProgress = { transferred, speed ->
            _uiState.update { state ->
                val session = state.activeSession ?: return@update state
                val eta = FormatUtils.computeEtaSeconds(session.totalBytes, transferred, speed)
                val pct = if (session.totalBytes > 0) ((transferred * 100) / session.totalBytes).toInt() else 0
                TransferForegroundService.updateProgress(
                    appContext,
                    "Sending ${session.files.size} file(s)",
                    "$pct% • ${FormatUtils.formatSpeed(speed)} • ${FormatUtils.formatEta(eta)}",
                    pct
                )
                state.copy(
                    activeSession = session.copy(
                        state = TransferState.STREAMING,
                        transferredBytes = transferred,
                        speedBytesPerSec = speed,
                        etaSeconds = eta
                    )
                )
            }
        },
        onOutgoingCompleted = {
            TransferForegroundService.stop(appContext)
            relayClient.cancelActive(notifyPeer = false)
            draftShareCode = null
            var completedSession: ActiveTransferSession? = null
            val elapsedMs = if (outgoingStartedAtMs > 0L) (System.currentTimeMillis() - outgoingStartedAtMs).coerceAtLeast(1L) else 0L
            outgoingStartedAtMs = 0L
            _uiState.update { state ->
                val session = state.activeSession ?: return@update state
                completedSession = session
                val avgSpeed = if (elapsedMs > 0L) (session.totalBytes * 1000L) / elapsedMs else 0L
                val historyFiles = session.files.map { f ->
                    HistoryFileItem(
                        name = f.name,
                        sizeBytes = f.sizeBytes,
                        mimeType = f.mimeType,
                        savedUri = null
                    )
                }
                val historyItem = TransferHistoryItem(
                    id = UUID.randomUUID().toString(),
                    primaryFileName = session.files.firstOrNull()?.name ?: "Files",
                    fileCount = session.files.size,
                    totalBytes = session.totalBytes,
                    isSent = true,
                    mode = session.shareMode,
                    peerName = session.peerName.ifBlank { session.peerPlatform.label },
                    peerPlatform = session.peerPlatform,
                    timestampMillis = System.currentTimeMillis(),
                    avgSpeedBytesPerSec = avgSpeed,
                    files = historyFiles
                )
                val updatedHistory = (listOf(historyItem) + state.history).take(MAX_HISTORY_ITEMS)
                saveHistoryToPrefs(updatedHistory)
                state.copy(
                    preStagedBytes = 0L,
                    preStageTotalBytes = 0L,
                    isPreStaging = false,
                    activeSession = session.copy(
                        state = TransferState.COMPLETED,
                        transferredBytes = session.totalBytes,
                        speedBytesPerSec = 0L,
                        etaSeconds = 0L,
                        statusMessage = "Streamed directly with zero cloud wait!"
                    ),
                    history = updatedHistory
                )
            }
            completedSession?.let { s ->
                TransferNotificationManager.showTransferCompletedNotification(
                    context = appContext,
                    isSender = true,
                    primaryFileName = s.files.firstOrNull()?.name ?: "Files",
                    fileCount = s.files.size,
                    totalBytes = s.totalBytes
                )
            }
        },
        onIncomingOfferDecision = { offer ->
            val deferred = CompletableDeferred<Boolean>()
            pendingUploadDecision = deferred
            TransferNotificationManager.showIncomingOfferNotification(appContext, offer)
            _uiState.update {
                it.copy(
                    pendingIncomingOffer = offer,
                    pendingOfferTransport = RelayTransportMode.LOCAL_WIFI_PORTAL
                )
            }
            deferred.await()
        },
        onIncomingPeerPushOffer = { offer ->
            TransferNotificationManager.showIncomingOfferNotification(appContext, offer)
            _uiState.update {
                it.copy(
                    pendingIncomingOffer = offer,
                    pendingOfferTransport = RelayTransportMode.LOCAL_WIFI_PORTAL
                )
            }
        },
        onIncomingStreamStarted = { offer ->
            TransferNotificationManager.dismissIncomingOfferNotification(appContext)
            _uiState.update {
                it.copy(
                    activeSession = ActiveTransferSession(
                        sessionId = offer.offerId,
                        code6Digit = offer.code,
                        shareMode = offer.mode,
                        transportMode = RelayTransportMode.LOCAL_WIFI_PORTAL,
                        isSender = false,
                        files = offer.files,
                        totalBytes = offer.totalBytes,
                        state = TransferState.STREAMING,
                        peerName = offer.senderName,
                        peerPlatform = offer.senderPlatform,
                        statusMessage = "Downloading live from ${offer.senderName}..."
                    )
                )
            }
            TransferForegroundService.updateProgress(
                appContext,
                "Receiving from ${offer.senderName}",
                "0% • Starting live download...",
                0,
                indeterminate = true
            )
        },
        onIncomingStreamProgress = { transferred, total, speed ->
            _uiState.update { state ->
                val session = state.activeSession ?: return@update state
                val effectiveTotal = total.coerceAtLeast(session.totalBytes)
                val eta = FormatUtils.computeEtaSeconds(effectiveTotal, transferred, speed)
                val pct = if (effectiveTotal > 0) ((transferred * 100) / effectiveTotal).toInt() else 0
                TransferForegroundService.updateProgress(
                    appContext,
                    "Receiving from ${session.peerName}",
                    "$pct% • ${FormatUtils.formatSpeed(speed)} • ${FormatUtils.formatEta(eta)}",
                    pct
                )
                state.copy(
                    activeSession = session.copy(
                        totalBytes = effectiveTotal,
                        transferredBytes = transferred,
                        speedBytesPerSec = speed,
                        etaSeconds = eta
                    )
                )
            }
        },
        onIncomingStreamCompleted = { offer, savedUris, avgSpeed ->
            TransferForegroundService.stop(appContext)
            val primaryName = offer.files.firstOrNull()?.name ?: "Received File"
            val primaryMime = offer.files.firstOrNull()?.mimeType ?: "*/*"
            TransferNotificationManager.showTransferCompletedNotification(
                context = appContext,
                isSender = false,
                primaryFileName = primaryName,
                fileCount = offer.files.size,
                totalBytes = offer.totalBytes,
                savedUri = savedUris.firstOrNull(),
                mimeType = primaryMime
            )
            val historyFiles = offer.files.mapIndexed { idx, f ->
                HistoryFileItem(
                    name = f.name,
                    sizeBytes = f.sizeBytes,
                    mimeType = f.mimeType,
                    savedUri = savedUris.getOrNull(idx)
                )
            }
            val savedSnack = if (offer.files.size > 1) {
                "Saved ${offer.files.size} files to Downloads/AeroDrop"
            } else {
                "Saved $primaryName to Downloads/AeroDrop"
            }
            _uiState.update { state ->
                val historyItem = TransferHistoryItem(
                    id = UUID.randomUUID().toString(),
                    primaryFileName = primaryName,
                    fileCount = offer.files.size,
                    totalBytes = offer.totalBytes,
                    isSent = false,
                    mode = offer.mode,
                    peerName = offer.senderName,
                    peerPlatform = offer.senderPlatform,
                    timestampMillis = System.currentTimeMillis(),
                    avgSpeedBytesPerSec = avgSpeed,
                    savedUri = savedUris.firstOrNull(),
                    mimeType = primaryMime,
                    files = historyFiles
                )
                val updatedHistory = (listOf(historyItem) + state.history).take(MAX_HISTORY_ITEMS)
                saveHistoryToPrefs(updatedHistory)
                state.copy(
                    activeSession = state.activeSession?.copy(
                        state = TransferState.COMPLETED,
                        transferredBytes = state.activeSession.totalBytes,
                        speedBytesPerSec = 0L,
                        savedFileUris = savedUris,
                        statusMessage = "Saved to Downloads/AeroDrop"
                    ),
                    history = updatedHistory,
                    snackbarMessage = savedSnack
                )
            }
        },
        onIncomingStreamFailed = { msg ->
            TransferForegroundService.stop(appContext)
            _uiState.update { state ->
                state.copy(
                    activeSession = state.activeSession?.copy(
                        state = TransferState.FAILED,
                        errorMessage = msg
                    ),
                    snackbarMessage = msg
                )
            }
        },
        onTransferCancelledByPeer = { code ->
            val current = _uiState.value.activeSession
            if (current != null &&
                current.isSender &&
                current.code6Digit == code &&
                current.state != TransferState.COMPLETED
            ) {
                outgoingStartedAtMs = 0L
                TransferForegroundService.stop(appContext)
                localServer.clearOfferedFiles()
                relayClient.cancelActive(notifyPeer = false)
                nsdManager.registerService(_uiState.value.deviceName, _uiState.value.portalPort, null)
                _uiState.update {
                    it.copy(
                        activeSession = null,
                        snackbarMessage = "Receiver cancelled the transfer."
                    )
                }
            }
        }
    )

    init {
        TransferNotificationManager.ensureChannels(appContext)
        TransferForegroundService.onCancelRequested = { cancelOrResetSession() }
        relayClient.onOfferRevoked = { reason ->
            if (_uiState.value.pendingIncomingOffer != null && _uiState.value.activeSession == null) {
                TransferNotificationManager.dismissIncomingOfferNotification(appContext)
                _uiState.update {
                    it.copy(
                        pendingIncomingOffer = null,
                        snackbarMessage = reason
                    )
                }
            }
        }
        relayClient.onDirectUrlsAvailable = { urls ->
            handleDirectUrlsDiscovered(urls)
        }
        startNetworking()
        runCatching {
            connectivityManager?.registerDefaultNetworkCallback(networkCallback)
            networkCallbackRegistered = true
        }
        viewModelScope.launch {
            nsdManager.peers.collect { peers ->
                _uiState.update { it.copy(nearbyPeers = peers) }
                if (peers.isNotEmpty()) {
                    val active = _uiState.value.activeSession
                    val pending = _uiState.value.pendingIncomingOffer
                    val code = when {
                        active != null && !active.isSender && active.transportMode == RelayTransportMode.CLOUD_P2P_RELAY -> active.code6Digit
                        pending != null && _uiState.value.pendingOfferTransport == RelayTransportMode.CLOUD_P2P_RELAY -> pending.code
                        else -> null
                    }
                    if (code != null) {
                        val peerUrls = peers.sortedByDescending { it.activeCode == code }
                            .map { "http://${it.host}:${it.port}" }
                        handleDirectUrlsDiscovered(peerUrls)
                    }
                }
            }
        }
    }

    fun startNetworking() {
        viewModelScope.launch {
            val (port, ip, wifi) = withContext(Dispatchers.IO) {
                val startedPort = localServer.startServer()
                val localIp = NetworkUtils.getLocalIpAddress()
                val wifiConnected = NetworkUtils.isLanOrHotspotAvailable(appContext, localIp)
                Triple(startedPort, localIp, wifiConnected)
            }
            _uiState.update {
                it.copy(
                    portalPort = port,
                    localIpAddress = ip,
                    isWifiConnected = wifi
                )
            }
            nsdManager.start(_uiState.value.deviceName, port, _uiState.value.activeSession?.code6Digit)
            val candidates = NetworkUtils.resolveCandidateRelayUrls(_uiState.value.relayServerUrl)
            relayClient.prewarmRelays(candidates) { best ->
                fastestResolvedRelay = best.wsUrl
            }
        }
    }

    private fun scheduleNetworkRefresh() {
        networkRefreshJob?.cancel()
        networkRefreshJob = viewModelScope.launch {
            delay(350L)
            refreshNetwork(forceReconnect = true)
        }
    }

    fun refreshNetwork(forceReconnect: Boolean = false) {
        viewModelScope.launch {
            val (ip, wifi, ipv6) = withContext(Dispatchers.IO) {
                val localIp = NetworkUtils.getLocalIpAddress()
                val lan = NetworkUtils.isLanOrHotspotAvailable(appContext, localIp)
                val globalV6 = NetworkUtils.getGlobalIpv6Address()
                Triple(localIp, lan, globalV6)
            }
            _uiState.update {
                it.copy(
                    localIpAddress = ip,
                    isWifiConnected = wifi
                )
            }
            val active = _uiState.value.activeSession
            nsdManager.start(_uiState.value.deviceName, _uiState.value.portalPort, active?.code6Digit)
            val candidates = NetworkUtils.resolveCandidateRelayUrls(_uiState.value.relayServerUrl)
            relayClient.prewarmRelays(candidates) { best ->
                fastestResolvedRelay = best.wsUrl
            }

            if (forceReconnect && active != null && active.isSender &&
                active.state != TransferState.COMPLETED && active.state != TransferState.FAILED
            ) {
                val port = _uiState.value.portalPort
                val isAnywhere = active.shareMode == ShareMode.ANYWHERE
                val directUrls = buildList {
                    if (!ip.isNullOrBlank()) add("http://$ip:$port")
                    if (isAnywhere && !ipv6.isNullOrBlank()) add("http://[$ipv6]:$port")
                }.distinct()
                if (active.state == TransferState.WAITING_FOR_RECEIVER) {
                    val effectiveRelay = resolveEffectiveRelayUrl()
                    val relayWebUrl = NetworkUtils.relayWsToWebUrl(effectiveRelay, active.code6Digit)
                    val localUrl = ip?.let { "http://$it:$port/?code=${active.code6Digit}" } ?: ""
                    val updatedShare = NetworkUtils.buildSmartShareLink(active.code6Digit, relayWebUrl, directUrls)
                    _uiState.update { s ->
                        val cur = s.activeSession
                        if (cur != null && cur.isSender && cur.code6Digit == active.code6Digit &&
                            cur.state == TransferState.WAITING_FOR_RECEIVER
                        ) {
                            s.copy(
                                activeSession = cur.copy(
                                    localPortalUrl = relayWebUrl ?: localUrl,
                                    universalShareUrl = updatedShare
                                )
                            )
                        } else {
                            s
                        }
                    }
                }
                if (directUrls.isNotEmpty()) {
                    relayClient.updateDirectUrls(active.code6Digit, directUrls)
                }
                relayClient.reconnectSenderOnNetworkSwitch()
            } else if (forceReconnect && wifi) {
                val candidateUrls = buildList {
                    activeIncomingOffer?.directUrls?.let { addAll(it) }
                    _uiState.value.pendingIncomingOffer?.directUrls?.let { addAll(it) }
                    _uiState.value.nearbyPeers.forEach { add("http://${it.host}:${it.port}") }
                }.distinct()
                if (candidateUrls.isNotEmpty()) {
                    handleDirectUrlsDiscovered(candidateUrls)
                }
            }
        }
    }

    private fun handleDirectUrlsDiscovered(urls: List<String>) {
        if (urls.isEmpty()) return
        val pending = _uiState.value.pendingIncomingOffer
        val active = _uiState.value.activeSession
        val targetCode = when {
            active != null && !active.isSender &&
                active.state == TransferState.STREAMING &&
                active.transportMode == RelayTransportMode.CLOUD_P2P_RELAY -> active.code6Digit
            pending != null && active == null &&
                _uiState.value.pendingOfferTransport == RelayTransportMode.CLOUD_P2P_RELAY -> pending.code
            else -> return
        }

        directUpgradeProbeJob?.cancel()
        directUpgradeProbeJob = viewModelScope.launch {
            val directMatch = probeFirstReachableDirectOffer(urls, targetCode, timeoutMs = 700L)
                ?: return@launch

            val currentPending = _uiState.value.pendingIncomingOffer
            val currentActive = _uiState.value.activeSession
            if (currentPending != null && currentActive == null && currentPending.code == targetCode) {
                _uiState.update {
                    it.copy(
                        pendingIncomingOffer = directMatch.copy(
                            mode = currentPending.mode,
                            directUrls = (currentPending.directUrls + urls).distinct()
                        ),
                        pendingOfferTransport = RelayTransportMode.LOCAL_WIFI_PORTAL
                    )
                }
                return@launch
            }

            if (currentActive != null && !currentActive.isSender &&
                currentActive.code6Digit == targetCode &&
                currentActive.state == TransferState.STREAMING &&
                currentActive.transportMode == RelayTransportMode.CLOUD_P2P_RELAY
            ) {
                val remainingBytes = (currentActive.totalBytes - currentActive.transferredBytes).coerceAtLeast(0L)
                if (currentActive.files.size > 1 || remainingBytes > 4L * 1024L * 1024L) {
                    pendingDirectUpgradeOffer = directMatch.copy(
                        mode = currentActive.shareMode,
                        directUrls = urls
                    )
                    relayClient.cancelActive(notifyPeer = false, closeCode = 4000)
                }
            }
        }
    }

    fun selectTab(tab: MainTab) {
        _selectedTab.value = tab
    }

    fun selectShareMode(mode: ShareMode) {
        val current = _uiState.value.activeSession
        _uiState.update { it.copy(shareMode = mode) }

        if (current == null) {
            if (mode == ShareMode.NEARBY) {
                clearDraftPreStage()
            } else {
                maybeStartOrUpdateDraftPreStage()
            }
            return
        }

        when (current.state) {
            TransferState.COMPLETED,
            TransferState.FAILED,
            TransferState.CANCELLED -> {
                cancelOrResetSession()
                if (mode == ShareMode.ANYWHERE && _uiState.value.selectedFiles.isNotEmpty()) {
                    maybeStartOrUpdateDraftPreStage()
                }
            }
            TransferState.WAITING_FOR_RECEIVER -> {
                if (current.isSender && current.shareMode != mode) {
                    val codeToKeep = current.code6Digit
                    localServer.clearOfferedFiles()
                    relayClient.cancelActive(notifyPeer = true)
                    startSendSession(reuseCode = codeToKeep)
                }
            }
            else -> Unit
        }
    }

    fun setThemeMode(mode: AppThemeMode) {
        prefs.edit().putString(KEY_THEME, mode.name).apply()
        _uiState.update { it.copy(themeMode = mode) }
    }

    fun updateDeviceName(name: String) {
        val clean = name.trim().ifBlank { NetworkUtils.getDefaultDeviceName() }
        prefs.edit().putString(KEY_DEVICE_NAME, clean).apply()
        _uiState.update { it.copy(deviceName = clean) }
        nsdManager.registerService(clean, _uiState.value.portalPort, _uiState.value.activeSession?.code6Digit)
    }

    fun updateRelayServerUrl(url: String) {
        val normalized = NetworkUtils.normalizeRelayUrlList(url)
        fastestResolvedRelay = null
        prefs.edit().putString(KEY_RELAY_URL, normalized).apply()
        _uiState.update { it.copy(relayServerUrl = normalized, relayTestStatus = null) }
        val candidates = NetworkUtils.resolveCandidateRelayUrls(normalized)
        relayClient.prewarmRelays(candidates) { best ->
            fastestResolvedRelay = best.wsUrl
        }
    }

    fun testRelayConnection(rawUrl: String) {
        val normalizedList = NetworkUtils.normalizeRelayUrlList(rawUrl)
        val targets = NetworkUtils.resolveCandidateRelayUrls(normalizedList)
        if (normalizedList.isBlank() && targets.isEmpty()) {
            _uiState.update { it.copy(relayTestStatus = "Enter a wss:// relay URL to test.") }
            return
        }
        viewModelScope.launch {
            val probeTargets = if (normalizedList.isNotBlank()) {
                normalizedList.split(',').map { it.trim() }.filter { it.isNotBlank() }
            } else {
                targets
            }
            _uiState.update {
                it.copy(
                    isTestingRelay = true,
                    relayTestStatus = "Testing ${probeTargets.size} relay server(s)..."
                )
            }
            if (probeTargets.size > 1) {
                val best = relayClient.selectFastestRelay(probeTargets, probeTimeoutMs = 8000L)
                if (best != null) {
                    fastestResolvedRelay = best.wsUrl
                    prefs.edit().putString(KEY_RELAY_URL, normalizedList).apply()
                    val pipeTag = if (best.supportsPipe) "6x Pipe" else "WebSocket"
                    _uiState.update {
                        it.copy(
                            relayServerUrl = normalizedList,
                            isTestingRelay = false,
                            relayTestStatus = "Connected • Fastest: ${best.wsUrl} (${best.latencyMs}ms, $pipeTag)"
                        )
                    }
                } else {
                    _uiState.update {
                        it.copy(
                            isTestingRelay = false,
                            relayTestStatus = "Failed: None of the ${probeTargets.size} relays responded."
                        )
                    }
                }
            } else {
                val single = probeTargets.first()
                val result = relayClient.testRelayConnection(single)
                result.fold(
                    onSuccess = { latencyMs ->
                        fastestResolvedRelay = single
                        if (normalizedList.isNotBlank()) {
                            prefs.edit().putString(KEY_RELAY_URL, normalizedList).apply()
                        }
                        _uiState.update {
                            it.copy(
                                relayServerUrl = normalizedList,
                                isTestingRelay = false,
                                relayTestStatus = "Connected • ${latencyMs}ms latency (saved!)"
                            )
                        }
                    },
                    onFailure = { err ->
                        _uiState.update {
                            it.copy(
                                isTestingRelay = false,
                                relayTestStatus = "Failed: ${err.message ?: "Could not reach relay"}"
                            )
                        }
                    }
                )
            }
        }
    }

    fun toggleCrossPlatformSheet(show: Boolean) {
        _uiState.update { it.copy(showCrossPlatformSheet = show) }
    }

    fun clearSnackbar() {
        _uiState.update { it.copy(snackbarMessage = null) }
    }

    private fun resolveEffectiveRelayUrl(): String {
        val candidateRelays = NetworkUtils.resolveCandidateRelayUrls(_uiState.value.relayServerUrl)
        return fastestResolvedRelay?.takeIf { it in candidateRelays }
            ?: candidateRelays.firstOrNull().orEmpty()
    }

    private fun clearDraftPreStage() {
        draftShareCode = null
        relayClient.cancelDraftPreStage()
        _uiState.update {
            it.copy(
                preStagedBytes = 0L,
                preStageTotalBytes = 0L,
                isPreStaging = false
            )
        }
    }

    private fun maybeStartOrUpdateDraftPreStage() {
        val state = _uiState.value
        if (state.activeSession != null || state.shareMode != ShareMode.ANYWHERE) {
            return
        }
        val files = state.selectedFiles
        if (files.isEmpty()) {
            clearDraftPreStage()
            return
        }
        val effectiveRelay = resolveEffectiveRelayUrl()
        if (effectiveRelay.isBlank()) return
        val code = draftShareCode ?: NetworkUtils.generate6DigitCode().also { draftShareCode = it }
        val targetTotal = files.sumOf { it.sizeBytes }.coerceAtMost(32L * 1024L * 1024L)
        if (targetTotal <= 0L) return

        val directUrls = listOfNotNull(state.localIpAddress?.let { "http://$it:${state.portalPort}" })
        _uiState.update {
            it.copy(
                preStageTotalBytes = targetTotal,
                isPreStaging = true
            )
        }
        relayClient.startDraftPreStage(
            relayUrl = effectiveRelay,
            code = code,
            senderName = state.deviceName,
            files = files,
            directUrls = directUrls,
            onPreStageProgress = { uploaded, target ->
                _uiState.update { s ->
                    if (s.selectedFiles.isEmpty() || s.shareMode != ShareMode.ANYWHERE) s
                    else s.copy(
                        preStagedBytes = uploaded.coerceAtMost(target),
                        preStageTotalBytes = target,
                        isPreStaging = uploaded < target
                    )
                }
            }
        )
    }

    fun addSelectedUris(uris: List<Uri>) {
        if (uris.isEmpty()) return
        viewModelScope.launch {
            val resolved = FileStorageHelper.resolveSelectedFiles(appContext, uris)
            if (resolved.isEmpty()) {
                _uiState.update { it.copy(snackbarMessage = "Could not read selected file(s).") }
                return@launch
            }
            _uiState.update { state ->
                val existingUris = state.selectedFiles.map { it.uri }.toSet()
                val merged = state.selectedFiles + resolved.filterNot { it.uri in existingUris }
                state.copy(selectedFiles = merged)
            }
            maybeStartOrUpdateDraftPreStage()
        }
    }

    fun removeSelectedFile(id: String) {
        _uiState.update { state ->
            state.copy(selectedFiles = state.selectedFiles.filterNot { it.id == id })
        }
        maybeStartOrUpdateDraftPreStage()
    }

    fun clearSelectedFiles() {
        _uiState.update { it.copy(selectedFiles = emptyList()) }
        clearDraftPreStage()
    }

    fun startSendSession(reuseCode: String? = null) {
        val files = _uiState.value.selectedFiles
        if (files.isEmpty()) {
            _uiState.update { it.copy(snackbarMessage = "Pick at least one file to stream.") }
            return
        }
        val isAnywhere = _uiState.value.shareMode == ShareMode.ANYWHERE
        val code = reuseCode ?: draftShareCode ?: NetworkUtils.generate6DigitCode()
        draftShareCode = null
        if (!isAnywhere) {
            relayClient.cancelDraftPreStage()
            _uiState.update {
                it.copy(preStagedBytes = 0L, preStageTotalBytes = 0L, isPreStaging = false)
            }
        }
        val cachedIp = _uiState.value.localIpAddress
        val port = _uiState.value.portalPort
        val initialDirectUrls = buildList {
            if (!cachedIp.isNullOrBlank()) add("http://$cachedIp:$port")
        }
        val localUrl = cachedIp?.let { "http://$it:$port/?code=$code" } ?: ""
        val effectiveRelayUrl = resolveEffectiveRelayUrl()
        val relayWebUrl = NetworkUtils.relayWsToWebUrl(effectiveRelayUrl, code)
        val smartShareUrl = NetworkUtils.buildSmartShareLink(code, relayWebUrl, initialDirectUrls)
        val totalBytes = files.sumOf { it.sizeBytes }
        val descriptors = files.mapIndexed { idx, f ->
            RemoteFileDescriptor(idx, f.name, f.sizeBytes, f.mimeType)
        }

        localServer.setOfferedFiles(code, files)
        nsdManager.registerService(_uiState.value.deviceName, port, code)

        val hasRelay = effectiveRelayUrl.isNotBlank()
        val initialTransport = when {
            !isAnywhere -> RelayTransportMode.LOCAL_WIFI_PORTAL
            hasRelay -> RelayTransportMode.CLOUD_P2P_RELAY
            localUrl.isNotBlank() -> RelayTransportMode.LOCAL_WIFI_PORTAL
            else -> RelayTransportMode.ON_DEVICE_LOOPBACK
        }
        val initialStatus = when {
            !isAnywhere -> "Ready on Wi-Fi / Hotspot • Share key $code or QR"
            hasRelay -> "Live stream ready • Share key $code or link anywhere"
            localUrl.isNotBlank() -> "Direct link & key $code ready • Checking router P2P..."
            else -> "Key $code ready • Share link or connect Wi-Fi / Hotspot"
        }

        _uiState.update {
            it.copy(
                activeSession = ActiveTransferSession(
                    sessionId = UUID.randomUUID().toString(),
                    code6Digit = code,
                    shareMode = it.shareMode,
                    transportMode = initialTransport,
                    isSender = true,
                    files = descriptors,
                    totalBytes = totalBytes,
                    state = TransferState.WAITING_FOR_RECEIVER,
                    localPortalUrl = if (isAnywhere) (relayWebUrl ?: localUrl) else (localUrl.ifBlank { relayWebUrl ?: "" }),
                    universalShareUrl = smartShareUrl,
                    statusMessage = initialStatus
                )
            )
        }

        // Probe fresh local IP, global IPv6, router UPnP, and STUN public endpoint in background
        viewModelScope.launch {
            val (freshIp, globalIpv6, upnpUrl, stunEndpoint) = withContext(Dispatchers.IO) {
                val lanIp = NetworkUtils.getLocalIpAddress() ?: cachedIp
                val ipv6 = if (isAnywhere) NetworkUtils.getGlobalIpv6Address() else null
                val mappedDeferred = async {
                    if (isAnywhere && !lanIp.isNullOrBlank()) {
                        UpnpPortMapper.tryMapPortAndGetExternalUrl(lanIp, port)
                    } else {
                        null
                    }
                }
                val stunDeferred = async {
                    if (isAnywhere) StunProbe.discoverPublicEndpoint() else null
                }
                val mapped = mappedDeferred.await()
                val stun = stunDeferred.await()
                Quad(lanIp, ipv6, mapped, stun)
            }
            val updatedDirectUrls = buildList {
                if (!freshIp.isNullOrBlank()) add("http://$freshIp:$port")
                if (!upnpUrl.isNullOrBlank()) add(upnpUrl)
                if (!globalIpv6.isNullOrBlank()) add("http://[$globalIpv6]:$port")
            }.distinct()

            val updatedLocalUrl = freshIp?.let { "http://$it:$port/?code=$code" } ?: ""
            val updatedLocalPortal = if (isAnywhere) {
                relayWebUrl ?: updatedLocalUrl
            } else {
                updatedLocalUrl.ifBlank { relayWebUrl ?: "" }
            }
            val updatedShareLink = NetworkUtils.buildSmartShareLink(code, relayWebUrl, updatedDirectUrls)

            _uiState.update { s ->
                val cur = s.activeSession
                if (cur == null || !cur.isSender || cur.code6Digit != code) {
                    return@update s.copy(localIpAddress = freshIp ?: s.localIpAddress)
                }
                val newStatus = when {
                    cur.state != TransferState.WAITING_FOR_RECEIVER -> cur.statusMessage
                    hasRelay -> cur.statusMessage
                    upnpUrl != null || globalIpv6 != null ->
                        "Direct P2P internet link ready! Tap Share Link or use key $code."
                    stunEndpoint != null && freshIp != null ->
                        "Wi-Fi + Public Net (${stunEndpoint.publicIp}) • Share Link or key $code"
                    freshIp != null ->
                        "Ready on Wi-Fi / Hotspot • Share key $code or link"
                    stunEndpoint != null ->
                        "Cellular (${stunEndpoint.publicIp}) • Add Global Relay in Settings for CGNAT keys"
                    else -> cur.statusMessage
                }
                s.copy(
                    localIpAddress = freshIp ?: s.localIpAddress,
                    activeSession = cur.copy(
                        localPortalUrl = updatedLocalPortal,
                        universalShareUrl = updatedShareLink,
                        statusMessage = newStatus
                    )
                )
            }
            if (hasRelay && updatedDirectUrls.isNotEmpty()) {
                relayClient.updateDirectUrls(code, updatedDirectUrls)
            }
        }

        if (isAnywhere || hasRelay) {
            outgoingStartedAtMs = 0L
            relayClient.startSenderSession(
                relayUrl = effectiveRelayUrl,
                code = code,
                senderName = _uiState.value.deviceName,
                files = files,
                directUrls = initialDirectUrls,
                enablePreStage = isAnywhere,
                onPreStageProgress = { uploaded, target ->
                    if (isAnywhere) {
                        _uiState.update { s ->
                            val cur = s.activeSession
                            if (cur == null || cur.code6Digit != code) s
                            else s.copy(
                                preStagedBytes = uploaded.coerceAtMost(target),
                                preStageTotalBytes = target,
                                isPreStaging = uploaded < target
                            )
                        }
                    }
                },
                onTransportModeResolved = { resolvedMode ->
                    if (isAnywhere) {
                        _uiState.update { s ->
                            s.copy(
                                activeSession = s.activeSession?.copy(transportMode = resolvedMode)
                            )
                        }
                    }
                },
                onRelayConnected = {
                    if (isAnywhere) {
                        _uiState.update { s ->
                            val cur = s.activeSession
                            if (cur != null && cur.state == TransferState.WAITING_FOR_RECEIVER && cur.code6Digit == code) {
                                s.copy(
                                    activeSession = cur.copy(
                                        statusMessage = "Zero-Wait stream live! Receiver anywhere can enter $code or open the link."
                                    )
                                )
                            } else s
                        }
                    }
                },
                onReceiverAccepted = { platform ->
                    if (outgoingStartedAtMs == 0L) outgoingStartedAtMs = System.currentTimeMillis()
                    _uiState.update { s ->
                        val cur = s.activeSession
                        val switchedFromNearby = cur != null && cur.shareMode == ShareMode.NEARBY
                        s.copy(
                            shareMode = if (switchedFromNearby) ShareMode.ANYWHERE else s.shareMode,
                            isPreStaging = false,
                            activeSession = cur?.copy(
                                shareMode = ShareMode.ANYWHERE,
                                transportMode = RelayTransportMode.CLOUD_P2P_RELAY,
                                state = TransferState.STREAMING,
                                peerPlatform = platform,
                                peerName = platform.label,
                                statusMessage = if (switchedFromNearby) {
                                    "Wi-Fi lost • Switched to Anywhere Relay (${platform.label})..."
                                } else {
                                    "Zero-wait stream active to ${platform.label}..."
                                }
                            )
                        )
                    }
                    TransferForegroundService.updateProgress(
                        appContext,
                        "Streaming to ${platform.label}",
                        "0% • Starting live transfer...",
                        0,
                        indeterminate = true
                    )
                },
                onProgress = { transferred, speed ->
                    _uiState.update { s ->
                        val session = s.activeSession ?: return@update s
                        val eta = FormatUtils.computeEtaSeconds(session.totalBytes, transferred, speed)
                        val pct = if (session.totalBytes > 0) ((transferred * 100) / session.totalBytes).toInt() else 0
                        TransferForegroundService.updateProgress(
                            appContext,
                            "AeroDrop Sending ${session.files.size} file(s)",
                            "$pct% • ${FormatUtils.formatSpeed(speed)} • ${FormatUtils.formatEta(eta)}",
                            pct
                        )
                        s.copy(
                            activeSession = session.copy(
                                state = TransferState.STREAMING,
                                transferredBytes = transferred,
                                speedBytesPerSec = speed,
                                etaSeconds = eta
                            )
                        )
                    }
                },
                onCompleted = {
                    TransferForegroundService.stop(appContext)
                    localServer.clearOfferedFiles()
                    var finishedSession: ActiveTransferSession? = null
                    val elapsedMs = if (outgoingStartedAtMs > 0L) (System.currentTimeMillis() - outgoingStartedAtMs).coerceAtLeast(1L) else 0L
                    outgoingStartedAtMs = 0L
                    _uiState.update { s ->
                        val session = s.activeSession ?: return@update s
                        finishedSession = session
                        val avgSpeed = if (elapsedMs > 0L) (session.totalBytes * 1000L) / elapsedMs else 0L
                        val historyFiles = session.files.map { f ->
                            HistoryFileItem(
                                name = f.name,
                                sizeBytes = f.sizeBytes,
                                mimeType = f.mimeType,
                                savedUri = null
                            )
                        }
                        val item = TransferHistoryItem(
                            id = UUID.randomUUID().toString(),
                            primaryFileName = session.files.firstOrNull()?.name ?: "Files",
                            fileCount = session.files.size,
                            totalBytes = session.totalBytes,
                            isSent = true,
                            mode = session.shareMode,
                            peerName = session.peerName.ifBlank { session.peerPlatform.label },
                            peerPlatform = session.peerPlatform,
                            timestampMillis = System.currentTimeMillis(),
                            avgSpeedBytesPerSec = avgSpeed,
                            files = historyFiles
                        )
                        val updatedHistory = (listOf(item) + s.history).take(MAX_HISTORY_ITEMS)
                        saveHistoryToPrefs(updatedHistory)
                        s.copy(
                            preStagedBytes = 0L,
                            preStageTotalBytes = 0L,
                            isPreStaging = false,
                            activeSession = session.copy(
                                state = TransferState.COMPLETED,
                                transferredBytes = session.totalBytes,
                                speedBytesPerSec = 0L,
                                etaSeconds = 0L,
                                statusMessage = "Delivered directly to receiver!"
                            ),
                            history = updatedHistory
                        )
                    }
                    finishedSession?.let { s ->
                        TransferNotificationManager.showTransferCompletedNotification(
                            context = appContext,
                            isSender = true,
                            primaryFileName = s.files.firstOrNull()?.name ?: "Files",
                            fileCount = s.files.size,
                            totalBytes = s.totalBytes
                        )
                    }
                },
                onError = { err ->
                    if (!isAnywhere) {
                        // Standby relay backup failure should never disrupt Nearby Wi-Fi/Hotspot mode
                        return@startSenderSession
                    }
                    TransferForegroundService.stop(appContext)
                    _uiState.update { s ->
                        val current = s.activeSession
                        if (current != null && current.state == TransferState.WAITING_FOR_RECEIVER && current.localPortalUrl.startsWith("http://")) {
                            s.copy(
                                snackbarMessage = err,
                                activeSession = current.copy(
                                    transportMode = RelayTransportMode.LOCAL_WIFI_PORTAL,
                                    statusMessage = err
                                )
                            )
                        } else {
                            s.copy(
                                snackbarMessage = err,
                                activeSession = current?.copy(
                                    state = TransferState.FAILED,
                                    errorMessage = err
                                )
                            )
                        }
                    }
                }
            )
        }
    }

    fun updateReceiveCodeInput(value: String) {
        val parsed = NetworkUtils.parseShareInput(value)
        if ((parsed.relayWsUrl != null || parsed.directUrls.isNotEmpty() || parsed.directHttpUrl != null) && parsed.code != null) {
            _uiState.update { it.copy(receiveCodeInput = parsed.code) }
            connectWithCode(value, autoAccept = parsed.autoAccept)
            return
        }
        val digitsOnly = (parsed.code ?: value.filter { it.isDigit() }).take(6)
        _uiState.update { it.copy(receiveCodeInput = digitsOnly) }
    }

    fun handleIncomingShareLink(rawLink: String) {
        val parsed = NetworkUtils.parseShareInput(rawLink)
        val code = parsed.code ?: return
        _selectedTab.value = MainTab.RECEIVE
        val current = _uiState.value.activeSession
        if (current != null && !current.isSender && current.code6Digit == code &&
            (current.state == TransferState.STREAMING || current.state == TransferState.CONNECTING)
        ) {
            return
        }
        _uiState.update { it.copy(receiveCodeInput = code) }
        connectWithCode(explicitInput = rawLink, autoAccept = true)
    }

    fun connectWithCode(explicitInput: String? = null, autoAccept: Boolean = false) {
        val raw = explicitInput ?: _uiState.value.receiveCodeInput
        val parsed = NetworkUtils.parseShareInput(raw)
        val code = parsed.code
        val shouldAutoAccept = autoAccept || parsed.autoAccept
        if (code == null || code.length != 6) {
            _uiState.update { it.copy(snackbarMessage = "Enter a valid 6-digit transfer key or share link.") }
            return
        }

        viewModelScope.launch {
            _uiState.update { it.copy(isLookingUpCode = true, receiveCodeInput = code) }

            fun deliverOffer(offer: IncomingTransferOffer, transport: RelayTransportMode) {
                val canAutoStart = shouldAutoAccept && _uiState.value.activeSession == null
                if (canAutoStart) {
                    _uiState.update {
                        it.copy(
                            isLookingUpCode = false,
                            pendingIncomingOffer = offer,
                            pendingOfferTransport = transport
                        )
                    }
                    acceptPendingOffer()
                } else {
                    TransferNotificationManager.showIncomingOfferNotification(appContext, offer)
                    _uiState.update {
                        it.copy(
                            isLookingUpCode = false,
                            pendingIncomingOffer = offer,
                            pendingOfferTransport = transport
                        )
                    }
                }
            }

            val candidateDirectUrls = (parsed.directUrls + listOfNotNull(parsed.directHttpUrl)).distinct()
            val candidateRelays = if (parsed.relayWsUrl != null) {
                listOf(parsed.relayWsUrl)
            } else {
                NetworkUtils.resolveCandidateRelayUrls(_uiState.value.relayServerUrl)
            }
            val peers = _uiState.value.nearbyPeers

            if (relayClient.hasLoopbackOfferFor(code)) {
                val res = relayClient.lookupOfferAcrossRelays(emptyList(), code)
                res.onSuccess { (offer, transport) ->
                    deliverOffer(offer, transport)
                    return@launch
                }
            }

            // Race direct URLs, known nearby LAN peers, and global relays simultaneously!
            val (directFromLink, directFromPeer, relayResult) = coroutineScope {
                val directLinkJob = async {
                    if (candidateDirectUrls.isNotEmpty()) {
                        probeFirstReachableDirectOffer(candidateDirectUrls, code, timeoutMs = 700L)
                    } else null
                }
                val peerJob = async {
                    probeNearbyPeersForCode(peers, code, timeoutMs = 700L)
                }
                val relayJob = async {
                    if (candidateRelays.isNotEmpty()) {
                        relayClient.lookupOfferAcrossRelays(candidateRelays, code)
                    } else null
                }

                val linkMatch = directLinkJob.await()
                if (linkMatch != null) {
                    peerJob.cancel()
                    relayJob.cancel()
                    relayClient.cancelActive(notifyPeer = false, closeCode = 4000)
                    return@coroutineScope Triple(linkMatch, null, null)
                }
                val peerMatch = peerJob.await()
                if (peerMatch != null) {
                    relayJob.cancel()
                    relayClient.cancelActive(notifyPeer = false, closeCode = 4000)
                    return@coroutineScope Triple(null, peerMatch, null)
                }
                Triple(null, null, relayJob.await())
            }

            val fastDirect = directFromLink ?: directFromPeer
            if (fastDirect != null) {
                deliverOffer(fastDirect, RelayTransportMode.LOCAL_WIFI_PORTAL)
                return@launch
            }

            if (relayResult != null && relayResult.isSuccess) {
                val (offer, transport) = relayResult.getOrThrow()
                // Fast parallel race on sender directUrls (first responder wins in ~15ms on same Wi-Fi, 650ms cap otherwise)
                val upgradedOffer = if (offer.directUrls.isNotEmpty()) {
                    probeFirstReachableDirectOffer(offer.directUrls, code, timeoutMs = 650L)
                        ?.copy(mode = ShareMode.ANYWHERE, directUrls = offer.directUrls)
                } else {
                    null
                }
                if (upgradedOffer != null) {
                    relayClient.cancelActive(notifyPeer = false, closeCode = 4000)
                    deliverOffer(upgradedOffer, RelayTransportMode.LOCAL_WIFI_PORTAL)
                } else {
                    deliverOffer(offer, transport)
                }
                return@launch
            }

            // Fallback: /24 Wi-Fi/Hotspot subnet scan only if mDNS & relay both missed
            val localIp = withContext(Dispatchers.IO) { NetworkUtils.getLocalIpAddress() }
            if (!localIp.isNullOrBlank()) {
                val subnetOffer = localServer.scanLanSubnetForCode(localIp, code)
                if (subnetOffer != null) {
                    deliverOffer(subnetOffer, RelayTransportMode.LOCAL_WIFI_PORTAL)
                    return@launch
                }
            }

            val errMessage = when {
                candidateRelays.isEmpty() ->
                    "Key $code wasn't found nearby. For cross-network transfers, ask the sender to tap 'Share Link' and paste their link here."
                else ->
                    relayResult?.exceptionOrNull()?.message ?: "Could not find sender for key $code"
            }
            _uiState.update {
                it.copy(
                    isLookingUpCode = false,
                    snackbarMessage = errMessage
                )
            }
        }
    }

    private suspend fun probeNearbyPeersForCode(
        peers: List<NearbyPeer>,
        expectedCode: String,
        timeoutMs: Long
    ): IncomingTransferOffer? = coroutineScope {
        if (peers.isEmpty()) return@coroutineScope null
        val winner = CompletableDeferred<IncomingTransferOffer?>()
        val jobs = peers.sortedByDescending { it.activeCode == expectedCode }.map { peer ->
            launch(Dispatchers.IO) {
                val offer = localServer.fetchOfferFromBaseUrl(
                    baseUrl = "http://${peer.host}:${peer.port}",
                    timeoutMs = timeoutMs,
                    mode = ShareMode.NEARBY
                )?.takeIf { it.code == expectedCode }
                if (offer != null) {
                    winner.complete(offer)
                }
            }
        }
        launch {
            jobs.joinAll()
            winner.complete(null)
        }
        val match = winner.await()
        jobs.forEach { it.cancel() }
        match
    }

    private suspend fun probeFirstReachableDirectOffer(
        urls: List<String>,
        expectedCode: String,
        timeoutMs: Long
    ): IncomingTransferOffer? = coroutineScope {
        val cleanUrls = urls.distinct().filter { it.isNotBlank() }
        if (cleanUrls.isEmpty()) return@coroutineScope null
        val winner = CompletableDeferred<IncomingTransferOffer?>()
        val jobs = cleanUrls.map { url ->
            launch(Dispatchers.IO) {
                val offer = localServer.fetchOfferFromBaseUrl(url, timeoutMs = timeoutMs, mode = ShareMode.ANYWHERE)
                    ?.takeIf { it.code == expectedCode }
                if (offer != null) {
                    winner.complete(offer)
                }
            }
        }
        launch {
            jobs.joinAll()
            winner.complete(null)
        }
        val match = winner.await()
        jobs.forEach { it.cancel() }
        match
    }

    fun sendToNearbyPeer(peer: NearbyPeer) {
        val state = _uiState.value
        if (state.selectedFiles.isEmpty() && state.activeSession?.isSender != true) {
            inspectNearbyPeerOffer(peer)
            return
        }
        if (state.activeSession?.isSender != true) {
            startSendSession()
        }
        val active = _uiState.value.activeSession ?: return
        val files = state.selectedFiles
        viewModelScope.launch {
            val sent = localServer.pushOfferInviteToPeer(
                peerHost = peer.host,
                peerPort = peer.port,
                code = active.code6Digit,
                senderName = _uiState.value.deviceName,
                localPort = _uiState.value.portalPort,
                files = files
            )
            _uiState.update {
                it.copy(
                    snackbarMessage = if (sent) {
                        "Sent transfer prompt directly to ${peer.name}!"
                    } else {
                        "Key ${active.code6Digit} ready — ask ${peer.name} to enter it in Receive."
                    }
                )
            }
        }
    }

    fun inspectNearbyPeerOffer(peer: NearbyPeer) {
        viewModelScope.launch {
            _uiState.update { it.copy(isLookingUpCode = true) }
            val offer = localServer.fetchOfferFromPeer(peer.host, peer.port)
            if (offer != null) {
                TransferNotificationManager.showIncomingOfferNotification(appContext, offer)
                _uiState.update {
                    it.copy(
                        isLookingUpCode = false,
                        pendingIncomingOffer = offer,
                        pendingOfferTransport = RelayTransportMode.LOCAL_WIFI_PORTAL
                    )
                }
            } else {
                _uiState.update {
                    it.copy(
                        isLookingUpCode = false,
                        snackbarMessage = "${peer.name} isn't sharing files right now. Ask them to select files & tap Create Key."
                    )
                }
            }
        }
    }

    fun acceptPendingOffer() {
        val offer = _uiState.value.pendingIncomingOffer ?: return
        val transport = _uiState.value.pendingOfferTransport

        TransferNotificationManager.dismissIncomingOfferNotification(appContext)
        _uiState.update { it.copy(pendingIncomingOffer = null) }

        if (offer.isWebUpload) {
            pendingUploadDecision?.complete(true)
            pendingUploadDecision = null
            return
        }

        _selectedTab.value = MainTab.RECEIVE
        _uiState.update {
            it.copy(
                activeSession = ActiveTransferSession(
                    sessionId = offer.offerId,
                    code6Digit = offer.code,
                    shareMode = offer.mode,
                    transportMode = transport,
                    isSender = false,
                    files = offer.files,
                    totalBytes = offer.totalBytes,
                    state = TransferState.STREAMING,
                    peerName = offer.senderName,
                    peerPlatform = offer.senderPlatform,
                    statusMessage = "Streaming directly to Downloads/AeroDrop..."
                )
            )
        }

        TransferForegroundService.updateProgress(
            appContext,
            "Downloading from ${offer.senderName}",
            "0% • Connecting to stream...",
            0,
            indeterminate = true
        )

        activeReceiveJob?.cancel()
        directUpgradeProbeJob?.cancel()
        pendingDirectUpgradeOffer = null
        activeIncomingOffer = offer
        activeIncomingSourceUrl = offer.sourceUrl
        if (offer.sourceUrl != null) {
            relayClient.cancelActive(notifyPeer = false, closeCode = 4000)
        }

        activeReceiveJob = viewModelScope.launch {
            var currentOffer = offer
            var currentTransport = transport
            val savedByIndex = linkedMapOf<Int, Uri>()
            var relayFailoverAttempts = 0
            var relayReconnectAttempts = 0
            var finalResult: Result<Pair<List<Uri>, Long>> = Result.failure(IllegalStateException("Transfer interrupted"))

            while (isActive) {
                val nextFileIndex = currentOffer.files
                    .firstOrNull { it.index !in savedByIndex }
                    ?.index ?: currentOffer.files.size

                if (nextFileIndex >= currentOffer.files.size) {
                    val orderedUris = currentOffer.files.mapNotNull { savedByIndex[it.index] }
                    finalResult = Result.success(orderedUris to 0L)
                    break
                }

                activeIncomingOffer = currentOffer
                activeIncomingSourceUrl = currentOffer.sourceUrl
                val attemptResult = if (currentOffer.sourceUrl != null) {
                    localServer.downloadOfferFromHttpPeer(
                        offer = currentOffer,
                        startFileIndex = nextFileIndex,
                        onFileSaved = { idx, uri -> savedByIndex[idx] = uri }
                    ) { transferred, speed ->
                        updateReceiveProgress(transferred, speed)
                    }
                } else {
                    relayClient.acceptAndStreamDownload(
                        offer = currentOffer,
                        transportMode = currentTransport,
                        startFileIndex = nextFileIndex,
                        onFileSaved = { idx, uri -> savedByIndex[idx] = uri }
                    ) { transferred, speed ->
                        updateReceiveProgress(transferred, speed)
                    }
                }

                if (attemptResult.isSuccess) {
                    val (_, avgSpeed) = attemptResult.getOrThrow()
                    if (currentOffer.sourceUrl != null) {
                        relayClient.cancelActive(notifyPeer = false, closeCode = 1000)
                    }
                    val orderedUris = currentOffer.files.mapNotNull { savedByIndex[it.index] }
                    finalResult = Result.success(orderedUris to avgSpeed)
                    break
                }

                val err = attemptResult.exceptionOrNull() ?: IllegalStateException("Download failed")

                // 1. Check if we intentionally interrupted relay to upgrade to same-Wi-Fi P2P
                val upgrade = pendingDirectUpgradeOffer
                if (upgrade != null) {
                    pendingDirectUpgradeOffer = null
                    currentOffer = upgrade
                    currentTransport = RelayTransportMode.LOCAL_WIFI_PORTAL
                    _uiState.update { s ->
                        s.copy(
                            activeSession = s.activeSession?.copy(
                                transportMode = RelayTransportMode.LOCAL_WIFI_PORTAL,
                                statusMessage = "Same Wi-Fi detected • Switched to Direct P2P!"
                            )
                        )
                    }
                    continue
                }

                if (err is CancellationException || _uiState.value.activeSession == null || !isActive) {
                    finalResult = Result.failure(err)
                    break
                }

                val errMsg = err.message.orEmpty().lowercase()
                val explicitCancel = err is OfferCancelledException ||
                    "cancelled" in errMsg ||
                    "declined" in errMsg
                if (explicitCancel) {
                    finalResult = Result.failure(err)
                    break
                }

                // 2. Wi-Fi / LAN dropped mid-transfer -> automatic fallback to Anywhere Cloud Relay!
                if (currentOffer.sourceUrl != null && relayFailoverAttempts < 1) {
                    relayFailoverAttempts++
                    val candidateRelays = NetworkUtils.resolveCandidateRelayUrls(_uiState.value.relayServerUrl)
                    if (candidateRelays.isNotEmpty()) {
                        _uiState.update { s ->
                            s.copy(
                                activeSession = s.activeSession?.copy(
                                    shareMode = ShareMode.ANYWHERE,
                                    transportMode = RelayTransportMode.CLOUD_P2P_RELAY,
                                    statusMessage = "Wi-Fi lost • Switching to Anywhere Relay..."
                                )
                            )
                        }
                        TransferForegroundService.updateProgress(
                            appContext,
                            "Switching to Anywhere Relay",
                            "Resuming transfer over internet...",
                            0,
                            indeterminate = true
                        )
                        var recoveredOffer: Pair<IncomingTransferOffer, RelayTransportMode>? = null
                        repeat(3) {
                            if (recoveredOffer == null) {
                                val lookup = relayClient.lookupOfferAcrossRelays(candidateRelays, currentOffer.code)
                                if (lookup.isSuccess) {
                                    recoveredOffer = lookup.getOrNull()
                                } else {
                                    delay(1200L)
                                }
                            }
                        }
                        if (recoveredOffer != null) {
                            currentOffer = recoveredOffer.first
                            currentTransport = recoveredOffer.second
                            _uiState.update { s ->
                                s.copy(
                                    activeSession = s.activeSession?.copy(
                                        shareMode = ShareMode.ANYWHERE,
                                        transportMode = currentTransport,
                                        statusMessage = "Resumed via Anywhere Cloud Relay!"
                                    )
                                )
                            }
                            continue
                        }
                    }
                }

                // 3. Relay interrupted (e.g., network handover) -> try direct Wi-Fi first, then retry relay once
                if (currentOffer.sourceUrl == null && relayReconnectAttempts < 1) {
                    relayReconnectAttempts++
                    val directCandidates = buildList {
                        addAll(currentOffer.directUrls)
                        _uiState.value.nearbyPeers.forEach { add("http://${it.host}:${it.port}") }
                    }.distinct()
                    val directMatch = if (directCandidates.isNotEmpty()) {
                        probeFirstReachableDirectOffer(directCandidates, currentOffer.code, timeoutMs = 700L)
                    } else null
                    if (directMatch != null) {
                        currentOffer = directMatch.copy(directUrls = currentOffer.directUrls)
                        currentTransport = RelayTransportMode.LOCAL_WIFI_PORTAL
                        _uiState.update { s ->
                            s.copy(
                                activeSession = s.activeSession?.copy(
                                    transportMode = RelayTransportMode.LOCAL_WIFI_PORTAL,
                                    statusMessage = "Switched to Same Wi-Fi Direct P2P!"
                                )
                            )
                        }
                        continue
                    }
                    val candidateRelays = NetworkUtils.resolveCandidateRelayUrls(_uiState.value.relayServerUrl)
                    if (candidateRelays.isNotEmpty()) {
                        delay(1000L)
                        val reLookup = relayClient.lookupOfferAcrossRelays(candidateRelays, currentOffer.code)
                        if (reLookup.isSuccess) {
                            val recovered = reLookup.getOrThrow()
                            currentOffer = recovered.first
                            currentTransport = recovered.second
                            continue
                        }
                    }
                }

                finalResult = Result.failure(err)
                break
            }

            activeIncomingSourceUrl = null
            activeIncomingOffer = null
            pendingDirectUpgradeOffer = null
            TransferForegroundService.stop(appContext)
            finalResult.fold(
                onSuccess = { (savedUris, avgSpeed) ->
                    val primaryName = offer.files.firstOrNull()?.name ?: "Downloaded File"
                    val primaryMime = offer.files.firstOrNull()?.mimeType ?: "*/*"
                    TransferNotificationManager.showTransferCompletedNotification(
                        context = appContext,
                        isSender = false,
                        primaryFileName = primaryName,
                        fileCount = offer.files.size,
                        totalBytes = offer.totalBytes,
                        savedUri = savedUris.firstOrNull(),
                        mimeType = primaryMime
                    )
                    val historyFiles = offer.files.mapIndexed { idx, f ->
                        HistoryFileItem(
                            name = f.name,
                            sizeBytes = f.sizeBytes,
                            mimeType = f.mimeType,
                            savedUri = savedUris.getOrNull(idx)
                        )
                    }
                    val item = TransferHistoryItem(
                        id = UUID.randomUUID().toString(),
                        primaryFileName = primaryName,
                        fileCount = offer.files.size,
                        totalBytes = offer.totalBytes,
                        isSent = false,
                        mode = currentOffer.mode,
                        peerName = offer.senderName,
                        peerPlatform = offer.senderPlatform,
                        timestampMillis = System.currentTimeMillis(),
                        avgSpeedBytesPerSec = avgSpeed,
                        savedUri = savedUris.firstOrNull(),
                        mimeType = primaryMime,
                        files = historyFiles
                    )
                    val doneSnack = if (offer.files.size > 1) {
                        "Download complete! ${offer.files.size} files saved to Downloads/AeroDrop"
                    } else {
                        "Download complete! Saved to Downloads/AeroDrop"
                    }
                    _uiState.update { s ->
                        val updatedHistory = (listOf(item) + s.history).take(MAX_HISTORY_ITEMS)
                        saveHistoryToPrefs(updatedHistory)
                        s.copy(
                            activeSession = s.activeSession?.copy(
                                state = TransferState.COMPLETED,
                                transferredBytes = s.activeSession.totalBytes,
                                speedBytesPerSec = 0L,
                                savedFileUris = savedUris,
                                statusMessage = "Downloaded to Downloads/AeroDrop"
                            ),
                            history = updatedHistory,
                            snackbarMessage = doneSnack
                        )
                    }
                },
                onFailure = { err ->
                    _uiState.update { s ->
                        val cur = s.activeSession ?: return@update s
                        s.copy(
                            activeSession = cur.copy(
                                state = TransferState.FAILED,
                                errorMessage = err.message ?: "Download failed"
                            ),
                            snackbarMessage = err.message ?: "Download failed"
                        )
                    }
                }
            )
        }
    }

    private fun updateReceiveProgress(transferred: Long, speed: Long) {
        _uiState.update { s ->
            val session = s.activeSession ?: return@update s
            val eta = FormatUtils.computeEtaSeconds(session.totalBytes, transferred, speed)
            val pct = if (session.totalBytes > 0) ((transferred * 100) / session.totalBytes).toInt() else 0
            TransferForegroundService.updateProgress(
                appContext,
                "Downloading ${session.files.firstOrNull()?.name ?: "files"}",
                "$pct% • ${FormatUtils.formatSpeed(speed)} • ${FormatUtils.formatEta(eta)}",
                pct
            )
            s.copy(
                activeSession = session.copy(
                    state = TransferState.STREAMING,
                    transferredBytes = transferred,
                    speedBytesPerSec = speed,
                    etaSeconds = eta
                )
            )
        }
    }

    fun declinePendingOffer() {
        val offer = _uiState.value.pendingIncomingOffer ?: return
        TransferNotificationManager.dismissIncomingOfferNotification(appContext)
        _uiState.update { it.copy(pendingIncomingOffer = null) }
        if (offer.isWebUpload) {
            pendingUploadDecision?.complete(false)
            pendingUploadDecision = null
        } else if (offer.sourceUrl != null) {
            localServer.notifyCancelToPeer(offer.sourceUrl, offer.code)
            relayClient.cancelActive(notifyPeer = false)
        } else {
            relayClient.declineOffer(offer.code)
        }
        _uiState.update { it.copy(snackbarMessage = "Incoming transfer declined.") }
    }

    fun cancelOrResetSession() {
        val current = _uiState.value.activeSession
        val sourceUrl = activeIncomingSourceUrl
        activeIncomingSourceUrl = null
        activeIncomingOffer = null
        pendingDirectUpgradeOffer = null
        directUpgradeProbeJob?.cancel()
        draftShareCode = null
        activeReceiveJob?.cancel()
        activeReceiveJob = null
        outgoingStartedAtMs = 0L
        TransferNotificationManager.dismissIncomingOfferNotification(appContext)
        TransferForegroundService.stop(appContext)
        if (current != null && !current.isSender && !sourceUrl.isNullOrBlank() &&
            current.state != TransferState.COMPLETED
        ) {
            localServer.notifyCancelToPeer(sourceUrl, current.code6Digit)
        }
        localServer.clearOfferedFiles()
        localServer.cancelActiveTransfers()
        relayClient.cancelActive(notifyPeer = current?.state != TransferState.COMPLETED)
        nsdManager.registerService(_uiState.value.deviceName, _uiState.value.portalPort, null)
        _uiState.update {
            it.copy(
                activeSession = null,
                pendingIncomingOffer = null,
                preStagedBytes = 0L,
                preStageTotalBytes = 0L,
                isPreStaging = false
            )
        }
    }

    fun clearHistory() {
        prefs.edit().remove(KEY_HISTORY_JSON).apply()
        _uiState.update { it.copy(history = emptyList(), snackbarMessage = "Transfer history cleared") }
    }

    private fun saveHistoryToPrefs(items: List<TransferHistoryItem>) {
        runCatching {
            val arr = JSONArray()
            items.take(MAX_HISTORY_ITEMS).forEach { item ->
                val filesArr = JSONArray()
                item.files.forEach { file ->
                    filesArr.put(
                        JSONObject().apply {
                            put("name", file.name)
                            put("sizeBytes", file.sizeBytes)
                            put("mimeType", file.mimeType)
                            put("savedUri", file.savedUri?.toString() ?: "")
                        }
                    )
                }
                arr.put(
                    JSONObject().apply {
                        put("id", item.id)
                        put("primaryFileName", item.primaryFileName)
                        put("fileCount", item.fileCount)
                        put("totalBytes", item.totalBytes)
                        put("isSent", item.isSent)
                        put("mode", item.mode.name)
                        put("peerName", item.peerName)
                        put("peerPlatform", item.peerPlatform.name)
                        put("timestampMillis", item.timestampMillis)
                        put("avgSpeedBytesPerSec", item.avgSpeedBytesPerSec)
                        put("savedUri", item.savedUri?.toString() ?: "")
                        put("mimeType", item.mimeType)
                        put("files", filesArr)
                    }
                )
            }
            prefs.edit().putString(KEY_HISTORY_JSON, arr.toString()).apply()
        }
    }

    private fun loadHistoryFromPrefs(): List<TransferHistoryItem> {
        val raw = prefs.getString(KEY_HISTORY_JSON, null) ?: return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    val obj = arr.getJSONObject(i)
                    val uriStr = obj.optString("savedUri", "")
                    val primaryName = obj.optString("primaryFileName", "File")
                    val primaryMime = obj.optString("mimeType", "*/*")
                    val totalBytes = obj.optLong("totalBytes", 0L)
                    val primaryUri = uriStr.takeIf { it.isNotBlank() }?.let { Uri.parse(it) }
                    val filesJson = obj.optJSONArray("files")
                    val parsedFiles = if (filesJson != null && filesJson.length() > 0) {
                        buildList {
                            for (j in 0 until filesJson.length()) {
                                val fObj = filesJson.optJSONObject(j) ?: continue
                                val fUriStr = fObj.optString("savedUri", "")
                                add(
                                    HistoryFileItem(
                                        name = fObj.optString("name", "File"),
                                        sizeBytes = fObj.optLong("sizeBytes", 0L),
                                        mimeType = fObj.optString("mimeType", "*/*"),
                                        savedUri = fUriStr.takeIf { it.isNotBlank() }?.let { Uri.parse(it) }
                                    )
                                )
                            }
                        }
                    } else {
                        listOf(
                            HistoryFileItem(
                                name = primaryName,
                                sizeBytes = totalBytes,
                                mimeType = primaryMime,
                                savedUri = primaryUri
                            )
                        )
                    }
                    add(
                        TransferHistoryItem(
                            id = obj.optString("id", UUID.randomUUID().toString()),
                            primaryFileName = primaryName,
                            fileCount = obj.optInt("fileCount", parsedFiles.size.coerceAtLeast(1)),
                            totalBytes = totalBytes,
                            isSent = obj.optBoolean("isSent", false),
                            mode = runCatching { ShareMode.valueOf(obj.optString("mode")) }
                                .getOrDefault(ShareMode.ANYWHERE),
                            peerName = obj.optString("peerName", "Device"),
                            peerPlatform = runCatching { DevicePlatform.valueOf(obj.optString("peerPlatform")) }
                                .getOrDefault(DevicePlatform.UNKNOWN),
                            timestampMillis = obj.optLong("timestampMillis", System.currentTimeMillis()),
                            avgSpeedBytesPerSec = obj.optLong("avgSpeedBytesPerSec", 0L),
                            savedUri = primaryUri,
                            mimeType = primaryMime,
                            files = parsedFiles
                        )
                    )
                }
            }
        }.getOrDefault(emptyList())
    }

    override fun onCleared() {
        super.onCleared()
        if (networkCallbackRegistered) {
            runCatching { connectivityManager?.unregisterNetworkCallback(networkCallback) }
        }
        TransferForegroundService.onCancelRequested = null
        TransferForegroundService.stop(appContext)
        relayClient.cancelActive()
        nsdManager.stopAll()
        localServer.stopServer()
    }

    private data class Quad<A, B, C, D>(val first: A, val second: B, val third: C, val fourth: D)

    companion object {
        private const val PREFS_NAME = "aerodrop_prefs"
        private const val KEY_THEME = "theme_mode"
        private const val KEY_DEVICE_NAME = "device_name"
        private const val KEY_RELAY_URL = "relay_url"
        private const val KEY_HISTORY_JSON = "transfer_history_json"
        private const val MAX_HISTORY_ITEMS = 50
    }
}

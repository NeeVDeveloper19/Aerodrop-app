package com.example.sendanywhere.service

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.Uri
import android.nfc.Tag
import com.example.sendanywhere.model.ActiveTransferSession
import com.example.sendanywhere.model.DevicePlatform
import com.example.sendanywhere.model.FormatUtils
import com.example.sendanywhere.model.HistoryFileItem
import com.example.sendanywhere.model.IncomingTransferOffer
import com.example.sendanywhere.model.NearbyPeer
import com.example.sendanywhere.model.NearbyTransport
import com.example.sendanywhere.model.RelayTransportMode
import com.example.sendanywhere.model.RemoteFileDescriptor
import com.example.sendanywhere.model.SelectedFileItem
import com.example.sendanywhere.model.ShareMode
import com.example.sendanywhere.model.TransferHistoryItem
import com.example.sendanywhere.model.TransferState
import com.example.sendanywhere.network.BleProximityManager
import com.example.sendanywhere.network.LocalPortalServer
import com.example.sendanywhere.network.NetworkUtils
import com.example.sendanywhere.network.NsdDiscoveryManager
import com.example.sendanywhere.network.OfferCancelledException
import com.example.sendanywhere.network.StunProbe
import com.example.sendanywhere.network.UpnpPortMapper
import com.example.sendanywhere.network.WifiDirectManager
import com.example.sendanywhere.network.ZeroWaitRelayClient
import com.example.sendanywhere.nfc.AeroDropHceService
import com.example.sendanywhere.nfc.NfcAvailability
import com.example.sendanywhere.nfc.NfcShareManager
import com.example.sendanywhere.ui.theme.AppThemeMode
import com.example.sendanywhere.utils.FileStorageHelper
import com.example.sendanywhere.viewmodel.MainTab
import com.example.sendanywhere.viewmodel.TransferUiState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/**
 * Process-scoped transfer runtime that owns all sockets, WebSockets, Wi-Fi Direct, BLE,
 * NFC HCE state, and active jobs so closing/swiping the Activity from Recents never interrupts
 * an ongoing transfer.
 */
class AeroDropTransferEngine private constructor(context: Context) {

    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val engineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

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
            autoHotspotBoost = prefs.getBoolean(KEY_AUTO_HOTSPOT_BOOST, true),
            history = loadHistoryFromPrefs(),
            nfcAvailability = NfcShareManager.checkAvailability(appContext)
        )
    )
    val uiState: StateFlow<TransferUiState> = _uiState.asStateFlow()

    private val nsdManager = NsdDiscoveryManager(appContext)
    private val wifiDirectManager = WifiDirectManager(appContext)
    private val bleManager = BleProximityManager(appContext)
    private val relayClient = ZeroWaitRelayClient(appContext, engineScope)
    private val connectivityManager =
        appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager

    @Volatile
    private var outgoingStartedAtMs: Long = 0L

    @Volatile
    private var fastestResolvedRelay: String? = null

    @Volatile
    private var pendingUploadDecision: CompletableDeferred<Boolean>? = null

    private var activeReceiveJob: Job? = null
    private var networkRefreshJob: Job? = null
    private var directUpgradeProbeJob: Job? = null

    @Volatile
    private var activeIncomingSourceUrl: String? = null

    @Volatile
    private var draftShareCode: String? = null

    @Volatile
    private var activeIncomingOffer: IncomingTransferOffer? = null

    @Volatile
    private var pendingDirectUpgradeOffer: IncomingTransferOffer? = null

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
        onReceiverAccepted = { code, platform, viaDirectHotspot ->
            if (outgoingStartedAtMs == 0L) outgoingStartedAtMs = System.currentTimeMillis()
            val current = _uiState.value.activeSession
            if (current != null && current.isSender && current.code6Digit == code) {
                val resolvedTransport = if (viaDirectHotspot) {
                    RelayTransportMode.WIFI_DIRECT_HOTSPOT
                } else {
                    RelayTransportMode.LOCAL_WIFI_PORTAL
                }
                val statusMsg = if (viaDirectHotspot) {
                    "Streaming via 5GHz Direct Hotspot (${platform.label})..."
                } else {
                    "Streaming live to ${platform.label}..."
                }
                _uiState.update {
                    it.copy(
                        activeSession = current.copy(
                            transportMode = resolvedTransport,
                            state = TransferState.STREAMING,
                            peerPlatform = platform,
                            peerName = platform.label,
                            statusMessage = statusMsg
                        )
                    )
                }
                TransferForegroundService.updateProgress(
                    appContext,
                    "Streaming to ${platform.label}",
                    if (viaDirectHotspot) "0% • 5GHz Direct Hotspot active..." else "0% • Preparing live stream...",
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
            syncHcePayloadWithActiveSession()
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
                syncHcePayloadWithActiveSession()
            }
        }
    )

    init {
        TransferNotificationManager.ensureChannels(appContext)
        TransferForegroundService.onCancelRequested = { cancelOrResetSession() }
        AeroDropHceService.onPeerReadSharePayload = {
            NfcShareManager.triggerTapHaptic(appContext)
        }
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
        }
        engineScope.launch {
            combine(
                nsdManager.peers,
                wifiDirectManager.peers,
                bleManager.peers
            ) { lanPeers, wdPeers, blePeers ->
                mergeDiscoveredPeers(lanPeers, wdPeers, blePeers)
            }.collect { merged ->
                _uiState.update { it.copy(nearbyPeers = merged) }
                val lanOnly = merged.filter { it.transport == NearbyTransport.LAN_WIFI }
                if (lanOnly.isNotEmpty()) {
                    val active = _uiState.value.activeSession
                    val pending = _uiState.value.pendingIncomingOffer
                    val code = when {
                        active != null && !active.isSender && active.transportMode == RelayTransportMode.CLOUD_P2P_RELAY -> active.code6Digit
                        pending != null && _uiState.value.pendingOfferTransport == RelayTransportMode.CLOUD_P2P_RELAY -> pending.code
                        else -> null
                    }
                    if (code != null) {
                        val peerUrls = lanOnly.sortedByDescending { it.activeCode == code }
                            .map { "http://${it.host}:${it.port}" }
                        handleDirectUrlsDiscovered(peerUrls)
                    }
                }
            }
        }
        engineScope.launch {
            wifiDirectManager.activeGroup.collect { group ->
                localServer.updateWifiDirectCredentials(group?.ssid, group?.passphrase)
                nsdManager.updateWifiDirectCredentials(group?.ssid, group?.passphrase)
                _uiState.update {
                    it.copy(
                        isWifiDirectGroupActive = group != null,
                        wifiDirectSsid = group?.ssid
                    )
                }
                if (group != null) {
                    refreshShareLinksWithWifiDirect()
                }
            }
        }
        syncHcePayloadWithActiveSession()
    }

    private fun mergeDiscoveredPeers(
        lanPeers: List<NearbyPeer>,
        wdPeers: List<NearbyPeer>,
        blePeers: List<NearbyPeer>
    ): List<NearbyPeer> {
        val byKey = linkedMapOf<String, NearbyPeer>()
        // Highest speed priority first: LAN Wi-Fi -> Wi-Fi Direct -> BLE Proximity
        lanPeers.forEach { p ->
            val key = p.activeCode ?: p.name.lowercase()
            byKey[key] = p
        }
        wdPeers.forEach { p ->
            val key = p.activeCode ?: p.name.lowercase()
            val existing = byKey[key]
            if (existing == null) {
                byKey[key] = p
            } else {
                byKey[key] = existing.copy(
                    wifiDirectSsid = existing.wifiDirectSsid ?: p.wifiDirectSsid,
                    wifiDirectPass = existing.wifiDirectPass ?: p.wifiDirectPass,
                    deviceAddress = existing.deviceAddress ?: p.deviceAddress
                )
            }
        }
        blePeers.forEach { p ->
            val key = p.activeCode ?: p.name.lowercase()
            if (key !in byKey) {
                byKey[key] = p
            }
        }
        return byKey.values.sortedWith(
            compareByDescending<NearbyPeer> { it.isOfferingFiles }
                .thenBy { it.transport.ordinal }
                .thenBy { it.name }
        )
    }

    fun isSessionLive(): Boolean {
        val state = _uiState.value.activeSession?.state ?: return false
        return state == TransferState.WAITING_FOR_RECEIVER ||
            state == TransferState.CONNECTING ||
            state == TransferState.INCOMING_PROMPT ||
            state == TransferState.STREAMING
    }

    fun refreshNfcAvailability() {
        _uiState.update {
            it.copy(nfcAvailability = NfcShareManager.checkAvailability(appContext))
        }
    }

    fun toggleNfcSheet(show: Boolean) {
        refreshNfcAvailability()
        _uiState.update {
            it.copy(
                showNfcSheet = show,
                nfcWriteStatus = if (show) null else it.nfcWriteStatus
            )
        }
    }

    fun setNfcWriteModeReusable(reusable: Boolean) {
        _uiState.update { it.copy(nfcWriteModeReusable = reusable, nfcWriteStatus = null) }
    }

    fun toggleTextNoteSheet(show: Boolean) {
        _uiState.update { it.copy(showTextNoteSheet = show) }
    }

    fun createAndAddTextNote(text: String, title: String? = null, startImmediately: Boolean = true) {
        val item = FileStorageHelper.createTextNoteItem(appContext, text, title)
        if (item == null) {
            _uiState.update { it.copy(snackbarMessage = "Enter some text or link to share.") }
            return
        }
        _uiState.update { s ->
            s.copy(
                showTextNoteSheet = false,
                selectedFiles = s.selectedFiles + item
            )
        }
        if (startImmediately) {
            startSendSession()
        } else {
            maybeStartOrUpdateDraftPreStage()
        }
    }

    fun handleNfcTagInForeground(tag: Tag) {
        val state = _uiState.value
        if (state.showNfcSheet) {
            val activeSend = state.activeSession?.takeIf { it.isSender }
            val targetUrl = if (state.nfcWriteModeReusable || activeSend == null) {
                AeroDropHceService.DEFAULT_OPEN_URI
            } else {
                NetworkUtils.appendAutoAcceptParam(activeSend.universalShareUrl)
            }
            _uiState.update { it.copy(nfcWriteStatus = "Writing to NFC tag...") }
            engineScope.launch {
                val res = NfcShareManager.writeUriToTag(appContext, tag, targetUrl, includeAar = true)
                res.fold(
                    onSuccess = { msg ->
                        NfcShareManager.triggerTapHaptic(appContext)
                        _uiState.update {
                            it.copy(
                                nfcWriteStatus = msg,
                                snackbarMessage = msg
                            )
                        }
                    },
                    onFailure = { err ->
                        _uiState.update {
                            it.copy(nfcWriteStatus = err.message ?: "Could not write NFC tag")
                        }
                    }
                )
            }
            return
        }

        // Reader mode on Receive screen (reads physical tags or Sender's HCE phone-to-phone!)
        engineScope.launch {
            val uri = NfcShareManager.readUriFromTag(tag)
            if (!uri.isNullOrBlank()) {
                NfcShareManager.triggerTapHaptic(appContext)
                handleIncomingShareLink(uri)
            } else {
                _uiState.update {
                    it.copy(snackbarMessage = "No AeroDrop link found on NFC tap. Hold phones steady back-to-back.")
                }
            }
        }
    }

    fun toggleAutoHotspotBoost(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_AUTO_HOTSPOT_BOOST, enabled).apply()
        _uiState.update {
            it.copy(
                autoHotspotBoost = enabled,
                snackbarMessage = if (enabled) {
                    "Auto 5GHz Direct Hotspot enabled • Bypasses Wi-Fi router automatically"
                } else {
                    "Auto 5GHz Direct Hotspot paused • Transfers will use Wi-Fi LAN"
                }
            )
        }
        val active = _uiState.value.activeSession
        if (enabled && active != null && active.isSender &&
            active.shareMode == ShareMode.NEARBY &&
            active.state == TransferState.WAITING_FOR_RECEIVER &&
            wifiDirectManager.activeGroup.value == null &&
            wifiDirectManager.hasWifiDirectPermission()
        ) {
            engineScope.launch {
                val created = wifiDirectManager.ensureGroupCreated(timeoutMs = 5000L)
                if (created != null) {
                    refreshShareLinksWithWifiDirect()
                }
            }
        }
    }

    fun enableRouterFreeWifiDirectBoost() {
        engineScope.launch {
            if (!wifiDirectManager.hasWifiDirectPermission()) {
                _uiState.update {
                    it.copy(snackbarMessage = "Grant Nearby Wi-Fi / Location permission to enable 5GHz Wi-Fi Direct.")
                }
                return@launch
            }
            _uiState.update { it.copy(snackbarMessage = "Starting router-free 5GHz Wi-Fi Direct...") }
            val group = wifiDirectManager.ensureGroupCreated()
            if (group != null) {
                refreshShareLinksWithWifiDirect()
                _uiState.update {
                    it.copy(
                        isWifiDirectGroupActive = true,
                        wifiDirectSsid = group.ssid,
                        snackbarMessage = "5GHz Wi-Fi Direct ready! Receiver can NFC tap or scan QR without a router."
                    )
                }
            } else {
                _uiState.update {
                    it.copy(snackbarMessage = "Turn on Wi-Fi to start 5GHz Wi-Fi Direct.")
                }
            }
        }
    }

    private fun refreshShareLinksWithWifiDirect() {
        val group = wifiDirectManager.activeGroup.value ?: return
        localServer.updateWifiDirectCredentials(group.ssid, group.passphrase)
        val session = _uiState.value.activeSession ?: return
        if (!session.isSender) return
        val effectiveRelay = resolveEffectiveRelayUrl()
        val relayWebUrl = NetworkUtils.relayWsToWebUrl(effectiveRelay, session.code6Digit)
        val directUrls = buildList {
            _uiState.value.localIpAddress?.let { add("http://$it:${_uiState.value.portalPort}") }
            add("http://${group.groupOwnerIp}:${_uiState.value.portalPort}")
        }.distinct()
        val updatedSmart = NetworkUtils.buildSmartShareLink(
            code = session.code6Digit,
            relayWebUrl = relayWebUrl,
            directUrls = directUrls,
            wifiDirectSsid = group.ssid,
            wifiDirectPass = group.passphrase
        )
        _uiState.update { s ->
            val cur = s.activeSession ?: return@update s
            if (!cur.isSender || cur.code6Digit != session.code6Digit) return@update s
            s.copy(
                activeSession = cur.copy(
                    universalShareUrl = updatedSmart,
                    localPortalUrl = if (cur.shareMode == ShareMode.ANYWHERE) {
                        relayWebUrl ?: cur.localPortalUrl
                    } else {
                        "http://${group.groupOwnerIp}:${_uiState.value.portalPort}/?code=${session.code6Digit}"
                    }
                )
            )
        }
        nsdManager.registerService(
            _uiState.value.deviceName,
            _uiState.value.portalPort,
            session.code6Digit,
            group.ssid,
            group.passphrase
        )
        syncHcePayloadWithActiveSession()
        bleManager.start(
            deviceName = _uiState.value.deviceName,
            port = _uiState.value.portalPort,
            activeCode = session.code6Digit,
            hasWifiDirect = true
        )
        if (effectiveRelay.isNotBlank()) {
            relayClient.updateDirectUrls(session.code6Digit, directUrls, group.ssid, group.passphrase)
        }
    }

    private fun syncHcePayloadWithActiveSession() {
        val active = _uiState.value.activeSession
        AeroDropHceService.currentSharePayload = if (active != null &&
            active.isSender &&
            (active.state == TransferState.WAITING_FOR_RECEIVER || active.state == TransferState.STREAMING)
        ) {
            NetworkUtils.appendAutoAcceptParam(active.universalShareUrl)
        } else {
            AeroDropHceService.DEFAULT_OPEN_URI
        }
    }

    fun startNetworking() {
        engineScope.launch {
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
                    isWifiConnected = wifi,
                    nfcAvailability = NfcShareManager.checkAvailability(appContext)
                )
            }
            val activeCode = _uiState.value.activeSession?.takeIf { it.isSender }?.code6Digit
            val wdGroup = wifiDirectManager.activeGroup.value
            localServer.updateWifiDirectCredentials(wdGroup?.ssid, wdGroup?.passphrase)
            nsdManager.start(_uiState.value.deviceName, port, activeCode, wdGroup?.ssid, wdGroup?.passphrase)
            wifiDirectManager.start(_uiState.value.deviceName, port, activeCode)
            bleManager.start(
                deviceName = _uiState.value.deviceName,
                port = port,
                activeCode = activeCode,
                hasWifiDirect = wdGroup != null
            )
            val candidates = NetworkUtils.resolveCandidateRelayUrls(_uiState.value.relayServerUrl)
            relayClient.prewarmRelays(candidates) { best ->
                fastestResolvedRelay = best.wsUrl
            }
        }
    }

    private fun scheduleNetworkRefresh() {
        networkRefreshJob?.cancel()
        networkRefreshJob = engineScope.launch {
            delay(350L)
            refreshNetwork(forceReconnect = true)
        }
    }

    fun refreshNetwork(forceReconnect: Boolean = false) {
        engineScope.launch {
            val (ip, wifi, ipv6) = withContext(Dispatchers.IO) {
                val localIp = NetworkUtils.getLocalIpAddress()
                val lan = NetworkUtils.isLanOrHotspotAvailable(appContext, localIp)
                val globalV6 = NetworkUtils.getGlobalIpv6Address()
                Triple(localIp, lan, globalV6)
            }
            _uiState.update {
                it.copy(
                    localIpAddress = ip,
                    isWifiConnected = wifi,
                    nfcAvailability = NfcShareManager.checkAvailability(appContext)
                )
            }
            val active = _uiState.value.activeSession
            val activeCode = active?.takeIf { it.isSender }?.code6Digit
            val wdGroup = wifiDirectManager.activeGroup.value
            localServer.updateWifiDirectCredentials(wdGroup?.ssid, wdGroup?.passphrase)
            nsdManager.start(_uiState.value.deviceName, _uiState.value.portalPort, activeCode, wdGroup?.ssid, wdGroup?.passphrase)
            wifiDirectManager.start(_uiState.value.deviceName, _uiState.value.portalPort, activeCode)
            bleManager.start(
                deviceName = _uiState.value.deviceName,
                port = _uiState.value.portalPort,
                activeCode = activeCode,
                hasWifiDirect = wdGroup != null
            )
            val candidates = NetworkUtils.resolveCandidateRelayUrls(_uiState.value.relayServerUrl)
            relayClient.prewarmRelays(candidates) { best ->
                fastestResolvedRelay = best.wsUrl
            }

            if (forceReconnect && active != null && active.isSender &&
                active.state != TransferState.COMPLETED && active.state != TransferState.FAILED
            ) {
                val port = _uiState.value.portalPort
                val isAnywhere = active.shareMode == ShareMode.ANYWHERE
                val wdGroup = wifiDirectManager.activeGroup.value
                val directUrls = buildList {
                    if (!ip.isNullOrBlank()) add("http://$ip:$port")
                    if (wdGroup != null) add("http://${wdGroup.groupOwnerIp}:$port")
                    if (isAnywhere && !ipv6.isNullOrBlank()) add("http://[$ipv6]:$port")
                }.distinct()
                if (active.state == TransferState.WAITING_FOR_RECEIVER) {
                    val effectiveRelay = resolveEffectiveRelayUrl()
                    val relayWebUrl = NetworkUtils.relayWsToWebUrl(effectiveRelay, active.code6Digit)
                    val localUrl = ip?.let { "http://$it:$port/?code=${active.code6Digit}" } ?: ""
                    val updatedShare = NetworkUtils.buildSmartShareLink(
                        code = active.code6Digit,
                        relayWebUrl = relayWebUrl,
                        directUrls = directUrls,
                        wifiDirectSsid = wdGroup?.ssid,
                        wifiDirectPass = wdGroup?.passphrase
                    )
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
                    syncHcePayloadWithActiveSession()
                }
                if (directUrls.isNotEmpty()) {
                    relayClient.updateDirectUrls(active.code6Digit, directUrls, wdGroup?.ssid, wdGroup?.passphrase)
                }
                relayClient.reconnectSenderOnNetworkSwitch()
            } else if (forceReconnect && wifi) {
                val candidateUrls = buildList {
                    activeIncomingOffer?.directUrls?.let { addAll(it) }
                    _uiState.value.pendingIncomingOffer?.directUrls?.let { addAll(it) }
                    _uiState.value.nearbyPeers
                        .filter { it.transport == NearbyTransport.LAN_WIFI }
                        .forEach { add("http://${it.host}:${it.port}") }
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
        directUpgradeProbeJob = engineScope.launch {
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
        val activeCode = _uiState.value.activeSession?.takeIf { it.isSender }?.code6Digit
        nsdManager.registerService(clean, _uiState.value.portalPort, activeCode)
        wifiDirectManager.start(clean, _uiState.value.portalPort, activeCode)
        bleManager.start(clean, _uiState.value.portalPort, activeCode, wifiDirectManager.activeGroup.value != null)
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
        engineScope.launch {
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
        engineScope.launch {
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
        val wdGroup = wifiDirectManager.activeGroup.value
        val initialDirectUrls = buildList {
            if (!cachedIp.isNullOrBlank()) add("http://$cachedIp:$port")
            if (wdGroup != null) add("http://${wdGroup.groupOwnerIp}:$port")
        }.distinct()
        val localUrl = cachedIp?.let { "http://$it:$port/?code=$code" }
            ?: wdGroup?.let { "http://${it.groupOwnerIp}:$port/?code=$code" }
            ?: ""
        val effectiveRelayUrl = resolveEffectiveRelayUrl()
        val relayWebUrl = NetworkUtils.relayWsToWebUrl(effectiveRelayUrl, code)
        val smartShareUrl = NetworkUtils.buildSmartShareLink(
            code = code,
            relayWebUrl = relayWebUrl,
            directUrls = initialDirectUrls,
            wifiDirectSsid = wdGroup?.ssid,
            wifiDirectPass = wdGroup?.passphrase
        )
        val totalBytes = files.sumOf { it.sizeBytes }
        val descriptors = files.mapIndexed { idx, f ->
            RemoteFileDescriptor(idx, f.name, f.sizeBytes, f.mimeType)
        }

        localServer.setOfferedFiles(code, files, wdGroup?.ssid, wdGroup?.passphrase)
        nsdManager.registerService(_uiState.value.deviceName, port, code, wdGroup?.ssid, wdGroup?.passphrase)
        wifiDirectManager.start(_uiState.value.deviceName, port, code)
        bleManager.start(_uiState.value.deviceName, port, code, wdGroup != null)

        // Start Foreground Service right away so backgrounding / closing app never kills the pending offer!
        TransferForegroundService.updateProgress(
            appContext,
            "AeroDrop Ready • Key ${FormatUtils.formatCodeSpaced(code)}",
            "Waiting for receiver • Safe to switch or close app",
            0,
            indeterminate = true
        )

        val hasRelay = effectiveRelayUrl.isNotBlank()
        val initialTransport = when {
            !isAnywhere && wdGroup != null && cachedIp.isNullOrBlank() -> RelayTransportMode.WIFI_DIRECT_HOTSPOT
            !isAnywhere -> RelayTransportMode.LOCAL_WIFI_PORTAL
            hasRelay -> RelayTransportMode.CLOUD_P2P_RELAY
            localUrl.isNotBlank() -> RelayTransportMode.LOCAL_WIFI_PORTAL
            else -> RelayTransportMode.ON_DEVICE_LOOPBACK
        }
        val initialStatus = when {
            !isAnywhere && _uiState.value.autoHotspotBoost ->
                "5GHz Direct Hotspot + Wi-Fi ready • Share key $code, QR, or tap NFC"
            !isAnywhere -> "Ready on Wi-Fi / 5GHz Direct • Share key $code, QR, or tap NFC"
            hasRelay -> "Live stream ready • Share key $code, link, or tap NFC anywhere"
            localUrl.isNotBlank() -> "Direct link & key $code ready • Checking router P2P..."
            else -> "Key $code ready • Share link, NFC tap, or connect Wi-Fi"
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
        syncHcePayloadWithActiveSession()

        // Always pre-warm a 5GHz Direct Hotspot in Nearby mode when Auto-Hotspot is ON
        // (even if already connected to a shared Wi-Fi router) so transfers bypass the router!
        if (!isAnywhere && (_uiState.value.autoHotspotBoost || cachedIp.isNullOrBlank()) &&
            wifiDirectManager.hasWifiDirectPermission() && wdGroup == null
        ) {
            engineScope.launch {
                val created = wifiDirectManager.ensureGroupCreated(timeoutMs = 5000L)
                if (created != null) {
                    refreshShareLinksWithWifiDirect()
                }
            }
        }

        // Probe fresh local IP, global IPv6, router UPnP, and STUN public endpoint in background
        engineScope.launch {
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
            val activeWd = wifiDirectManager.activeGroup.value
            val updatedDirectUrls = buildList {
                if (!freshIp.isNullOrBlank()) add("http://$freshIp:$port")
                if (activeWd != null) add("http://${activeWd.groupOwnerIp}:$port")
                if (!upnpUrl.isNullOrBlank()) add(upnpUrl)
                if (!globalIpv6.isNullOrBlank()) add("http://[$globalIpv6]:$port")
            }.distinct()

            val updatedLocalUrl = freshIp?.let { "http://$it:$port/?code=$code" }
                ?: activeWd?.let { "http://${it.groupOwnerIp}:$port/?code=$code" }
                ?: ""
            val updatedLocalPortal = if (isAnywhere) {
                relayWebUrl ?: updatedLocalUrl
            } else {
                updatedLocalUrl.ifBlank { relayWebUrl ?: "" }
            }
            val updatedShareLink = NetworkUtils.buildSmartShareLink(
                code = code,
                relayWebUrl = relayWebUrl,
                directUrls = updatedDirectUrls,
                wifiDirectSsid = activeWd?.ssid,
                wifiDirectPass = activeWd?.passphrase
            )

            _uiState.update { s ->
                val cur = s.activeSession
                if (cur == null || !cur.isSender || cur.code6Digit != code) {
                    return@update s.copy(localIpAddress = freshIp ?: s.localIpAddress)
                }
                val newStatus = when {
                    cur.state != TransferState.WAITING_FOR_RECEIVER -> cur.statusMessage
                    hasRelay -> cur.statusMessage
                    upnpUrl != null || globalIpv6 != null ->
                        "Direct P2P internet link ready! Tap Share Link, NFC, or key $code."
                    stunEndpoint != null && freshIp != null ->
                        "Wi-Fi + Public Net (${stunEndpoint.publicIp}) • Share Link or key $code"
                    freshIp != null ->
                        "Ready on Wi-Fi / Hotspot • Share key $code, link, or tap NFC"
                    activeWd != null ->
                        "5GHz Wi-Fi Direct ready • Tap NFC or scan QR without a router"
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
            syncHcePayloadWithActiveSession()
            if (hasRelay && updatedDirectUrls.isNotEmpty()) {
                relayClient.updateDirectUrls(code, updatedDirectUrls, activeWd?.ssid, activeWd?.passphrase)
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
                wdSsid = wdGroup?.ssid,
                wdPass = wdGroup?.passphrase,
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
                                        statusMessage = "Zero-Wait stream live! Share key $code, link, or tap NFC anywhere."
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
                    syncHcePayloadWithActiveSession()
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
                    syncHcePayloadWithActiveSession()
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
        val code = parsed.code
        if (code == null) {
            _selectedTab.value = MainTab.RECEIVE
            return
        }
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

        engineScope.launch {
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
            val peers = _uiState.value.nearbyPeers.filter { it.transport == NearbyTransport.LAN_WIFI }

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
                val enriched = fastDirect.copy(
                    wifiDirectSsid = fastDirect.wifiDirectSsid ?: parsed.wifiDirectSsid,
                    wifiDirectPass = fastDirect.wifiDirectPass ?: parsed.wifiDirectPass
                )
                val initialTransport = if (NetworkUtils.isDirectHotspotUrl(enriched.sourceUrl)) {
                    RelayTransportMode.WIFI_DIRECT_HOTSPOT
                } else {
                    RelayTransportMode.LOCAL_WIFI_PORTAL
                }
                deliverOffer(enriched, initialTransport)
                return@launch
            }

            // If out-of-band Wi-Fi Direct credentials are embedded (NFC Tap / Smart Link / WD Peer), connect at 5GHz!
            if (!parsed.wifiDirectSsid.isNullOrBlank() && !parsed.wifiDirectPass.isNullOrBlank()) {
                val goIp = wifiDirectManager.connectWithCredentials(parsed.wifiDirectSsid, parsed.wifiDirectPass)
                if (!goIp.isNullOrBlank()) {
                    val wdOffer = localServer.fetchOfferFromBaseUrl(
                        baseUrl = "http://$goIp:${LocalPortalServer.DEFAULT_PORT}",
                        timeoutMs = 2500L,
                        mode = ShareMode.NEARBY
                    )?.takeIf { it.code == code }
                    if (wdOffer != null) {
                        relayClient.cancelActive(notifyPeer = false, closeCode = 4000)
                        deliverOffer(
                            wdOffer.copy(
                                wifiDirectSsid = wdOffer.wifiDirectSsid ?: parsed.wifiDirectSsid,
                                wifiDirectPass = wdOffer.wifiDirectPass ?: parsed.wifiDirectPass
                            ),
                            RelayTransportMode.WIFI_DIRECT_HOTSPOT
                        )
                        return@launch
                    }
                }
            }

            if (relayResult != null && relayResult.isSuccess) {
                val (offer, transport) = relayResult.getOrThrow()
                val upgradedOffer = if (offer.directUrls.isNotEmpty()) {
                    probeFirstReachableDirectOffer(offer.directUrls, code, timeoutMs = 650L)
                        ?.let { match ->
                            match.copy(
                                mode = ShareMode.ANYWHERE,
                                directUrls = offer.directUrls,
                                wifiDirectSsid = match.wifiDirectSsid ?: offer.wifiDirectSsid,
                                wifiDirectPass = match.wifiDirectPass ?: offer.wifiDirectPass
                            )
                        }
                } else {
                    null
                }
                if (upgradedOffer != null) {
                    relayClient.cancelActive(notifyPeer = false, closeCode = 4000)
                    val t = if (NetworkUtils.isDirectHotspotUrl(upgradedOffer.sourceUrl)) {
                        RelayTransportMode.WIFI_DIRECT_HOTSPOT
                    } else {
                        RelayTransportMode.LOCAL_WIFI_PORTAL
                    }
                    deliverOffer(upgradedOffer, t)
                } else {
                    deliverOffer(offer, transport)
                }
                return@launch
            }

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
                    "Key $code wasn't found nearby. Ask sender to share link or tap phones via NFC."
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
                    winner.complete(
                        offer.copy(
                            wifiDirectSsid = offer.wifiDirectSsid ?: peer.wifiDirectSsid,
                            wifiDirectPass = offer.wifiDirectPass ?: peer.wifiDirectPass
                        )
                    )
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
        if (peer.transport == NearbyTransport.BLE_PROXIMITY) {
            _uiState.update {
                it.copy(
                    snackbarMessage = "${peer.name} spotted via BLE! Tap phones via NFC or share key ${active.code6Digit}."
                )
            }
            return
        }
        engineScope.launch {
            var targetHost = peer.host
            if (peer.transport == NearbyTransport.WIFI_DIRECT) {
                val goIp = when {
                    !peer.wifiDirectSsid.isNullOrBlank() && !peer.wifiDirectPass.isNullOrBlank() ->
                        wifiDirectManager.connectWithCredentials(peer.wifiDirectSsid, peer.wifiDirectPass)
                    !peer.deviceAddress.isNullOrBlank() ->
                        wifiDirectManager.connectToPeerAddress(peer.deviceAddress)
                    else -> null
                }
                if (goIp != null) targetHost = goIp
            }
            val sent = localServer.pushOfferInviteToPeer(
                peerHost = targetHost,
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
                        "Key ${active.code6Digit} ready — ask ${peer.name} to enter it or tap NFC."
                    }
                )
            }
        }
    }

    fun inspectNearbyPeerOffer(peer: NearbyPeer) {
        if (peer.transport == NearbyTransport.BLE_PROXIMITY) {
            val activeCode = peer.activeCode
            if (!activeCode.isNullOrBlank()) {
                connectWithCode(activeCode, autoAccept = false)
            } else {
                _uiState.update {
                    it.copy(snackbarMessage = "${peer.name} is nearby via BLE. Ask them to select files & tap Send or tap phones with NFC.")
                }
            }
            return
        }

        engineScope.launch {
            _uiState.update { it.copy(isLookingUpCode = true) }
            val resolvedHost = if (peer.transport == NearbyTransport.WIFI_DIRECT) {
                val connected = when {
                    !peer.wifiDirectSsid.isNullOrBlank() && !peer.wifiDirectPass.isNullOrBlank() ->
                        wifiDirectManager.connectWithCredentials(peer.wifiDirectSsid, peer.wifiDirectPass)
                    !peer.deviceAddress.isNullOrBlank() ->
                        wifiDirectManager.connectToPeerAddress(peer.deviceAddress)
                    else -> null
                }
                connected ?: peer.host
            } else {
                peer.host
            }

            val offer = localServer.fetchOfferFromPeer(resolvedHost, peer.port)
            if (offer != null) {
                val enriched = offer.copy(
                    wifiDirectSsid = offer.wifiDirectSsid ?: peer.wifiDirectSsid,
                    wifiDirectPass = offer.wifiDirectPass ?: peer.wifiDirectPass
                )
                val initialTransport = if (peer.transport == NearbyTransport.WIFI_DIRECT ||
                    NetworkUtils.isDirectHotspotUrl(enriched.sourceUrl)
                ) {
                    RelayTransportMode.WIFI_DIRECT_HOTSPOT
                } else {
                    RelayTransportMode.LOCAL_WIFI_PORTAL
                }
                TransferNotificationManager.showIncomingOfferNotification(appContext, enriched)
                _uiState.update {
                    it.copy(
                        isLookingUpCode = false,
                        pendingIncomingOffer = enriched,
                        pendingOfferTransport = initialTransport
                    )
                }
            } else {
                _uiState.update {
                    it.copy(
                        isLookingUpCode = false,
                        snackbarMessage = "${peer.name} isn't sharing files right now. Ask them to select files & tap Send."
                    )
                }
            }
        }
    }

    private suspend fun tryUpgradeOfferToDirectHotspot(
        offer: IncomingTransferOffer
    ): Pair<IncomingTransferOffer, Boolean> {
        if (!_uiState.value.autoHotspotBoost || !wifiDirectManager.hasWifiDirectPermission()) {
            return offer to false
        }
        if (NetworkUtils.isDirectHotspotUrl(offer.sourceUrl)) {
            return offer to true
        }

        // Resolve hotspot credentials from offer, nearby radar cache, or fresh /api/info re-probe
        var ssid = offer.wifiDirectSsid
        var pass = offer.wifiDirectPass
        if (ssid.isNullOrBlank() || pass.isNullOrBlank()) {
            val matchingPeer = _uiState.value.nearbyPeers.firstOrNull { p ->
                (p.activeCode != null && p.activeCode == offer.code) ||
                    p.name.equals(offer.senderName, ignoreCase = true)
            }
            if (matchingPeer != null) {
                ssid = ssid ?: matchingPeer.wifiDirectSsid
                pass = pass ?: matchingPeer.wifiDirectPass
            }
        }
        if ((ssid.isNullOrBlank() || pass.isNullOrBlank()) &&
            !offer.sourceUrl.isNullOrBlank() &&
            (offer.files.size > 1 || offer.totalBytes >= NetworkUtils.AUTO_HOTSPOT_MIN_SINGLE_FILE_BYTES)
        ) {
            val refreshed = localServer.fetchOfferFromBaseUrl(
                baseUrl = offer.sourceUrl,
                timeoutMs = 500L,
                mode = offer.mode
            )?.takeIf { it.code == offer.code }
            ssid = ssid ?: refreshed?.wifiDirectSsid
            pass = pass ?: refreshed?.wifiDirectPass
        }

        if (!NetworkUtils.shouldAutoSwitchToDirectHotspot(
                autoHotspotBoost = _uiState.value.autoHotspotBoost,
                shareMode = offer.mode,
                sourceUrl = offer.sourceUrl,
                wdSsid = ssid,
                wdPass = pass,
                totalBytes = offer.totalBytes,
                fileCount = offer.files.size,
                hasWifiDirectPermission = wifiDirectManager.hasWifiDirectPermission()
            )
        ) {
            return offer to false
        }

        _uiState.update { s ->
            s.copy(
                activeSession = s.activeSession?.copy(
                    statusMessage = "Connecting 5GHz Direct Hotspot (bypassing Wi-Fi router)..."
                )
            )
        }
        TransferForegroundService.updateProgress(
            appContext,
            "Connecting 5GHz Direct Hotspot",
            "Bypassing Wi-Fi router for max speed...",
            0,
            indeterminate = true
        )

        val goIp = wifiDirectManager.connectWithCredentials(
            ssid = ssid!!,
            passphrase = pass!!,
            timeoutMs = 5500L
        )
        if (!goIp.isNullOrBlank()) {
            val port = runCatching {
                offer.sourceUrl?.let { java.net.URI(it).port }?.takeIf { it > 0 }
            }.getOrNull() ?: LocalPortalServer.DEFAULT_PORT
            val wdBaseUrl = "http://$goIp:$port"
            var verified = localServer.fetchOfferFromBaseUrl(
                baseUrl = wdBaseUrl,
                timeoutMs = 1500L,
                mode = offer.mode
            )?.takeIf { it.code == offer.code }
            if (verified == null) {
                delay(280L)
                verified = localServer.fetchOfferFromBaseUrl(
                    baseUrl = wdBaseUrl,
                    timeoutMs = 1500L,
                    mode = offer.mode
                )?.takeIf { it.code == offer.code }
            }
            if (verified != null) {
                _uiState.update { s ->
                    s.copy(
                        activeSession = s.activeSession?.copy(
                            transportMode = RelayTransportMode.WIFI_DIRECT_HOTSPOT,
                            statusMessage = "5GHz Direct Hotspot connected • Router bypassed!"
                        )
                    )
                }
                return offer.copy(
                    sourceUrl = wdBaseUrl,
                    wifiDirectSsid = ssid,
                    wifiDirectPass = pass
                ) to true
            }
        }

        _uiState.update { s ->
            s.copy(
                activeSession = s.activeSession?.copy(
                    statusMessage = "Streaming via Wi-Fi LAN..."
                )
            )
        }
        return offer to false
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

        activeReceiveJob = engineScope.launch {
            var lanFallbackOffer = if (offer.sourceUrl != null && !NetworkUtils.isDirectHotspotUrl(offer.sourceUrl)) {
                offer
            } else {
                null
            }
            val (initialOffer, upgradedToHotspot) = tryUpgradeOfferToDirectHotspot(offer)
            var currentOffer = initialOffer
            var currentTransport = if (upgradedToHotspot) RelayTransportMode.WIFI_DIRECT_HOTSPOT else transport
            var triedLanFallback = false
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

                val upgrade = pendingDirectUpgradeOffer
                if (upgrade != null) {
                    pendingDirectUpgradeOffer = null
                    if (upgrade.sourceUrl != null && !NetworkUtils.isDirectHotspotUrl(upgrade.sourceUrl)) {
                        lanFallbackOffer = upgrade
                    }
                    val (upgradedOffer, isWd) = tryUpgradeOfferToDirectHotspot(upgrade)
                    currentOffer = upgradedOffer
                    currentTransport = if (isWd) RelayTransportMode.WIFI_DIRECT_HOTSPOT else RelayTransportMode.LOCAL_WIFI_PORTAL
                    _uiState.update { s ->
                        s.copy(
                            activeSession = s.activeSession?.copy(
                                transportMode = currentTransport,
                                statusMessage = if (isWd) {
                                    "Same Wi-Fi detected • Upgraded to 5GHz Direct Hotspot!"
                                } else {
                                    "Same Wi-Fi detected • Switched to Direct P2P!"
                                }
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

                if (NetworkUtils.isDirectHotspotUrl(currentOffer.sourceUrl) &&
                    lanFallbackOffer != null &&
                    !triedLanFallback
                ) {
                    triedLanFallback = true
                    currentOffer = lanFallbackOffer
                    currentTransport = RelayTransportMode.LOCAL_WIFI_PORTAL
                    _uiState.update { s ->
                        s.copy(
                            activeSession = s.activeSession?.copy(
                                transportMode = RelayTransportMode.LOCAL_WIFI_PORTAL,
                                statusMessage = "Direct Hotspot lost • Continuing via Wi-Fi LAN..."
                            )
                        )
                    }
                    continue
                }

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

                if (currentOffer.sourceUrl == null && relayReconnectAttempts < 1) {
                    relayReconnectAttempts++
                    val directCandidates = buildList {
                        addAll(currentOffer.directUrls)
                        _uiState.value.nearbyPeers
                            .filter { it.transport == NearbyTransport.LAN_WIFI }
                            .forEach { add("http://${it.host}:${it.port}") }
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
        wifiDirectManager.start(_uiState.value.deviceName, _uiState.value.portalPort, null)
        bleManager.start(
            deviceName = _uiState.value.deviceName,
            port = _uiState.value.portalPort,
            activeCode = null,
            hasWifiDirect = wifiDirectManager.activeGroup.value != null
        )
        _uiState.update {
            it.copy(
                activeSession = null,
                pendingIncomingOffer = null,
                preStagedBytes = 0L,
                preStageTotalBytes = 0L,
                isPreStaging = false
            )
        }
        syncHcePayloadWithActiveSession()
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

    private data class Quad<A, B, C, D>(val first: A, val second: B, val third: C, val fourth: D)

    companion object {
        private const val PREFS_NAME = "aerodrop_prefs"
        private const val KEY_THEME = "theme_mode"
        private const val KEY_DEVICE_NAME = "device_name"
        private const val KEY_RELAY_URL = "relay_url"
        private const val KEY_AUTO_HOTSPOT_BOOST = "auto_hotspot_boost"
        private const val KEY_HISTORY_JSON = "transfer_history_json"
        private const val MAX_HISTORY_ITEMS = 50

        @Volatile
        private var INSTANCE: AeroDropTransferEngine? = null

        fun getInstance(context: Context): AeroDropTransferEngine {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: AeroDropTransferEngine(context.applicationContext).also { INSTANCE = it }
            }
        }

        fun hasLiveSession(): Boolean {
            return INSTANCE?.isSessionLive() == true
        }
    }
}

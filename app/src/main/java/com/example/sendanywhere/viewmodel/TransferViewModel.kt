package com.example.sendanywhere.viewmodel

import android.app.Application
import android.net.Uri
import android.nfc.Tag
import androidx.lifecycle.AndroidViewModel
import com.example.sendanywhere.model.ActiveTransferSession
import com.example.sendanywhere.model.IncomingTransferOffer
import com.example.sendanywhere.model.NearbyPeer
import com.example.sendanywhere.model.RelayTransportMode
import com.example.sendanywhere.model.SelectedFileItem
import com.example.sendanywhere.model.ShareMode
import com.example.sendanywhere.model.TransferHistoryItem
import com.example.sendanywhere.network.LocalPortalServer
import com.example.sendanywhere.network.NetworkUtils
import com.example.sendanywhere.nfc.NfcAvailability
import com.example.sendanywhere.service.AeroDropTransferEngine
import com.example.sendanywhere.ui.theme.AppThemeMode
import kotlinx.coroutines.flow.StateFlow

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
    val isWifiDirectGroupActive: Boolean = false,
    val wifiDirectSsid: String? = null,
    val autoHotspotBoost: Boolean = true,
    val nfcAvailability: NfcAvailability = NfcAvailability(hasHardware = false, isEnabled = false),
    val showNfcSheet: Boolean = false,
    val nfcWriteStatus: String? = null,
    val nfcWriteModeReusable: Boolean = false,
    val showTextNoteSheet: Boolean = false,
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

    private val engine = AeroDropTransferEngine.getInstance(application.applicationContext)

    val selectedTab: StateFlow<MainTab> = engine.selectedTab
    val uiState: StateFlow<TransferUiState> = engine.uiState

    fun refreshNetwork(forceReconnect: Boolean = false) = engine.refreshNetwork(forceReconnect)
    fun refreshNfcAvailability() = engine.refreshNfcAvailability()
    fun selectTab(tab: MainTab) = engine.selectTab(tab)
    fun selectShareMode(mode: ShareMode) = engine.selectShareMode(mode)
    fun setThemeMode(mode: AppThemeMode) = engine.setThemeMode(mode)
    fun updateDeviceName(name: String) = engine.updateDeviceName(name)
    fun updateRelayServerUrl(url: String) = engine.updateRelayServerUrl(url)
    fun testRelayConnection(rawUrl: String) = engine.testRelayConnection(rawUrl)
    fun toggleCrossPlatformSheet(show: Boolean) = engine.toggleCrossPlatformSheet(show)
    fun toggleNfcSheet(show: Boolean) = engine.toggleNfcSheet(show)
    fun setNfcWriteModeReusable(reusable: Boolean) = engine.setNfcWriteModeReusable(reusable)
    fun toggleTextNoteSheet(show: Boolean) = engine.toggleTextNoteSheet(show)
    fun createAndAddTextNote(text: String, title: String? = null, startImmediately: Boolean = true) =
        engine.createAndAddTextNote(text, title, startImmediately)
    fun handleNfcTagInForeground(tag: Tag) = engine.handleNfcTagInForeground(tag)
    fun enableRouterFreeWifiDirectBoost() = engine.enableRouterFreeWifiDirectBoost()
    fun toggleAutoHotspotBoost(enabled: Boolean) = engine.toggleAutoHotspotBoost(enabled)
    fun clearSnackbar() = engine.clearSnackbar()
    fun addSelectedUris(uris: List<Uri>) = engine.addSelectedUris(uris)
    fun removeSelectedFile(id: String) = engine.removeSelectedFile(id)
    fun clearSelectedFiles() = engine.clearSelectedFiles()
    fun startSendSession(reuseCode: String? = null) = engine.startSendSession(reuseCode)
    fun updateReceiveCodeInput(value: String) = engine.updateReceiveCodeInput(value)
    fun handleIncomingShareLink(rawLink: String) = engine.handleIncomingShareLink(rawLink)
    fun connectWithCode(explicitInput: String? = null, autoAccept: Boolean = false) =
        engine.connectWithCode(explicitInput, autoAccept)
    fun sendToNearbyPeer(peer: NearbyPeer) = engine.sendToNearbyPeer(peer)
    fun inspectNearbyPeerOffer(peer: NearbyPeer) = engine.inspectNearbyPeerOffer(peer)
    fun acceptPendingOffer() = engine.acceptPendingOffer()
    fun declinePendingOffer() = engine.declinePendingOffer()
    fun cancelOrResetSession() = engine.cancelOrResetSession()
    fun clearHistory() = engine.clearHistory()

    // Intentionally do NOT stop AeroDropTransferEngine in onCleared():
    // active transfers and waiting offers stay alive in TransferForegroundService even when
    // MainActivity is closed or swiped away from Recents!
}

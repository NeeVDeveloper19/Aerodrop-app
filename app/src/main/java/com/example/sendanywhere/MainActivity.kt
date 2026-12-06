package com.example.sendanywhere

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import androidx.core.content.IntentCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.viewmodel.compose.viewModel
import com.example.sendanywhere.model.NearbyPeer
import com.example.sendanywhere.model.ShareMode
import com.example.sendanywhere.nfc.NfcShareManager
import com.example.sendanywhere.service.TransferNotificationManager
import com.example.sendanywhere.ui.components.CrossPlatformAndSettingsSheet
import com.example.sendanywhere.ui.components.FloatingBottomNav
import com.example.sendanywhere.ui.components.IncomingOfferBottomSheet
import com.example.sendanywhere.ui.components.LiquidGlassRootHost
import com.example.sendanywhere.ui.components.NfcTapAndWriteSheet
import com.example.sendanywhere.ui.components.TextNoteBeamSheet
import com.example.sendanywhere.ui.components.TopBrandBar
import com.example.sendanywhere.ui.screens.HistoryScreen
import com.example.sendanywhere.ui.screens.ReceiveScreen
import com.example.sendanywhere.ui.screens.SendScreen
import com.example.sendanywhere.ui.theme.AppThemeMode
import com.example.sendanywhere.ui.theme.LocalIsDarkTheme
import com.example.sendanywhere.ui.theme.SendAnywhereTheme
import com.example.sendanywhere.viewmodel.MainTab
import com.example.sendanywhere.viewmodel.TransferUiState
import com.example.sendanywhere.viewmodel.TransferViewModel
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {

    private val latestIntentState = mutableStateOf<Intent?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            window.isNavigationBarContrastEnforced = false
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            @Suppress("DEPRECATION")
            val highestMode = display?.supportedModes?.maxByOrNull { it.refreshRate }
            if (highestMode != null) {
                window.attributes = window.attributes.apply {
                    preferredDisplayModeId = highestMode.modeId
                    preferredRefreshRate = highestMode.refreshRate
                }
            }
        }
        latestIntentState.value = intent

        setContent {
            val viewModel: TransferViewModel = viewModel()
            val uiState by viewModel.uiState.collectAsState()
            val selectedTab by viewModel.selectedTab.collectAsState()
            val context = LocalContext.current
            val snackbarHostState = remember { SnackbarHostState() }
            val coroutineScope = rememberCoroutineScope()
            var localToast by remember { mutableStateOf<String?>(null) }
            val incomingIntent by latestIntentState

            LaunchedEffect(incomingIntent) {
                val activeIntent = incomingIntent ?: return@LaunchedEffect
                val sharedUris = extractSharedUris(activeIntent)
                if (sharedUris.isNotEmpty()) {
                    viewModel.addSelectedUris(sharedUris)
                    viewModel.selectTab(MainTab.SEND)
                }

                val requestedTab = activeIntent.getStringExtra(TransferNotificationManager.EXTRA_OPEN_TAB)
                when (requestedTab) {
                    "RECEIVE" -> viewModel.selectTab(MainTab.RECEIVE)
                    "HISTORY" -> viewModel.selectTab(MainTab.HISTORY)
                }

                val openFileUriStr = activeIntent.getStringExtra(TransferNotificationManager.EXTRA_OPEN_FILE_URI)
                if (!openFileUriStr.isNullOrBlank()) {
                    val mime = activeIntent.getStringExtra(TransferNotificationManager.EXTRA_OPEN_FILE_MIME) ?: "*/*"
                    openFileUri(context, Uri.parse(openFileUriStr), mime) { err ->
                        coroutineScope.launch { snackbarHostState.showSnackbar(err) }
                    }
                }

                val nfcUri = NfcShareManager.extractUriFromIntent(activeIntent)
                if (!nfcUri.isNullOrBlank() && !activeIntent.getBooleanExtra(EXTRA_INTENT_CONSUMED, false)) {
                    activeIntent.putExtra(EXTRA_INTENT_CONSUMED, true)
                    viewModel.handleIncomingShareLink(nfcUri)
                }

                val dataUri = activeIntent.dataString
                if (!dataUri.isNullOrBlank() &&
                    activeIntent.action == Intent.ACTION_VIEW &&
                    !activeIntent.getBooleanExtra(EXTRA_INTENT_CONSUMED, false)
                ) {
                    activeIntent.putExtra(EXTRA_INTENT_CONSUMED, true)
                    viewModel.handleIncomingShareLink(dataUri)
                }
            }

            // Reader mode active ONLY when writing a physical NFC tag or when user is on Receive tab.
            // On Send/Activity tabs without writer sheet, ReaderMode stays OFF so AeroDropHceService
            // emulates a Type 4 NDEF Tag cleanly for phone-to-phone Tap & Share!
            val lifecycleOwner = LocalLifecycleOwner.current
            DisposableEffect(lifecycleOwner, selectedTab, uiState.showNfcSheet) {
                fun syncReaderMode() {
                    val shouldRead = uiState.showNfcSheet || selectedTab == MainTab.RECEIVE
                    if (shouldRead) {
                        NfcShareManager.enableReaderMode(this@MainActivity) { tag ->
                            viewModel.handleNfcTagInForeground(tag)
                        }
                    } else {
                        NfcShareManager.disableReaderMode(this@MainActivity)
                    }
                }
                syncReaderMode()
                val observer = LifecycleEventObserver { _, event ->
                    when (event) {
                        Lifecycle.Event.ON_RESUME -> {
                            viewModel.refreshNfcAvailability()
                            syncReaderMode()
                        }
                        Lifecycle.Event.ON_PAUSE -> NfcShareManager.disableReaderMode(this@MainActivity)
                        else -> Unit
                    }
                }
                lifecycleOwner.lifecycle.addObserver(observer)
                onDispose {
                    lifecycleOwner.lifecycle.removeObserver(observer)
                    NfcShareManager.disableReaderMode(this@MainActivity)
                }
            }

            val filePickerLauncher = rememberLauncherForActivityResult(
                contract = ActivityResultContracts.OpenMultipleDocuments()
            ) { uris ->
                if (uris.isNotEmpty()) {
                    viewModel.addSelectedUris(uris)
                }
            }

            val mediaPickerLauncher = rememberLauncherForActivityResult(
                contract = ActivityResultContracts.PickMultipleVisualMedia()
            ) { uris ->
                if (uris.isNotEmpty()) {
                    viewModel.addSelectedUris(uris)
                }
            }

            val permissionLauncher = rememberLauncherForActivityResult(
                contract = ActivityResultContracts.RequestMultiplePermissions()
            ) {
                viewModel.refreshNetwork()
            }

            LaunchedEffect(Unit) {
                val perms = buildList {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        add(Manifest.permission.NEARBY_WIFI_DEVICES)
                        add(Manifest.permission.POST_NOTIFICATIONS)
                    } else {
                        add(Manifest.permission.ACCESS_FINE_LOCATION)
                    }
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                        add(Manifest.permission.BLUETOOTH_SCAN)
                        add(Manifest.permission.BLUETOOTH_ADVERTISE)
                        add(Manifest.permission.BLUETOOTH_CONNECT)
                    }
                    if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P) {
                        add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                    }
                }
                if (perms.isNotEmpty()) {
                    permissionLauncher.launch(perms.toTypedArray())
                }
            }

            LaunchedEffect(uiState.snackbarMessage, localToast) {
                val msg = uiState.snackbarMessage ?: localToast
                if (!msg.isNullOrBlank()) {
                    snackbarHostState.showSnackbar(msg)
                    viewModel.clearSnackbar()
                    localToast = null
                }
            }

            SendAnywhereTheme(themeMode = uiState.themeMode) {
                val isDark = LocalIsDarkTheme.current
                DisposableEffect(isDark) {
                    enableEdgeToEdge(
                        statusBarStyle = if (isDark) {
                            SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
                        } else {
                            SystemBarStyle.light(
                                android.graphics.Color.TRANSPARENT,
                                android.graphics.Color.TRANSPARENT
                            )
                        },
                        navigationBarStyle = if (isDark) {
                            SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
                        } else {
                            SystemBarStyle.light(
                                android.graphics.Color.TRANSPARENT,
                                android.graphics.Color.TRANSPARENT
                            )
                        }
                    )
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        window.isNavigationBarContrastEnforced = false
                    }
                    onDispose {}
                }
                SendAnywhereAppShell(
                    uiState = uiState,
                    selectedTab = selectedTab,
                    snackbarHostState = snackbarHostState,
                    onSelectTab = viewModel::selectTab,
                    onSelectMode = viewModel::selectShareMode,
                    onPickFiles = { filePickerLauncher.launch(arrayOf("*/*")) },
                    onPickMedia = {
                        mediaPickerLauncher.launch(
                            PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo)
                        )
                    },
                    onRemoveFile = viewModel::removeSelectedFile,
                    onClearFiles = viewModel::clearSelectedFiles,
                    onStartSend = viewModel::startSendSession,
                    onCancelSession = viewModel::cancelOrResetSession,
                    onRefreshNearby = viewModel::refreshNetwork,
                    onInspectPeer = viewModel::inspectNearbyPeerOffer,
                    onSendToPeer = viewModel::sendToNearbyPeer,
                    onCodeChange = viewModel::updateReceiveCodeInput,
                    onConnectWithCode = viewModel::connectWithCode,
                    onOpenUri = { uri, mime ->
                        openFileUri(context, uri, mime) { err ->
                            coroutineScope.launch { snackbarHostState.showSnackbar(err) }
                        }
                    },
                    onOpenLatestReceived = {
                        val session = uiState.activeSession
                        val uri = session?.savedFileUris?.firstOrNull()
                        val mime = session?.files?.firstOrNull()?.mimeType ?: "*/*"
                        uri?.let {
                            openFileUri(context, it, mime) { err ->
                                coroutineScope.launch { snackbarHostState.showSnackbar(err) }
                            }
                        }
                    },
                    onCopiedToast = { msg -> localToast = msg },
                    onOpenCrossPlatformSheet = { viewModel.toggleCrossPlatformSheet(show = true) },
                    onOpenNfcSheet = { viewModel.toggleNfcSheet(show = true) },
                    onOpenTextNoteSheet = { viewModel.toggleTextNoteSheet(show = true) },
                    onEnableWifiDirect = viewModel::enableRouterFreeWifiDirectBoost,
                    onToggleAutoHotspot = viewModel::toggleAutoHotspotBoost,
                    onClearHistory = viewModel::clearHistory
                )

                uiState.pendingIncomingOffer?.let { offer ->
                    IncomingOfferBottomSheet(
                        offer = offer,
                        onAccept = viewModel::acceptPendingOffer,
                        onDecline = viewModel::declinePendingOffer
                    )
                }

                if (uiState.showNfcSheet) {
                    val activeSend = uiState.activeSession?.takeIf { it.isSender }
                    NfcTapAndWriteSheet(
                        nfcAvailability = uiState.nfcAvailability,
                        hasActiveSendSession = activeSend != null,
                        activeCode = activeSend?.code6Digit,
                        isWifiDirectActive = uiState.isWifiDirectGroupActive,
                        nfcWriteModeReusable = uiState.nfcWriteModeReusable,
                        nfcWriteStatus = uiState.nfcWriteStatus,
                        onSetWriteModeReusable = viewModel::setNfcWriteModeReusable,
                        onEnableWifiDirect = viewModel::enableRouterFreeWifiDirectBoost,
                        onDismiss = { viewModel.toggleNfcSheet(show = false) }
                    )
                }

                if (uiState.showTextNoteSheet) {
                    TextNoteBeamSheet(
                        onSendTextNote = { title, body ->
                            viewModel.createAndAddTextNote(
                                text = body,
                                title = title.takeIf { it.isNotBlank() },
                                startImmediately = true
                            )
                        },
                        onDismiss = { viewModel.toggleTextNoteSheet(show = false) }
                    )
                }

                if (uiState.showCrossPlatformSheet) {
                    CrossPlatformAndSettingsSheet(
                        deviceName = uiState.deviceName,
                        relayUrl = uiState.relayServerUrl,
                        webPortalUrl = uiState.webPortalBaseUrl,
                        themeMode = uiState.themeMode,
                        isTestingRelay = uiState.isTestingRelay,
                        relayTestStatus = uiState.relayTestStatus,
                        onTestRelay = viewModel::testRelayConnection,
                        onUpdateDeviceName = viewModel::updateDeviceName,
                        onUpdateRelayUrl = viewModel::updateRelayServerUrl,
                        onSelectTheme = viewModel::setThemeMode,
                        onDismiss = { viewModel.toggleCrossPlatformSheet(show = false) }
                    )
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        latestIntentState.value = intent
    }

    private fun extractSharedUris(intent: Intent?): List<Uri> {
        if (intent == null) return emptyList()
        return when (intent.action) {
            Intent.ACTION_SEND -> {
                val uri = IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)
                listOfNotNull(uri)
            }
            Intent.ACTION_SEND_MULTIPLE -> {
                IntentCompat.getParcelableArrayListExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)
                    .orEmpty()
            }
            else -> emptyList()
        }
    }

    private fun openFileUri(
        context: android.content.Context,
        uri: Uri,
        mimeType: String,
        onError: (String) -> Unit
    ) {
        try {
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, mimeType.ifBlank { "*/*" })
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            context.startActivity(Intent.createChooser(intent, "Open Received File"))
        } catch (_: Exception) {
            onError("Saved in Downloads/AeroDrop")
        }
    }

    companion object {
        private const val EXTRA_INTENT_CONSUMED = "aerodrop_intent_consumed"
    }
}

@Composable
fun SendAnywhereAppShell(
    uiState: TransferUiState,
    selectedTab: MainTab = uiState.selectedTab,
    snackbarHostState: SnackbarHostState,
    onSelectTab: (MainTab) -> Unit,
    onSelectMode: (ShareMode) -> Unit,
    onPickFiles: () -> Unit,
    onPickMedia: () -> Unit,
    onRemoveFile: (String) -> Unit,
    onClearFiles: () -> Unit,
    onStartSend: () -> Unit,
    onCancelSession: () -> Unit,
    onRefreshNearby: () -> Unit,
    onInspectPeer: (NearbyPeer) -> Unit,
    onSendToPeer: (NearbyPeer) -> Unit = onInspectPeer,
    onCodeChange: (String) -> Unit,
    onConnectWithCode: (String?) -> Unit,
    onOpenUri: (Uri, String) -> Unit,
    onOpenLatestReceived: () -> Unit,
    onCopiedToast: (String) -> Unit,
    onOpenCrossPlatformSheet: () -> Unit,
    onOpenNfcSheet: () -> Unit = {},
    onOpenTextNoteSheet: () -> Unit = {},
    onEnableWifiDirect: () -> Unit = {},
    onToggleAutoHotspot: (Boolean) -> Unit = {},
    onClearHistory: () -> Unit = {}
) {
    val density = LocalDensity.current
    val statusTop = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
    var topBarHeightPx by remember { mutableIntStateOf(0) }
    var bottomBarHeightPx by remember { mutableIntStateOf(0) }

    val topContentPadding = remember(topBarHeightPx, statusTop, density) {
        if (topBarHeightPx > 0) {
            with(density) { topBarHeightPx.toDp() } + 2.dp
        } else {
            statusTop + 72.dp
        }
    }
    val bottomContentPadding = remember(bottomBarHeightPx, density) {
        if (bottomBarHeightPx > 0) {
            with(density) { bottomBarHeightPx.toDp() } + 16.dp
        } else {
            112.dp
        }
    }

    LiquidGlassRootHost(
        wallpaperContent = {
            val contentInsets = PaddingValues(top = topContentPadding, bottom = bottomContentPadding)

            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .clipToBounds(),
                contentAlignment = Alignment.TopCenter
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxHeight()
                        .fillMaxWidth()
                        .widthIn(max = 580.dp)
                ) {
                    MainTab.entries.forEach { tab ->
                        val isCurrent = tab == selectedTab
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .zIndex(if (isCurrent) 1f else 0f)
                                .graphicsLayer {
                                    alpha = if (isCurrent) 1f else 0f
                                }
                                .focusProperties { canFocus = isCurrent }
                                .pointerInput(isCurrent) {
                                    if (!isCurrent) {
                                        awaitPointerEventScope {
                                            while (true) {
                                                val event = awaitPointerEvent(PointerEventPass.Initial)
                                                event.changes.forEach { it.consume() }
                                            }
                                        }
                                    }
                                }
                        ) {
                            when (tab) {
                                MainTab.SEND -> SendScreen(
                                    uiState = uiState,
                                    contentPadding = contentInsets,
                                    onSelectMode = onSelectMode,
                                    onPickFiles = onPickFiles,
                                    onPickMedia = onPickMedia,
                                    onRemoveFile = onRemoveFile,
                                    onClearFiles = onClearFiles,
                                    onStartSend = onStartSend,
                                    onCancelSession = onCancelSession,
                                    onRefreshNearby = onRefreshNearby,
                                    onInspectPeer = onSendToPeer,
                                    onOpenRelaySetup = onOpenCrossPlatformSheet,
                                    onOpenNfcSheet = onOpenNfcSheet,
                                    onOpenTextNoteSheet = onOpenTextNoteSheet,
                                    onEnableWifiDirect = onEnableWifiDirect,
                                    onToggleAutoHotspot = onToggleAutoHotspot,
                                    onCopiedToast = onCopiedToast
                                )
                                MainTab.RECEIVE -> ReceiveScreen(
                                    uiState = uiState,
                                    contentPadding = contentInsets,
                                    isTabActive = selectedTab == MainTab.RECEIVE,
                                    onSelectMode = onSelectMode,
                                    onCodeChange = onCodeChange,
                                    onConnectWithCode = onConnectWithCode,
                                    onCancelSession = onCancelSession,
                                    onRefreshNearby = onRefreshNearby,
                                    onInspectPeer = onInspectPeer,
                                    onOpenReceivedFile = onOpenLatestReceived,
                                    onEnableWifiDirect = onEnableWifiDirect,
                                    onToggleAutoHotspot = onToggleAutoHotspot,
                                    onCopiedToast = onCopiedToast
                                )
                                MainTab.HISTORY -> HistoryScreen(
                                    history = uiState.history,
                                    contentPadding = contentInsets,
                                    onOpenUri = onOpenUri,
                                    onClearHistory = onClearHistory
                                )
                            }
                        }
                    }
                }
            }
        },
        overlayChrome = {
            Box(modifier = Modifier.fillMaxSize()) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .align(Alignment.TopCenter)
                        .onSizeChanged { topBarHeightPx = it.height }
                        .statusBarsPadding(),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    TopBrandBar(
                        deviceName = uiState.deviceName,
                        isWifiConnected = uiState.isWifiConnected,
                        onOpenCrossPlatformSheet = onOpenCrossPlatformSheet
                    )
                }

                SnackbarHost(
                    hostState = snackbarHostState,
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .padding(bottom = bottomContentPadding)
                        .widthIn(max = 560.dp)
                )

                FloatingBottomNav(
                    selectedTab = selectedTab,
                    onSelectTab = onSelectTab,
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .onSizeChanged { bottomBarHeightPx = it.height }
                )
            }
        }
    )
}

@Preview(showBackground = true)
@Composable
fun SendScreenPreview() {
    SendAnywhereTheme(themeMode = AppThemeMode.DARK) {
        SendAnywhereAppShell(
            uiState = TransferUiState(
                deviceName = "Pixel 9 Pro",
                localIpAddress = "192.168.1.42",
                isWifiConnected = true,
            ),
            snackbarHostState = remember { SnackbarHostState() },
            onSelectTab = {},
            onSelectMode = {},
            onPickFiles = {},
            onPickMedia = {},
            onRemoveFile = {},
            onClearFiles = {},
            onStartSend = {},
            onCancelSession = {},
            onRefreshNearby = {},
            onInspectPeer = {},
            onCodeChange = {},
            onConnectWithCode = {},
            onOpenUri = { _, _ -> },
            onOpenLatestReceived = {},
            onCopiedToast = {},
            onOpenCrossPlatformSheet = {}
        )
    }
}

@Preview(showBackground = true, widthDp = 320, heightDp = 640)
@Composable
fun CompactPhoneSendPreview() {
    SendAnywhereTheme(themeMode = AppThemeMode.DARK) {
        SendAnywhereAppShell(
            uiState = TransferUiState(
                deviceName = "Compact Phone",
                localIpAddress = "192.168.1.42",
                isWifiConnected = true,
            ),
            snackbarHostState = remember { SnackbarHostState() },
            onSelectTab = {},
            onSelectMode = {},
            onPickFiles = {},
            onPickMedia = {},
            onRemoveFile = {},
            onClearFiles = {},
            onStartSend = {},
            onCancelSession = {},
            onRefreshNearby = {},
            onInspectPeer = {},
            onCodeChange = {},
            onConnectWithCode = {},
            onOpenUri = { _, _ -> },
            onOpenLatestReceived = {},
            onCopiedToast = {},
            onOpenCrossPlatformSheet = {}
        )
    }
}

@Preview(showBackground = true, widthDp = 700, heightDp = 900)
@Composable
fun TabletSendPreview() {
    SendAnywhereTheme(themeMode = AppThemeMode.DARK) {
        SendAnywhereAppShell(
            uiState = TransferUiState(
                deviceName = "Galaxy Tab",
                localIpAddress = "192.168.1.42",
                isWifiConnected = true,
            ),
            snackbarHostState = remember { SnackbarHostState() },
            onSelectTab = {},
            onSelectMode = {},
            onPickFiles = {},
            onPickMedia = {},
            onRemoveFile = {},
            onClearFiles = {},
            onStartSend = {},
            onCancelSession = {},
            onRefreshNearby = {},
            onInspectPeer = {},
            onCodeChange = {},
            onConnectWithCode = {},
            onOpenUri = { _, _ -> },
            onOpenLatestReceived = {},
            onCopiedToast = {},
            onOpenCrossPlatformSheet = {}
        )
    }
}

@Preview(showBackground = true)
@Composable
fun ReceiveScreenLightPreview() {
    SendAnywhereTheme(themeMode = AppThemeMode.LIGHT) {
        SendAnywhereAppShell(
            uiState = TransferUiState(
                selectedTab = MainTab.RECEIVE,
                themeMode = AppThemeMode.LIGHT,
                deviceName = "Pixel 9 Pro",
                localIpAddress = "192.168.1.42",
                isWifiConnected = true,
                receiveCodeInput = "4829",
            ),
            snackbarHostState = remember { SnackbarHostState() },
            onSelectTab = {},
            onSelectMode = {},
            onPickFiles = {},
            onPickMedia = {},
            onRemoveFile = {},
            onClearFiles = {},
            onStartSend = {},
            onCancelSession = {},
            onRefreshNearby = {},
            onInspectPeer = {},
            onCodeChange = {},
            onConnectWithCode = {},
            onOpenUri = { _, _ -> },
            onOpenLatestReceived = {},
            onCopiedToast = {},
            onOpenCrossPlatformSheet = {}
        )
    }
}

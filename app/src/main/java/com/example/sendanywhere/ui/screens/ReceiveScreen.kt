package com.example.sendanywhere.ui.screens

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.LocalTextSelectionColors
import androidx.compose.foundation.text.selection.TextSelectionColors
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Bolt
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.ContentPaste
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.Nfc
import androidx.compose.material.icons.rounded.PhoneIphone
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.sendanywhere.model.NearbyPeer
import com.example.sendanywhere.model.ShareMode
import com.example.sendanywhere.network.NetworkUtils
import com.example.sendanywhere.nfc.NfcShareManager
import com.example.sendanywhere.ui.components.ActiveTransferProgressCard
import com.example.sendanywhere.ui.components.GlassBentoCard
import com.example.sendanywhere.ui.components.LiquidGlassTier
import com.example.sendanywhere.ui.components.LiquidLensBox
import com.example.sendanywhere.ui.components.ModeSegmentedPill
import com.example.sendanywhere.ui.components.RadarScannerCard
import com.example.sendanywhere.ui.theme.CoralRose
import com.example.sendanywhere.ui.theme.CyberCyan
import com.example.sendanywhere.ui.theme.EmeraldMint
import com.example.sendanywhere.ui.theme.LiquidBlue
import com.example.sendanywhere.viewmodel.TransferUiState

@Composable
fun ReceiveScreen(
    uiState: TransferUiState,
    contentPadding: PaddingValues,
    isTabActive: Boolean = true,
    onSelectMode: (ShareMode) -> Unit,
    onCodeChange: (String) -> Unit,
    onConnectWithCode: (String?) -> Unit,
    onCancelSession: () -> Unit,
    onRefreshNearby: () -> Unit,
    onInspectPeer: (NearbyPeer) -> Unit,
    onOpenReceivedFile: () -> Unit,
    onEnableWifiDirect: () -> Unit = {},
    onToggleAutoHotspot: (Boolean) -> Unit = {},
    onCopiedToast: (String) -> Unit,
) {
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    val focusRequester = remember { FocusRequester() }
    var isCodeFocused by remember { mutableStateOf(false) }

    val receiveSession = uiState.activeSession?.takeIf { !it.isSender }
    val outgoingTestKey = uiState.activeSession?.takeIf { it.isSender }?.code6Digit

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .imePadding(),
        contentPadding = PaddingValues(
            start = 16.dp,
            end = 16.dp,
            top = contentPadding.calculateTopPadding(),
            bottom = contentPadding.calculateBottomPadding()
        ),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item(key = "receive_mode_pill", contentType = "mode_pill") {
            ModeSegmentedPill(
                selectedMode = uiState.shareMode,
                onSelectMode = onSelectMode
            )
        }

        if (uiState.nfcAvailability.hasHardware) {
            item(key = "receive_nfc_ready_pill", contentType = "nfc_ready_pill") {
                val nfcEnabled = uiState.nfcAvailability.isEnabled
                LiquidLensBox(
                    modifier = Modifier.fillMaxWidth(),
                    tier = LiquidGlassTier.SUBTLE_INSET,
                    cornerRadius = 18.dp,
                    tintColor = if (nfcEnabled) EmeraldMint else CoralRose,
                    tintAlpha = 0.14f,
                    onClick = if (!nfcEnabled) {
                        { NfcShareManager.openNfcSettings(context) }
                    } else null
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 14.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Nfc,
                            contentDescription = null,
                            tint = if (nfcEnabled) EmeraldMint else CoralRose,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(10.dp))
                        Text(
                            text = if (nfcEnabled) {
                                "NFC Tap Ready • Hold sender phone or tag back-to-back to auto-receive"
                            } else {
                                "NFC is Off • Tap to turn on Touch & Receive"
                            },
                            style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                            color = if (nfcEnabled) EmeraldMint else CoralRose
                        )
                    }
                }
            }
        }

        if (receiveSession != null) {
            item(key = "receive_active_progress", contentType = "active_progress") {
                ActiveTransferProgressCard(
                    session = receiveSession,
                    onCancelOrDone = onCancelSession,
                    onOpenReceivedFile = onOpenReceivedFile
                )
            }
        }

        item(key = "receive_code_card", contentType = "code_card") {
            GlassBentoCard(highlightBorder = true) {
                BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
                    val isNarrow = maxWidth < 310.dp
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = if (isNarrow) "Stream Key" else "6-Digit Stream Key",
                            style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold),
                            modifier = Modifier.weight(1f),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                            if (uiState.receiveCodeInput.isNotEmpty()) {
                                LiquidLensBox(
                                    tier = LiquidGlassTier.SUBTLE_INSET,
                                    cornerRadius = 999.dp,
                                    onClick = {
                                        onCodeChange("")
                                        focusRequester.requestFocus()
                                        keyboard?.show()
                                    }
                                ) {
                                    Row(
                                        modifier = Modifier.padding(horizontal = 9.dp, vertical = 6.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Icon(
                                            imageVector = Icons.Rounded.Close,
                                            contentDescription = "Clear Key",
                                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                            modifier = Modifier.size(14.dp)
                                        )
                                        Spacer(modifier = Modifier.width(3.dp))
                                        Text(
                                            "Clear",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 1,
                                            softWrap = false
                                        )
                                    }
                                }
                            }
                            LiquidLensBox(
                                tier = LiquidGlassTier.SUBTLE_INSET,
                                cornerRadius = 999.dp,
                                onClick = {
                                    val raw = clipboard.getText()?.text.orEmpty()
                                    val parsed = NetworkUtils.parseShareInput(raw)
                                    if (parsed.code != null) {
                                        if (parsed.relayWsUrl != null || parsed.directUrls.isNotEmpty() || parsed.directHttpUrl != null) {
                                            onConnectWithCode(raw)
                                        } else {
                                            onCodeChange(parsed.code)
                                        }
                                    } else {
                                        onCopiedToast("Copy a 6-digit key or link first")
                                    }
                                }
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.ContentPaste,
                                        contentDescription = "Paste Key",
                                        tint = CyberCyan,
                                        modifier = Modifier.size(14.dp)
                                    )
                                    Spacer(modifier = Modifier.width(4.dp))
                                    Text(
                                        "Paste",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = CyberCyan,
                                        maxLines = 1,
                                        softWrap = false
                                    )
                                }
                            }
                        }
                    }
                }
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = "Enter the 6-digit key or paste an AeroDrop share link.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                Spacer(modifier = Modifier.height(14.dp))

                val transparentSelection = remember {
                    TextSelectionColors(
                        handleColor = Color.Transparent,
                        backgroundColor = Color.Transparent
                    )
                }
                val codeValue = TextFieldValue(
                    text = uiState.receiveCodeInput,
                    selection = TextRange(uiState.receiveCodeInput.length)
                )

                CompositionLocalProvider(LocalTextSelectionColors provides transparentSelection) {
                    BasicTextField(
                        value = codeValue,
                        onValueChange = { tfv ->
                            val clean = tfv.text.filter { it.isDigit() }.take(6)
                            if (clean != uiState.receiveCodeInput) {
                                onCodeChange(clean)
                            }
                        },
                        singleLine = true,
                        cursorBrush = SolidColor(Color.Transparent),
                        modifier = Modifier
                            .fillMaxWidth()
                            .focusRequester(focusRequester)
                            .onFocusChanged { isCodeFocused = it.isFocused },
                        keyboardOptions = KeyboardOptions(
                            keyboardType = KeyboardType.Number,
                            imeAction = ImeAction.Done
                        ),
                        keyboardActions = KeyboardActions(
                            onDone = {
                                keyboard?.hide()
                                onConnectWithCode(null)
                            }
                        ),
                        decorationBox = {
                            val interaction = remember { MutableInteractionSource() }
                            BoxWithConstraints(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable(
                                        interactionSource = interaction,
                                        indication = null
                                    ) {
                                        focusRequester.requestFocus()
                                        keyboard?.show()
                                    }
                            ) {
                                val gap = if (maxWidth < 320.dp) 6.dp else 8.dp
                                val slotWidth = (maxWidth - gap * 5) / 6
                                val slotHeight = (slotWidth * 1.16f).coerceIn(48.dp, 60.dp)
                                val digitFont = if (maxWidth < 320.dp) 20.sp else 24.sp
                                val slotRadius = if (maxWidth < 320.dp) 13.dp else 16.dp

                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(gap)
                                ) {
                                    val currentLen = uiState.receiveCodeInput.length
                                    for (i in 0 until 6) {
                                        val char = uiState.receiveCodeInput.getOrNull(i)?.toString() ?: ""
                                        val isFocusedSlot = isCodeFocused && i == currentLen.coerceAtMost(5)
                                        val showBlinkingCursor = isCodeFocused && i == currentLen

                                        LiquidLensBox(
                                            modifier = Modifier
                                                .weight(1f)
                                                .height(slotHeight),
                                            tier = LiquidGlassTier.SUBTLE_INSET,
                                            cornerRadius = slotRadius,
                                            highlightBorder = char.isNotEmpty() || isFocusedSlot,
                                            tintColor = if (isFocusedSlot) CyberCyan else Color.Unspecified,
                                            tintAlpha = if (isFocusedSlot) 0.14f else null
                                        ) {
                                            Box(
                                                modifier = Modifier.fillMaxSize(),
                                                contentAlignment = Alignment.Center
                                            ) {
                                                if (char.isNotEmpty()) {
                                                    Text(
                                                        text = char,
                                                        style = MaterialTheme.typography.headlineMedium.copy(
                                                            fontSize = digitFont,
                                                            fontWeight = FontWeight.ExtraBold,
                                                            fontFeatureSettings = "tnum"
                                                        ),
                                                        color = MaterialTheme.colorScheme.onBackground
                                                    )
                                                } else if (showBlinkingCursor) {
                                                    BlinkingCodeCaret()
                                                } else {
                                                    Text(
                                                        text = "•",
                                                        style = MaterialTheme.typography.headlineMedium.copy(
                                                            fontSize = digitFont,
                                                            fontWeight = FontWeight.Bold
                                                        ),
                                                        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.45f)
                                                    )
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    )
                }

                if (outgoingTestKey != null) {
                    Spacer(modifier = Modifier.height(12.dp))
                    LiquidLensBox(
                        modifier = Modifier.fillMaxWidth(),
                        tier = LiquidGlassTier.SUBTLE_INSET,
                        cornerRadius = 16.dp,
                        tintColor = EmeraldMint,
                        tintAlpha = 0.18f,
                        onClick = {
                            onCodeChange(outgoingTestKey)
                            onConnectWithCode(outgoingTestKey)
                        }
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Bolt,
                                contentDescription = null,
                                tint = EmeraldMint,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = "Test active outgoing key ($outgoingTestKey) right now",
                                style = MaterialTheme.typography.labelLarge,
                                color = EmeraldMint,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }

                Spacer(modifier = Modifier.height(14.dp))

                val canConnect = (uiState.receiveCodeInput.length == 6 && !uiState.isLookingUpCode)
                LiquidLensBox(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(54.dp),
                    tier = LiquidGlassTier.ELEVATED_CONTROL,
                    cornerRadius = 999.dp,
                    tintColor = LiquidBlue,
                    tintAlpha = if (canConnect) 0.72f else 0.24f,
                    highlightBorder = canConnect,
                    viscousInteractive = canConnect,
                    onClick = if (canConnect) {
                        {
                            keyboard?.hide()
                            onConnectWithCode(null)
                        }
                    } else {
                        null
                    }
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(horizontal = 16.dp),
                        horizontalArrangement = Arrangement.Center,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        if (uiState.isLookingUpCode) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(20.dp),
                                color = Color.White,
                                strokeWidth = 2.5.dp
                            )
                            Spacer(modifier = Modifier.width(10.dp))
                            Text(
                                text = "Connecting to Sender...",
                                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                                color = Color.White,
                                maxLines = 1,
                                softWrap = false
                            )
                        } else {
                            val labelColor = if (canConnect) Color.White else MaterialTheme.colorScheme.onBackground.copy(alpha = 0.55f)
                            Icon(Icons.Rounded.Download, contentDescription = null, tint = labelColor)
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = "Find & Download",
                                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                                color = labelColor,
                                maxLines = 1,
                                softWrap = false,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
            }
        }

        item(key = "receive_apple_card", contentType = "apple_card") {
            GlassBentoCard {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        modifier = Modifier
                            .size(38.dp)
                            .clip(androidx.compose.foundation.shape.CircleShape)
                            .background(LiquidBlue.copy(alpha = 0.20f)),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.PhoneIphone,
                            contentDescription = null,
                            tint = CyberCyan,
                            modifier = Modifier.size(20.dp)
                        )
                    }
                    Spacer(modifier = Modifier.width(12.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Receive from iPhone, iPad, or Mac",
                            style = MaterialTheme.typography.titleMedium
                        )
                        Text(
                            text = "Open Safari on Apple device & visit the URL below to upload directly to this phone:",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
                Spacer(modifier = Modifier.height(10.dp))
                LiquidLensBox(
                    modifier = Modifier.fillMaxWidth(),
                    tier = LiquidGlassTier.SUBTLE_INSET,
                    cornerRadius = 16.dp
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 14.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            text = uiState.webPortalBaseUrl,
                            style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                            color = CyberCyan,
                            modifier = Modifier.weight(1f),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        IconButton(
                            onClick = {
                                clipboard.setText(AnnotatedString(uiState.webPortalBaseUrl))
                                onCopiedToast("Copied ${uiState.webPortalBaseUrl}")
                            }
                        ) {
                            Icon(Icons.Rounded.ContentCopy, contentDescription = "Copy portal link")
                        }
                    }
                }
            }
        }

        item(key = "receive_radar_card", contentType = "radar_card") {
            RadarScannerCard(
                peers = uiState.nearbyPeers,
                isReceiveScreen = true,
                isActive = isTabActive,
                isWifiDirectActive = uiState.isWifiDirectGroupActive,
                autoHotspotBoost = uiState.autoHotspotBoost,
                onToggleAutoHotspot = onToggleAutoHotspot,
                onEnableWifiDirect = onEnableWifiDirect,
                onPeerClick = onInspectPeer,
                onRefresh = onRefreshNearby
            )
        }
    }
}

@Composable
private fun BlinkingCodeCaret() {
    val transition = rememberInfiniteTransition(label = "codeCaret")
    val alpha by transition.animateFloat(
        initialValue = 1f,
        targetValue = 0.15f,
        animationSpec = infiniteRepeatable(tween(520, easing = LinearEasing), RepeatMode.Reverse),
        label = "caretAlpha"
    )
    Box(
        modifier = Modifier
            .width(2.5.dp)
            .height(24.dp)
            .graphicsLayer { this.alpha = alpha }
            .clip(RoundedCornerShape(99.dp))
            .background(CyberCyan)
    )
}

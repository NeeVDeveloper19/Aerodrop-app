package com.example.sendanywhere.ui.screens

import android.content.Intent
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Chat
import androidx.compose.material.icons.rounded.Bolt
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.EditNote
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.Nfc
import androidx.compose.material.icons.rounded.PhotoLibrary
import androidx.compose.material.icons.rounded.Public
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material.icons.rounded.UploadFile
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.sendanywhere.model.FormatUtils
import com.example.sendanywhere.model.NearbyPeer
import com.example.sendanywhere.model.ShareMode
import com.example.sendanywhere.network.NetworkUtils
import com.example.sendanywhere.ui.components.ActiveTransferProgressCard
import com.example.sendanywhere.ui.components.GlassBentoCard
import com.example.sendanywhere.ui.components.LiquidGlassTier
import com.example.sendanywhere.ui.components.LiquidLensBox
import com.example.sendanywhere.ui.components.ModeSegmentedPill
import com.example.sendanywhere.ui.components.RadarScannerCard
import com.example.sendanywhere.ui.components.ZeroWaitPipelineBanner
import com.example.sendanywhere.ui.components.fileIconForMime
import com.example.sendanywhere.ui.theme.CyberCyan
import com.example.sendanywhere.ui.theme.EmeraldMint
import com.example.sendanywhere.ui.theme.IndigoPulse
import com.example.sendanywhere.ui.theme.LiquidBlue
import com.example.sendanywhere.utils.QrCodeGenerator
import com.example.sendanywhere.viewmodel.TransferUiState

@Composable
fun SendScreen(
    uiState: TransferUiState,
    contentPadding: PaddingValues,
    onSelectMode: (ShareMode) -> Unit,
    onPickFiles: () -> Unit,
    onPickMedia: () -> Unit,
    onRemoveFile: (String) -> Unit,
    onClearFiles: () -> Unit,
    onStartSend: () -> Unit,
    onCancelSession: () -> Unit,
    onRefreshNearby: () -> Unit,
    onInspectPeer: (NearbyPeer) -> Unit,
    onOpenRelaySetup: () -> Unit,
    onOpenNfcSheet: () -> Unit = {},
    onOpenTextNoteSheet: () -> Unit = {},
    onEnableWifiDirect: () -> Unit = {},
    onToggleAutoHotspot: (Boolean) -> Unit = {},
    onCopiedToast: (String) -> Unit
) {
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val haptic = LocalHapticFeedback.current
    val session = uiState.activeSession?.takeIf { it.isSender }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(
            start = 16.dp,
            end = 16.dp,
            top = contentPadding.calculateTopPadding(),
            bottom = contentPadding.calculateBottomPadding()
        ),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item(key = "send_mode_pill", contentType = "mode_pill") {
            ModeSegmentedPill(
                selectedMode = uiState.shareMode,
                onSelectMode = onSelectMode
            )
        }

        item(key = "send_pipeline_banner", contentType = "pipeline_banner") {
            ZeroWaitPipelineBanner(
                mode = uiState.shareMode,
                isGlobalRelayConfigured = uiState.isGlobalRelayConfigured,
                autoHotspotBoost = uiState.autoHotspotBoost,
                onToggleAutoHotspot = onToggleAutoHotspot,
                onConfigureRelay = onOpenRelaySetup
            )
        }

        if (session != null) {
            item(key = "send_session_card", contentType = "session_card") {
                val qrContent = session.localPortalUrl.ifBlank { session.universalShareUrl }
                val qrBitmap = remember(qrContent) { QrCodeGenerator.generateQrBitmap(qrContent, 420) }

                GlassBentoCard(highlightBorder = true) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "6-Digit Stream Key",
                                style = MaterialTheme.typography.labelLarge,
                                color = CyberCyan
                            )
                            Text(
                                text = "Share key or QR with Android or iPhone",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        IconButton(
                            onClick = {
                                clipboard.setText(AnnotatedString(session.code6Digit))
                                onCopiedToast("Copied key ${session.code6Digit}")
                            }
                        ) {
                            Icon(Icons.Rounded.ContentCopy, contentDescription = "Copy key")
                        }
                    }

                    Spacer(modifier = Modifier.height(10.dp))

                    LiquidLensBox(
                        modifier = Modifier.fillMaxWidth(),
                        tier = LiquidGlassTier.ELEVATED_CONTROL,
                        cornerRadius = 22.dp,
                        tintColor = LiquidBlue,
                        tintAlpha = 0.24f,
                        highlightBorder = true,
                        onClick = {
                            clipboard.setText(AnnotatedString(session.code6Digit))
                            onCopiedToast("Copied key ${session.code6Digit}")
                        }
                    ) {
                        BoxWithConstraints(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 16.dp, horizontal = 12.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            val codeFontSize = if (maxWidth < 300.dp) 32.sp else 40.sp
                            val codeSpacing = if (maxWidth < 300.dp) 3.sp else 5.sp
                            Text(
                                text = FormatUtils.formatCodeSpaced(session.code6Digit),
                                style = MaterialTheme.typography.displaySmall.copy(
                                    fontSize = codeFontSize,
                                    letterSpacing = codeSpacing,
                                    fontFeatureSettings = "tnum"
                                ),
                                color = MaterialTheme.colorScheme.onBackground,
                                maxLines = 1,
                                softWrap = false
                            )
                        }
                    }

                    if (qrBitmap != null) {
                        Spacer(modifier = Modifier.height(14.dp))
                        val instantLink = remember(session.universalShareUrl) {
                            NetworkUtils.appendAutoAcceptParam(session.universalShareUrl)
                        }
                        val buildShareMessage = {
                            buildString {
                                append("Tap to receive ")
                                if (session.files.size == 1) {
                                    append(session.files.first().name)
                                } else {
                                    append("${session.files.size} files")
                                }
                                append(" (${FormatUtils.formatBytes(session.totalBytes)}) directly in AeroDrop:\n")
                                append(instantLink)
                                append("\n\n6-Digit Key: ${session.code6Digit}")
                            }
                        }
                        BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
                            val isVeryNarrow = maxWidth < 290.dp
                            val qrSize = if (maxWidth < 320.dp) 96.dp else 112.dp
                            if (isVeryNarrow) {
                                Column(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                    verticalArrangement = Arrangement.spacedBy(10.dp)
                                ) {
                                    Image(
                                        bitmap = qrBitmap,
                                        contentDescription = "Transfer QR Code",
                                        modifier = Modifier
                                            .size(qrSize)
                                            .clip(RoundedCornerShape(16.dp))
                                    )
                                    Text(
                                        text = when {
                                            session.localPortalUrl.startsWith("https://") -> "Instant App & Web Link"
                                            session.localPortalUrl.startsWith("http://") -> "Apple / Web Instant Link"
                                            else -> "Direct P2P Share Link"
                                        },
                                        style = MaterialTheme.typography.titleMedium,
                                        textAlign = TextAlign.Center
                                    )
                                    Text(
                                        text = instantLink,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = CyberCyan,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                        textAlign = TextAlign.Center
                                    )
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally)
                                    ) {
                                        ShareViaWhatsAppPill(
                                            onClick = { shareViaWhatsApp(context, buildShareMessage()) }
                                        )
                                        ShareViaNfcPill(
                                            onClick = onOpenNfcSheet
                                        )
                                        ShareViaSystemPill(
                                            onClick = {
                                                val intent = Intent(Intent.ACTION_SEND).apply {
                                                    type = "text/plain"
                                                    putExtra(Intent.EXTRA_TEXT, buildShareMessage())
                                                }
                                                context.startActivity(Intent.createChooser(intent, "Share Transfer Link"))
                                            }
                                        )
                                    }
                                }
                            } else {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                                ) {
                                    Image(
                                        bitmap = qrBitmap,
                                        contentDescription = "Transfer QR Code",
                                        modifier = Modifier
                                            .size(qrSize)
                                            .clip(RoundedCornerShape(16.dp))
                                    )
                                    Column(
                                        modifier = Modifier.weight(1f),
                                        verticalArrangement = Arrangement.spacedBy(8.dp)
                                    ) {
                                        Text(
                                            text = when {
                                                session.localPortalUrl.startsWith("https://") -> "Instant App & Web Link"
                                                session.localPortalUrl.startsWith("http://") -> "Apple / Web Instant Link"
                                                else -> "Direct P2P Share Link"
                                            },
                                            style = MaterialTheme.typography.titleMedium,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                        Text(
                                            text = instantLink,
                                            style = MaterialTheme.typography.labelSmall,
                                            color = CyberCyan,
                                            maxLines = 2,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                                        ) {
                                            ShareViaWhatsAppPill(
                                                modifier = Modifier.weight(1f),
                                                onClick = { shareViaWhatsApp(context, buildShareMessage()) }
                                            )
                                            ShareViaNfcPill(
                                                modifier = Modifier.weight(1f),
                                                onClick = onOpenNfcSheet
                                            )
                                            ShareViaSystemPill(
                                                modifier = Modifier.weight(1f),
                                                onClick = {
                                                    val intent = Intent(Intent.ACTION_SEND).apply {
                                                        type = "text/plain"
                                                        putExtra(Intent.EXTRA_TEXT, buildShareMessage())
                                                    }
                                                    context.startActivity(Intent.createChooser(intent, "Share Transfer Link"))
                                                }
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            item(key = "send_active_progress", contentType = "active_progress") {
                ActiveTransferProgressCard(
                    session = session,
                    onCancelOrDone = onCancelSession
                )
            }
        } else {
            item(key = "send_dropzone_card", contentType = "dropzone_card") {
                GlassBentoCard(highlightBorder = uiState.selectedFiles.isNotEmpty()) {
                    LiquidLensBox(
                        modifier = Modifier.fillMaxWidth(),
                        tier = LiquidGlassTier.SUBTLE_INSET,
                        cornerRadius = 22.dp,
                        tintColor = LiquidBlue,
                        tintAlpha = 0.14f,
                        onClick = {
                            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                            onPickFiles()
                        }
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 22.dp, horizontal = 16.dp),
                            horizontalAlignment = Alignment.CenterHorizontally
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(56.dp)
                                    .clip(CircleShape)
                                    .background(Brush.linearGradient(listOf(LiquidBlue, CyberCyan))),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.UploadFile,
                                    contentDescription = "Pick files",
                                    tint = Color.White,
                                    modifier = Modifier.size(28.dp)
                                )
                            }
                            Spacer(modifier = Modifier.height(12.dp))
                            Text(
                                text = if (uiState.selectedFiles.isEmpty()) "Tap to Select Large Files" else "Tap to Add More Files",
                                style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold),
                                color = MaterialTheme.colorScheme.onBackground,
                                textAlign = TextAlign.Center
                            )
                            Spacer(modifier = Modifier.height(4.dp))
                            Text(
                                text = "4K videos, ZIPs, APKs, photos • No size limit • Live stream",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                textAlign = TextAlign.Center
                            )
                        }
                    }

                    Spacer(modifier = Modifier.height(12.dp))

                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(IntrinsicSize.Max),
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        LiquidLensBox(
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxHeight(),
                            tier = LiquidGlassTier.ELEVATED_CONTROL,
                            cornerRadius = 999.dp,
                            onClick = {
                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                onPickMedia()
                            }
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxSize()
                                    .padding(vertical = 12.dp, horizontal = 10.dp),
                                horizontalArrangement = Arrangement.Center,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.PhotoLibrary,
                                    contentDescription = null,
                                    tint = CyberCyan,
                                    modifier = Modifier.size(18.dp)
                                )
                                Spacer(modifier = Modifier.width(6.dp))
                                Text(
                                    text = "Photos & Video",
                                    style = MaterialTheme.typography.labelLarge,
                                    color = MaterialTheme.colorScheme.onBackground,
                                    maxLines = 1,
                                    softWrap = false,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }

                        LiquidLensBox(
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxHeight(),
                            tier = LiquidGlassTier.ELEVATED_CONTROL,
                            cornerRadius = 999.dp,
                            onClick = {
                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                onPickFiles()
                            }
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxSize()
                                    .padding(vertical = 12.dp, horizontal = 10.dp),
                                horizontalArrangement = Arrangement.Center,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.FolderOpen,
                                    contentDescription = null,
                                    tint = IndigoPulse,
                                    modifier = Modifier.size(18.dp)
                                )
                                Spacer(modifier = Modifier.width(6.dp))
                                Text(
                                    text = "Any File / ZIP",
                                    style = MaterialTheme.typography.labelLarge,
                                    color = MaterialTheme.colorScheme.onBackground,
                                    maxLines = 1,
                                    softWrap = false,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                    }

                    Spacer(modifier = Modifier.height(10.dp))

                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(IntrinsicSize.Max),
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        LiquidLensBox(
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxHeight(),
                            tier = LiquidGlassTier.SUBTLE_INSET,
                            cornerRadius = 999.dp,
                            onClick = {
                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                onOpenTextNoteSheet()
                            }
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxSize()
                                    .padding(vertical = 10.dp, horizontal = 10.dp),
                                horizontalArrangement = Arrangement.Center,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.EditNote,
                                    contentDescription = null,
                                    tint = EmeraldMint,
                                    modifier = Modifier.size(17.dp)
                                )
                                Spacer(modifier = Modifier.width(6.dp))
                                Text(
                                    text = "Text / Clipboard",
                                    style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                                    color = MaterialTheme.colorScheme.onBackground,
                                    maxLines = 1,
                                    softWrap = false,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }

                        LiquidLensBox(
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxHeight(),
                            tier = LiquidGlassTier.SUBTLE_INSET,
                            cornerRadius = 999.dp,
                            onClick = {
                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                onOpenNfcSheet()
                            }
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxSize()
                                    .padding(vertical = 10.dp, horizontal = 10.dp),
                                horizontalArrangement = Arrangement.Center,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Nfc,
                                    contentDescription = null,
                                    tint = CyberCyan,
                                    modifier = Modifier.size(17.dp)
                                )
                                Spacer(modifier = Modifier.width(6.dp))
                                Text(
                                    text = "NFC Tap & Tag",
                                    style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                                    color = MaterialTheme.colorScheme.onBackground,
                                    maxLines = 1,
                                    softWrap = false,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                    }

                    if (uiState.selectedFiles.isNotEmpty()) {
                        Spacer(modifier = Modifier.height(14.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            val totalBytes = uiState.selectedFiles.sumOf { it.sizeBytes }
                            Text(
                                text = "${uiState.selectedFiles.size} selected • ${FormatUtils.formatBytes(totalBytes)}",
                                style = MaterialTheme.typography.labelLarge,
                                color = EmeraldMint,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f)
                            )
                            TextButton(onClick = onClearFiles) {
                                Text("Clear all", color = CyberCyan)
                            }
                        }

                        if (uiState.shareMode == ShareMode.ANYWHERE &&
                            (uiState.isPreStaging || uiState.preStagedBytes > 0L)
                        ) {
                            Spacer(modifier = Modifier.height(6.dp))
                            val target = uiState.preStageTotalBytes.coerceAtLeast(1L)
                            val fraction = (uiState.preStagedBytes.toFloat() / target.toFloat()).coerceIn(0f, 1f)
                            val ready = !uiState.isPreStaging
                            LiquidLensBox(
                                modifier = Modifier.fillMaxWidth(),
                                tier = LiquidGlassTier.SUBTLE_INSET,
                                cornerRadius = 14.dp,
                                tintColor = if (ready) EmeraldMint else CyberCyan,
                                tintAlpha = 0.14f
                            ) {
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 12.dp, vertical = 8.dp),
                                    verticalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Text(
                                            text = if (ready) {
                                                "Instant Delivery Ready"
                                            } else {
                                                "Pre-loading for 1-sec delivery..."
                                            },
                                            style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                                            color = if (ready) EmeraldMint else CyberCyan
                                        )
                                        Text(
                                            text = if (ready) {
                                                "${FormatUtils.formatBytes(uiState.preStagedBytes)} buffered"
                                            } else {
                                                "${FormatUtils.formatBytes(uiState.preStagedBytes)} / ${FormatUtils.formatBytes(uiState.preStageTotalBytes)}"
                                            },
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                    Box(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .height(4.dp)
                                            .clip(CircleShape)
                                            .background(Color.White.copy(alpha = 0.12f))
                                    ) {
                                        Box(
                                            modifier = Modifier
                                                .fillMaxWidth(fraction)
                                                .fillMaxHeight()
                                                .clip(CircleShape)
                                                .background(
                                                    Brush.horizontalGradient(
                                                        if (ready) listOf(EmeraldMint, CyberCyan)
                                                        else listOf(LiquidBlue, CyberCyan)
                                                    )
                                                )
                                        )
                                    }
                                }
                            }
                        }

                        Spacer(modifier = Modifier.height(6.dp))

                        // Always-visible primary Send CTA right at the top when files are selected!
                        LiquidLensBox(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(54.dp),
                            tier = LiquidGlassTier.ELEVATED_CONTROL,
                            cornerRadius = 999.dp,
                            tintColor = LiquidBlue,
                            tintAlpha = 0.78f,
                            highlightBorder = true,
                            onClick = {
                                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                onStartSend()
                            }
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxSize()
                                    .padding(horizontal = 16.dp),
                                horizontalArrangement = Arrangement.Center,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(
                                    imageVector = if (uiState.shareMode == ShareMode.ANYWHERE) Icons.Rounded.Public else Icons.Rounded.Bolt,
                                    contentDescription = null,
                                    tint = Color.White,
                                    modifier = Modifier.size(20.dp)
                                )
                                Spacer(modifier = Modifier.width(8.dp))
                                Text(
                                    text = if (uiState.shareMode == ShareMode.NEARBY) {
                                        "Send Now • Create Wi-Fi Key"
                                    } else {
                                        "Send Anywhere • Create 6-Digit Key"
                                    },
                                    style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                                    color = Color.White,
                                    maxLines = 1,
                                    softWrap = false,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                    } else {
                        Spacer(modifier = Modifier.height(12.dp))
                        HowToSendStrip()
                    }
                }
            }

            if (uiState.selectedFiles.isNotEmpty()) {
                items(
                    items = uiState.selectedFiles,
                    key = { it.id },
                    contentType = { "selected_file" }
                ) { file ->
                    LiquidLensBox(
                        modifier = Modifier.fillMaxWidth(),
                        tier = LiquidGlassTier.SUBTLE_INSET,
                        cornerRadius = 20.dp
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 14.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(38.dp)
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(LiquidBlue.copy(alpha = 0.22f)),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    imageVector = fileIconForMime(file.mimeType, file.name),
                                    contentDescription = null,
                                    tint = CyberCyan,
                                    modifier = Modifier.size(20.dp)
                                )
                            }
                            Spacer(modifier = Modifier.width(12.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = file.name,
                                    style = MaterialTheme.typography.titleMedium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Text(
                                    text = FormatUtils.formatBytes(file.sizeBytes),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            IconButton(onClick = { onRemoveFile(file.id) }) {
                                Icon(
                                    imageVector = Icons.Rounded.Close,
                                    contentDescription = "Remove",
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                        }
                    }
                }
            } else if (uiState.shareMode == ShareMode.ANYWHERE) {
                item(key = "send_bento_features", contentType = "bento_features") {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(IntrinsicSize.Max),
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        GlassBentoCard(
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxHeight(),
                            contentPadding = PaddingValues(16.dp)
                        ) {
                            Text(
                                text = "0-Wait Pipeline",
                                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                                color = EmeraldMint
                            )
                            Spacer(modifier = Modifier.height(6.dp))
                            Text(
                                text = "No cloud upload delay. Files stream live the moment receiver taps Accept.",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        GlassBentoCard(
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxHeight(),
                            contentPadding = PaddingValues(16.dp)
                        ) {
                            Text(
                                text = "Apple + Android",
                                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                                color = CyberCyan
                            )
                            Spacer(modifier = Modifier.height(6.dp))
                            Text(
                                text = "Share a 6-digit key or link straight to iPhone, iPad, Mac, or Android.",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            }
        }

        if (uiState.shareMode == ShareMode.NEARBY) {
            item(key = "send_radar_card", contentType = "radar_card") {
                RadarScannerCard(
                    peers = uiState.nearbyPeers,
                    isReceiveScreen = false,
                    hasSelectedFiles = uiState.selectedFiles.isNotEmpty(),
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
}

@Composable
private fun HowToSendStrip() {
    BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
        val compact = maxWidth < 310.dp
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(IntrinsicSize.Max),
            horizontalArrangement = Arrangement.spacedBy(if (compact) 6.dp else 8.dp)
        ) {
            StepChip(
                num = "1",
                label = if (compact) "Pick" else "Pick Files",
                modifier = Modifier.weight(1f).fillMaxHeight()
            )
            StepChip(
                num = "2",
                label = if (compact) "Key" else "Share Key",
                modifier = Modifier.weight(1f).fillMaxHeight()
            )
            StepChip(
                num = "3",
                label = if (compact) "Stream" else "Live Stream",
                modifier = Modifier.weight(1f).fillMaxHeight()
            )
        }
    }
}

@Composable
private fun StepChip(num: String, label: String, modifier: Modifier = Modifier) {
    LiquidLensBox(
        modifier = modifier,
        tier = LiquidGlassTier.SUBTLE_INSET,
        cornerRadius = 14.dp
    ) {
        Row(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 6.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Center
        ) {
            Box(
                modifier = Modifier
                    .size(17.dp)
                    .clip(CircleShape)
                    .background(LiquidBlue.copy(alpha = 0.28f)),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = num,
                    style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp, fontWeight = FontWeight.Bold),
                    color = CyberCyan
                )
            }
            Spacer(modifier = Modifier.width(5.dp))
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun ShareViaWhatsAppPill(
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    LiquidLensBox(
        modifier = modifier,
        tier = LiquidGlassTier.ELEVATED_CONTROL,
        cornerRadius = 999.dp,
        tintColor = EmeraldMint,
        tintAlpha = 0.28f,
        highlightBorder = true,
        onClick = onClick
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 10.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Center
        ) {
            Icon(
                imageVector = Icons.AutoMirrored.Rounded.Chat,
                contentDescription = "Share via WhatsApp",
                tint = EmeraldMint,
                modifier = Modifier.size(15.dp)
            )
            Spacer(modifier = Modifier.width(5.dp))
            Text(
                text = "WhatsApp",
                style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Bold),
                color = MaterialTheme.colorScheme.onBackground,
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun ShareViaNfcPill(
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    LiquidLensBox(
        modifier = modifier,
        tier = LiquidGlassTier.ELEVATED_CONTROL,
        cornerRadius = 999.dp,
        tintColor = CyberCyan,
        tintAlpha = 0.24f,
        highlightBorder = true,
        onClick = onClick
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 8.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Center
        ) {
            Icon(
                imageVector = Icons.Rounded.Nfc,
                contentDescription = "NFC Tap & Share",
                tint = CyberCyan,
                modifier = Modifier.size(15.dp)
            )
            Spacer(modifier = Modifier.width(4.dp))
            Text(
                text = "NFC",
                style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Bold),
                color = MaterialTheme.colorScheme.onBackground,
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun ShareViaSystemPill(
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    LiquidLensBox(
        modifier = modifier,
        tier = LiquidGlassTier.ELEVATED_CONTROL,
        cornerRadius = 999.dp,
        onClick = onClick
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 10.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Center
        ) {
            Icon(
                imageVector = Icons.Rounded.Share,
                contentDescription = "Share Link",
                tint = CyberCyan,
                modifier = Modifier.size(15.dp)
            )
            Spacer(modifier = Modifier.width(5.dp))
            Text(
                text = "Link",
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onBackground,
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

private fun shareViaWhatsApp(context: android.content.Context, shareText: String) {
    val packages = listOf("com.whatsapp", "com.whatsapp.w4b")
    for (pkg in packages) {
        try {
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_TEXT, shareText)
                setPackage(pkg)
            }
            context.startActivity(intent)
            return
        } catch (_: Exception) {
            // Try next WhatsApp package or fallback to chooser
        }
    }
    val fallback = Intent(Intent.ACTION_SEND).apply {
        type = "text/plain"
        putExtra(Intent.EXTRA_TEXT, shareText)
    }
    context.startActivity(Intent.createChooser(fallback, "Share AeroDrop Link"))
}

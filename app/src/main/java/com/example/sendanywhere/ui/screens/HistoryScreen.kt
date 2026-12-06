package com.example.sendanywhere.ui.screens

import android.net.Uri
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material.icons.rounded.ArrowDownward
import androidx.compose.material.icons.rounded.ArrowUpward
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.History
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.sendanywhere.model.FormatUtils
import com.example.sendanywhere.model.HistoryFileItem
import com.example.sendanywhere.model.TransferHistoryItem
import com.example.sendanywhere.ui.components.GlassBentoCard
import com.example.sendanywhere.ui.components.LiquidGlassTabBar
import com.example.sendanywhere.ui.components.LiquidGlassTier
import com.example.sendanywhere.ui.components.LiquidLensBox
import com.example.sendanywhere.ui.components.LocalWallpaperBackdrop
import com.example.sendanywhere.ui.components.fileIconForMime
import com.example.sendanywhere.ui.components.platformIcon
import com.example.sendanywhere.ui.theme.CyberCyan
import com.example.sendanywhere.ui.theme.EmeraldMint
import com.example.sendanywhere.ui.theme.IndigoBright
import com.example.sendanywhere.ui.theme.LiquidBlue
import com.example.sendanywhere.ui.theme.LocalIsDarkTheme
import com.kyant.shapes.Capsule
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private enum class HistoryFilter(val label: String) {
    ALL("All"),
    RECEIVED("Received"),
    SENT("Sent")
}

@Composable
fun HistoryScreen(
    history: List<TransferHistoryItem>,
    contentPadding: PaddingValues,
    onOpenUri: (Uri, String) -> Unit,
    onClearHistory: () -> Unit = {}
) {
    val haptic = LocalHapticFeedback.current
    val isDark = LocalIsDarkTheme.current
    val backdrop = LocalWallpaperBackdrop.current

    var filter by remember { mutableStateOf(HistoryFilter.ALL) }
    val receivedCount = remember(history) { history.count { !it.isSent } }
    val sentCount = remember(history) { history.count { it.isSent } }
    val filtered = remember(history, filter) {
        when (filter) {
            HistoryFilter.ALL -> history
            HistoryFilter.RECEIVED -> history.filter { !it.isSent }
            HistoryFilter.SENT -> history.filter { it.isSent }
        }
    }
    val totalBytes = remember(history) { history.sumOf { it.totalBytes } }
    val totalFiles = remember(history) {
        history.sumOf { maxOf(it.fileCount, it.files.size).coerceAtLeast(1) }
    }
    val timeFormatter = remember { SimpleDateFormat("MMM d • HH:mm", Locale.getDefault()) }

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
        item(key = "history_summary_card", contentType = "summary") {
            GlassBentoCard(highlightBorder = true) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Transfer Activity",
                            style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold),
                            color = MaterialTheme.colorScheme.onBackground
                        )
                        Text(
                            text = "Every sent & downloaded file ready to access",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    if (history.isNotEmpty()) {
                        Spacer(modifier = Modifier.width(8.dp))
                        LiquidLensBox(
                            tier = LiquidGlassTier.SUBTLE_INSET,
                            cornerRadius = 999.dp,
                            onClick = {
                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                onClearHistory()
                            }
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.DeleteOutline,
                                    contentDescription = "Clear history",
                                    tint = CyberCyan,
                                    modifier = Modifier.size(14.dp)
                                )
                                Spacer(modifier = Modifier.width(4.dp))
                                Text(
                                    text = "Clear",
                                    style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                                    color = CyberCyan,
                                    maxLines = 1,
                                    softWrap = false
                                )
                            }
                        }
                    }
                }

                Spacer(modifier = Modifier.height(14.dp))

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(IntrinsicSize.Max),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    HistoryStatTile(
                        label = "Streamed",
                        value = FormatUtils.formatBytes(totalBytes),
                        accent = CyberCyan,
                        modifier = Modifier
                            .weight(1.25f)
                            .fillMaxHeight()
                    )
                    HistoryStatTile(
                        label = "Sessions",
                        value = history.size.toString(),
                        accent = EmeraldMint,
                        modifier = Modifier
                            .weight(0.9f)
                            .fillMaxHeight()
                    )
                    HistoryStatTile(
                        label = "Files",
                        value = totalFiles.toString(),
                        accent = if (isDark) IndigoBright else LiquidBlue,
                        modifier = Modifier
                            .weight(0.85f)
                            .fillMaxHeight()
                    )
                }
            }
        }

        item(key = "history_filter_pill", contentType = "filter") {
            val filters = HistoryFilter.entries
            val selectedIndex = filters.indexOf(filter)
            val accent = when (filter) {
                HistoryFilter.ALL -> CyberCyan
                HistoryFilter.RECEIVED -> EmeraldMint
                HistoryFilter.SENT -> LiquidBlue
            }

            BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
                val isCompact = maxWidth < 330.dp
                LiquidGlassTabBar(
                    selectedIndex = selectedIndex,
                    tabsCount = filters.size,
                    onSelectIndex = { idx ->
                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        filter = filters[idx]
                    },
                    backdrop = backdrop,
                    barHeight = 50.dp,
                    accentColor = accent
                ) {
                    filters.forEach { option ->
                        val isSelected = option == filter
                        val count = when (option) {
                            HistoryFilter.ALL -> history.size
                            HistoryFilter.RECEIVED -> receivedCount
                            HistoryFilter.SENT -> sentCount
                        }
                        val label = if (isCompact || count == 0) option.label else "${option.label} ($count)"
                        val labelColor = if (isSelected) {
                            MaterialTheme.colorScheme.onBackground
                        } else {
                            MaterialTheme.colorScheme.onBackground.copy(alpha = 0.74f)
                        }
                        Box(
                            modifier = Modifier
                                .clip(Capsule())
                                .clickable(
                                    interactionSource = null,
                                    indication = null,
                                    role = Role.Tab,
                                    onClick = {
                                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                        filter = option
                                    }
                                )
                                .fillMaxHeight()
                                .weight(1f)
                                .padding(horizontal = 6.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = label,
                                style = MaterialTheme.typography.labelLarge.copy(
                                    fontSize = if (isCompact) 12.sp else 13.sp,
                                    fontWeight = if (isSelected) FontWeight.Bold else FontWeight.SemiBold
                                ),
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

        if (filtered.isEmpty()) {
            item(key = "history_empty", contentType = "history_empty") {
                GlassBentoCard {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 30.dp, horizontal = 12.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Box(
                            modifier = Modifier
                                .size(58.dp)
                                .clip(CircleShape)
                                .background(
                                    Brush.linearGradient(
                                        listOf(
                                            LiquidBlue.copy(alpha = 0.26f),
                                            CyberCyan.copy(alpha = 0.22f)
                                        )
                                    )
                                ),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.History,
                                contentDescription = null,
                                tint = CyberCyan,
                                modifier = Modifier.size(30.dp)
                            )
                        }
                        Spacer(modifier = Modifier.height(12.dp))
                        Text(
                            text = when (filter) {
                                HistoryFilter.ALL -> "No transfers yet"
                                HistoryFilter.RECEIVED -> "No received files yet"
                                HistoryFilter.SENT -> "No sent transfers yet"
                            },
                            style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                            textAlign = TextAlign.Center
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = "Every file you send or receive appears individually here with 1-tap open access.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            textAlign = TextAlign.Center
                        )
                    }
                }
            }
        } else {
            items(
                items = filtered,
                key = { it.id },
                contentType = { "history_item" }
            ) { item ->
                HistorySessionCard(
                    item = item,
                    timeText = timeFormatter.format(Date(item.timestampMillis)),
                    onOpenUri = onOpenUri
                )
            }
        }
    }
}

@Composable
private fun HistoryStatTile(
    label: String,
    value: String,
    accent: Color,
    modifier: Modifier = Modifier
) {
    LiquidLensBox(
        modifier = modifier,
        tier = LiquidGlassTier.SUBTLE_INSET,
        cornerRadius = 18.dp,
        tintColor = accent,
        tintAlpha = 0.12f
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 10.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.Center
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Spacer(modifier = Modifier.height(2.dp))
            Text(
                text = value,
                style = MaterialTheme.typography.titleMedium.copy(
                    fontWeight = FontWeight.ExtraBold,
                    fontFeatureSettings = "tnum"
                ),
                color = accent,
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun HistorySessionCard(
    item: TransferHistoryItem,
    timeText: String,
    onOpenUri: (Uri, String) -> Unit
) {
    val isDark = LocalIsDarkTheme.current
    val directionColor = if (item.isSent) LiquidBlue else EmeraldMint
    val directionTintText = if (item.isSent) CyberCyan else EmeraldMint

    val displayFiles = remember(item) {
        if (item.files.isNotEmpty()) {
            item.files
        } else {
            listOf(
                HistoryFileItem(
                    name = item.primaryFileName,
                    sizeBytes = item.totalBytes,
                    mimeType = item.mimeType,
                    savedUri = item.savedUri
                )
            )
        }
    }
    var showAllFiles by remember(item.id) { mutableStateOf(displayFiles.size <= 10) }
    val visibleFiles = if (showAllFiles) displayFiles else displayFiles.take(4)

    GlassBentoCard(
        modifier = Modifier.animateContentSize(),
        highlightBorder = !item.isSent && displayFiles.any { it.savedUri != null },
        contentPadding = PaddingValues(16.dp)
    ) {
        // Session Metadata Header
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.weight(1f)
            ) {
                Surface(
                    shape = RoundedCornerShape(999.dp),
                    color = directionColor.copy(alpha = if (isDark) 0.22f else 0.14f)
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            imageVector = if (item.isSent) Icons.Rounded.ArrowUpward else Icons.Rounded.ArrowDownward,
                            contentDescription = null,
                            tint = directionTintText,
                            modifier = Modifier.size(13.dp)
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                        Text(
                            text = if (item.isSent) "Sent" else "Received",
                            style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                            color = directionTintText,
                            maxLines = 1,
                            softWrap = false
                        )
                    }
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.weight(1f, fill = false)
                ) {
                    Icon(
                        imageVector = platformIcon(item.peerPlatform),
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(14.dp)
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    Text(
                        text = item.peerName,
                        style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                        color = MaterialTheme.colorScheme.onBackground,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
            Spacer(modifier = Modifier.width(8.dp))
            Text(
                text = timeText,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                softWrap = false
            )
        }

        Spacer(modifier = Modifier.height(6.dp))

        // Summary stats row: file count, size, mode, speed
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            val fileCountLabel = if (displayFiles.size > 1) "${displayFiles.size} files" else "1 file"
            Text(
                text = "$fileCountLabel • ${FormatUtils.formatBytes(item.totalBytes)} • ${item.mode.title}",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            if (item.avgSpeedBytesPerSec > 0L) {
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = FormatUtils.formatSpeed(item.avgSpeedBytesPerSec),
                    style = MaterialTheme.typography.labelSmall.copy(
                        fontWeight = FontWeight.Bold,
                        fontFeatureSettings = "tnum"
                    ),
                    color = directionTintText,
                    maxLines = 1,
                    softWrap = false
                )
            }
        }

        Spacer(modifier = Modifier.height(10.dp))

        // Individual file rows — every file in a multi-file transfer is individually visible & openable!
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            visibleFiles.forEach { file ->
                val savedUri = file.savedUri
                val canOpen = !item.isSent && savedUri != null
                LiquidLensBox(
                    modifier = Modifier.fillMaxWidth(),
                    tier = LiquidGlassTier.SUBTLE_INSET,
                    cornerRadius = 16.dp,
                    tintColor = if (canOpen) EmeraldMint else Color.Unspecified,
                    tintAlpha = if (canOpen) (if (isDark) 0.10f else 0.08f) else null,
                    onClick = if (!item.isSent && savedUri != null) {
                        { onOpenUri(savedUri, file.mimeType) }
                    } else {
                        null
                    }
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Box(
                            modifier = Modifier
                                .size(38.dp)
                                .clip(RoundedCornerShape(12.dp))
                                .background(directionColor.copy(alpha = if (isDark) 0.22f else 0.14f)),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = fileIconForMime(file.mimeType, file.name),
                                contentDescription = null,
                                tint = directionTintText,
                                modifier = Modifier.size(20.dp)
                            )
                        }
                        Spacer(modifier = Modifier.width(10.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = file.name,
                                style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold),
                                color = MaterialTheme.colorScheme.onBackground,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                text = FormatUtils.formatBytes(file.sizeBytes),
                                style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1
                            )
                        }
                        if (canOpen) {
                            Spacer(modifier = Modifier.width(8.dp))
                            Surface(
                                shape = RoundedCornerShape(999.dp),
                                color = EmeraldMint.copy(alpha = if (isDark) 0.20f else 0.15f)
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 9.dp, vertical = 5.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        text = "Open",
                                        style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                                        color = EmeraldMint,
                                        maxLines = 1,
                                        softWrap = false
                                    )
                                    Spacer(modifier = Modifier.width(3.dp))
                                    Icon(
                                        imageVector = Icons.AutoMirrored.Rounded.OpenInNew,
                                        contentDescription = "Open ${file.name}",
                                        tint = EmeraldMint,
                                        modifier = Modifier.size(12.dp)
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        if (displayFiles.size > 10) {
            Spacer(modifier = Modifier.height(8.dp))
            LiquidLensBox(
                modifier = Modifier.fillMaxWidth(),
                tier = LiquidGlassTier.SUBTLE_INSET,
                cornerRadius = 999.dp,
                onClick = { showAllFiles = !showAllFiles }
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 8.dp),
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        imageVector = if (showAllFiles) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                        contentDescription = null,
                        tint = CyberCyan,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    Text(
                        text = if (showAllFiles) "Show fewer files" else "Show all ${displayFiles.size} files",
                        style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                        color = CyberCyan
                    )
                }
            }
        }
    }
}

package com.example.sendanywhere.ui.screens

import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ArrowDownward
import androidx.compose.material.icons.rounded.ArrowUpward
import androidx.compose.material.icons.rounded.History
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.sendanywhere.model.FormatUtils
import com.example.sendanywhere.model.TransferHistoryItem
import com.example.sendanywhere.ui.components.GlassBentoCard
import com.example.sendanywhere.ui.components.LiquidGlassTier
import com.example.sendanywhere.ui.components.LiquidLensBox
import com.example.sendanywhere.ui.components.fileIconForMime
import com.example.sendanywhere.ui.theme.CyberCyan
import com.example.sendanywhere.ui.theme.EmeraldMint
import com.example.sendanywhere.ui.theme.LiquidBlue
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
    var filter by remember { mutableStateOf(HistoryFilter.ALL) }
    val filtered = remember(history, filter) {
        when (filter) {
            HistoryFilter.ALL -> history
            HistoryFilter.RECEIVED -> history.filter { !it.isSent }
            HistoryFilter.SENT -> history.filter { it.isSent }
        }
    }
    val totalBytes = remember(history) { history.sumOf { it.totalBytes } }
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
        item {
            GlassBentoCard(highlightBorder = true) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Total Streamed",
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            text = FormatUtils.formatBytes(totalBytes),
                            style = MaterialTheme.typography.headlineMedium.copy(fontFeatureSettings = "tnum"),
                            color = CyberCyan,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    Spacer(modifier = Modifier.width(12.dp))
                    Column(horizontalAlignment = Alignment.End) {
                        Text(
                            text = "Transfers",
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1
                        )
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                text = history.size.toString(),
                                style = MaterialTheme.typography.headlineMedium.copy(fontFeatureSettings = "tnum"),
                                color = EmeraldMint
                            )
                            if (history.isNotEmpty()) {
                                Spacer(modifier = Modifier.width(6.dp))
                                TextButton(onClick = onClearHistory) {
                                    Text("Clear", color = CyberCyan)
                                }
                            }
                        }
                    }
                }
            }
        }

        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                HistoryFilter.entries.forEach { option ->
                    val selected = option == filter
                    LiquidLensBox(
                        modifier = Modifier.weight(1f),
                        tier = LiquidGlassTier.SUBTLE_INSET,
                        cornerRadius = 999.dp,
                        highlightBorder = selected,
                        tintColor = if (selected) LiquidBlue else Color.Unspecified,
                        tintAlpha = if (selected) 0.28f else null,
                        onClick = { filter = option }
                    ) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 10.dp, vertical = 10.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = option.label,
                                style = MaterialTheme.typography.labelLarge,
                                color = if (selected) MaterialTheme.colorScheme.onBackground else MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                softWrap = false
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
                            .padding(vertical = 28.dp, horizontal = 12.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.History,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(36.dp)
                        )
                        Spacer(modifier = Modifier.height(10.dp))
                        Text(
                            text = "No transfers yet",
                            style = MaterialTheme.typography.titleMedium,
                            textAlign = TextAlign.Center
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = "Sent and downloaded files appear here with instant open access.",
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
                LiquidLensBox(
                    modifier = Modifier.fillMaxWidth(),
                    tier = LiquidGlassTier.SUBTLE_INSET,
                    cornerRadius = 22.dp,
                    onClick = if (!item.isSent && item.savedUri != null) {
                        { item.savedUri.let { onOpenUri(it, item.mimeType) } }
                    } else {
                        null
                    }
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(14.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Box(
                            modifier = Modifier
                                .size(44.dp)
                                .clip(RoundedCornerShape(14.dp))
                                .background(
                                    if (item.isSent) LiquidBlue.copy(alpha = 0.22f) else EmeraldMint.copy(alpha = 0.22f)
                                ),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = fileIconForMime(item.mimeType, item.primaryFileName),
                                contentDescription = null,
                                tint = if (item.isSent) CyberCyan else EmeraldMint
                            )
                        }
                        Spacer(modifier = Modifier.width(12.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = if (item.fileCount > 1) "${item.primaryFileName} +${item.fileCount - 1}" else item.primaryFileName,
                                style = MaterialTheme.typography.titleMedium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                text = "${item.peerName} (${item.peerPlatform.label}) • ${item.mode.title}",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            val speedLabel = if (item.avgSpeedBytesPerSec > 0L) {
                                " • ${FormatUtils.formatSpeed(item.avgSpeedBytesPerSec)}"
                            } else {
                                ""
                            }
                            Text(
                                text = "${FormatUtils.formatBytes(item.totalBytes)}$speedLabel • ${timeFormatter.format(Date(item.timestampMillis))}",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Icon(
                            imageVector = if (item.isSent) Icons.Rounded.ArrowUpward else Icons.Rounded.ArrowDownward,
                            contentDescription = null,
                            tint = if (item.isSent) LiquidBlue else EmeraldMint,
                            modifier = Modifier.size(20.dp)
                        )
                    }
                }
            }
        }
    }
}

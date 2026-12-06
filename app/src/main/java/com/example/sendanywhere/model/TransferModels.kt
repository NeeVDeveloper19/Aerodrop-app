package com.example.sendanywhere.model

import android.net.Uri
import java.util.Locale
import kotlin.math.roundToLong

enum class ShareMode(val title: String, val subtitle: String) {
    NEARBY("Nearby", "Same Wi-Fi / Hotspot • Apple & Android"),
    ANYWHERE("Anywhere", "Zero-Wait P2P Stream • Any Distance")
}

enum class DevicePlatform(val label: String) {
    ANDROID("Android"),
    APPLE_IOS("iPhone / iPad"),
    APPLE_MAC("Mac"),
    WEB_BROWSER("Web Browser"),
    UNKNOWN("Device")
}

enum class TransferState {
    IDLE,
    WAITING_FOR_RECEIVER,
    CONNECTING,
    INCOMING_PROMPT,
    STREAMING,
    COMPLETED,
    FAILED,
    CANCELLED
}

enum class RelayTransportMode(val label: String) {
    LOCAL_WIFI_PORTAL("Direct Multi-Stream P2P"),
    WIFI_DIRECT_HOTSPOT("5GHz Direct Hotspot • Router Bypassed"),
    CLOUD_P2P_RELAY("Zero-Wait Multi-Stream Relay"),
    ON_DEVICE_LOOPBACK("Same-Device / LAN Bridge")
}

data class SelectedFileItem(
    val id: String,
    val uri: Uri,
    val name: String,
    val sizeBytes: Long,
    val mimeType: String
)

data class RemoteFileDescriptor(
    val index: Int,
    val name: String,
    val sizeBytes: Long,
    val mimeType: String
)

enum class NearbyTransport(val badge: String) {
    LAN_WIFI("Wi-Fi"),
    WIFI_DIRECT("5GHz P2P"),
    BLE_PROXIMITY("BLE Radar")
}

data class NearbyPeer(
    val id: String,
    val name: String,
    val host: String,
    val port: Int,
    val platform: DevicePlatform,
    val isOfferingFiles: Boolean = false,
    val activeCode: String? = null,
    val signalStrength: Int = 92,
    val transport: NearbyTransport = NearbyTransport.LAN_WIFI,
    val wifiDirectSsid: String? = null,
    val wifiDirectPass: String? = null,
    val deviceAddress: String? = null
)

data class IncomingTransferOffer(
    val offerId: String,
    val code: String,
    val senderName: String,
    val senderPlatform: DevicePlatform,
    val files: List<RemoteFileDescriptor>,
    val totalBytes: Long,
    val mode: ShareMode,
    val sourceUrl: String? = null,
    val directUrls: List<String> = emptyList(),
    val isWebUpload: Boolean = false,
    val wifiDirectSsid: String? = null,
    val wifiDirectPass: String? = null
)

data class ActiveTransferSession(
    val sessionId: String,
    val code6Digit: String,
    val shareMode: ShareMode,
    val transportMode: RelayTransportMode,
    val isSender: Boolean,
    val files: List<RemoteFileDescriptor>,
    val totalBytes: Long,
    val transferredBytes: Long = 0L,
    val speedBytesPerSec: Long = 0L,
    val etaSeconds: Long = 0L,
    val state: TransferState = TransferState.IDLE,
    val peerName: String = "",
    val peerPlatform: DevicePlatform = DevicePlatform.UNKNOWN,
    val localPortalUrl: String = "",
    val universalShareUrl: String = "",
    val savedFileUris: List<Uri> = emptyList(),
    val statusMessage: String = "",
    val errorMessage: String? = null
) {
    val progressFraction: Float
        get() = if (totalBytes <= 0L) 0f else (transferredBytes.toDouble() / totalBytes.toDouble()).toFloat().coerceIn(0f, 1f)
}

data class HistoryFileItem(
    val name: String,
    val sizeBytes: Long,
    val mimeType: String = "*/*",
    val savedUri: Uri? = null
)

data class TransferHistoryItem(
    val id: String,
    val primaryFileName: String,
    val fileCount: Int,
    val totalBytes: Long,
    val isSent: Boolean,
    val mode: ShareMode,
    val peerName: String,
    val peerPlatform: DevicePlatform,
    val timestampMillis: Long,
    val avgSpeedBytesPerSec: Long = 0L,
    val savedUri: Uri? = null,
    val mimeType: String = "*/*",
    val files: List<HistoryFileItem> = emptyList()
)

object FormatUtils {
    fun formatBytes(bytes: Long): String {
        if (bytes < 0) return "0 B"
        if (bytes < 1024) return "$bytes B"
        val kb = bytes / 1024.0
        if (kb < 1024) return String.format(Locale.US, "%.1f KB", kb)
        val mb = kb / 1024.0
        if (mb < 1024) return String.format(Locale.US, "%.1f MB", mb)
        val gb = mb / 1024.0
        return String.format(Locale.US, "%.2f GB", gb)
    }

    fun formatSpeed(bytesPerSec: Long): String {
        if (bytesPerSec <= 0L) return "0 MB/s"
        val mbps = bytesPerSec / (1024.0 * 1024.0)
        return if (mbps >= 1.0) {
            String.format(Locale.US, "%.1f MB/s", mbps)
        } else {
            val kbps = bytesPerSec / 1024.0
            String.format(Locale.US, "%.0f KB/s", kbps)
        }
    }

    fun formatEta(seconds: Long): String {
        if (seconds <= 0L) return "Calculating..."
        val hrs = seconds / 3600
        val mins = (seconds % 3600) / 60
        val secs = seconds % 60
        return when {
            hrs > 0 -> "${hrs}h ${mins}m left"
            mins > 0 -> "${mins}m ${secs}s left"
            else -> "${secs}s left"
        }
    }

    fun formatCodeSpaced(code: String): String {
        val clean = code.filter { it.isDigit() }.take(6)
        return if (clean.length > 3) {
            "${clean.substring(0, 3)} ${clean.substring(3)}"
        } else {
            clean
        }
    }

    fun computeEtaSeconds(totalBytes: Long, transferredBytes: Long, speedBytesPerSec: Long): Long {
        if (speedBytesPerSec <= 0L) return 0L
        val remaining = (totalBytes - transferredBytes).coerceAtLeast(0L)
        return (remaining.toDouble() / speedBytesPerSec.toDouble()).roundToLong().coerceAtLeast(1L)
    }
}

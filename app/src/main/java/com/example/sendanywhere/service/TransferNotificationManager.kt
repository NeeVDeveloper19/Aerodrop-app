package com.example.sendanywhere.service

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.example.sendanywhere.MainActivity
import com.example.sendanywhere.R
import com.example.sendanywhere.model.FormatUtils
import com.example.sendanywhere.model.IncomingTransferOffer

object TransferNotificationManager {

    const val PROGRESS_CHANNEL_ID = "aerodrop_progress_channel"
    const val ALERTS_CHANNEL_ID = "aerodrop_alerts_channel"

    private const val INCOMING_OFFER_NOTIFICATION_ID = 4092
    private const val COMPLETE_NOTIFICATION_ID = 4093

    const val EXTRA_OPEN_TAB = "extra_open_tab"
    const val EXTRA_OPEN_FILE_URI = "extra_open_file_uri"
    const val EXTRA_OPEN_FILE_MIME = "extra_open_file_mime"

    fun ensureChannels(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = context.getSystemService(NotificationManager::class.java) ?: return

        if (nm.getNotificationChannel(PROGRESS_CHANNEL_ID) == null) {
            nm.createNotificationChannel(
                NotificationChannel(
                    PROGRESS_CHANNEL_ID,
                    "Active Transfers",
                    NotificationManager.IMPORTANCE_LOW
                ).apply {
                    description = "Live upload and download progress for AeroDrop"
                    setShowBadge(false)
                }
            )
        }

        if (nm.getNotificationChannel(ALERTS_CHANNEL_ID) == null) {
            nm.createNotificationChannel(
                NotificationChannel(
                    ALERTS_CHANNEL_ID,
                    "Transfer Alerts",
                    NotificationManager.IMPORTANCE_HIGH
                ).apply {
                    description = "Incoming transfer prompts and completed downloads"
                    enableVibration(true)
                }
            )
        }
    }

    fun hasNotificationPermission(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return true
        return ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.POST_NOTIFICATIONS
        ) == PackageManager.PERMISSION_GRANTED
    }

    fun showIncomingOfferNotification(context: Context, offer: IncomingTransferOffer) {
        if (!hasNotificationPermission(context)) return
        ensureChannels(context)
        val nm = context.getSystemService(NotificationManager::class.java) ?: return

        val openIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(EXTRA_OPEN_TAB, "RECEIVE")
        }
        val pendingIntent = PendingIntent.getActivity(
            context,
            101,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val fileSummary = if (offer.files.size == 1) {
            offer.files.first().name
        } else {
            "${offer.files.size} files (${offer.files.firstOrNull()?.name ?: "bundle"})"
        }

        val notification = NotificationCompat.Builder(context, ALERTS_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_aerodrop)
            .setContentTitle("Incoming from ${offer.senderName}")
            .setContentText("$fileSummary • ${FormatUtils.formatBytes(offer.totalBytes)}")
            .setStyle(
                NotificationCompat.BigTextStyle().bigText(
                    "${offer.senderName} (${offer.senderPlatform.label}) wants to send $fileSummary (${FormatUtils.formatBytes(offer.totalBytes)}). Tap to Accept or Decline."
                )
            )
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setContentIntent(pendingIntent)
            .build()

        nm.notify(INCOMING_OFFER_NOTIFICATION_ID, notification)
    }

    fun dismissIncomingOfferNotification(context: Context) {
        val nm = context.getSystemService(NotificationManager::class.java) ?: return
        nm.cancel(INCOMING_OFFER_NOTIFICATION_ID)
    }

    fun showTransferCompletedNotification(
        context: Context,
        isSender: Boolean,
        primaryFileName: String,
        fileCount: Int,
        totalBytes: Long,
        savedUri: Uri? = null,
        mimeType: String = "*/*"
    ) {
        if (!hasNotificationPermission(context)) return
        ensureChannels(context)
        val nm = context.getSystemService(NotificationManager::class.java) ?: return

        val openIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(EXTRA_OPEN_TAB, "HISTORY")
            if (!isSender && savedUri != null) {
                putExtra(EXTRA_OPEN_FILE_URI, savedUri.toString())
                putExtra(EXTRA_OPEN_FILE_MIME, mimeType)
            }
        }
        val pendingIntent = PendingIntent.getActivity(
            context,
            102,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val label = if (fileCount > 1) "$primaryFileName +${fileCount - 1} more" else primaryFileName
        val title = if (isSender) "AeroDrop Stream Delivered" else "File Saved to Downloads/AeroDrop"
        val body = if (isSender) {
            "Sent $label (${FormatUtils.formatBytes(totalBytes)})"
        } else {
            "Received $label (${FormatUtils.formatBytes(totalBytes)}). Tap to open."
        }

        val notification = NotificationCompat.Builder(context, ALERTS_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_aerodrop)
            .setContentTitle(title)
            .setContentText(body)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setContentIntent(pendingIntent)
            .build()

        nm.notify(COMPLETE_NOTIFICATION_ID, notification)
    }
}

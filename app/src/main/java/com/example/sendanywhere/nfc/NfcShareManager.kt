package com.example.sendanywhere.nfc

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.nfc.NdefMessage
import android.nfc.NdefRecord
import android.nfc.NfcAdapter
import android.nfc.Tag
import android.nfc.tech.IsoDep
import android.nfc.tech.Ndef
import android.nfc.tech.NdefFormatable
import android.os.Build
import android.os.Bundle
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.Settings
import androidx.core.content.IntentCompat
import com.example.sendanywhere.network.NetworkUtils
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

data class NfcAvailability(
    val hasHardware: Boolean,
    val isEnabled: Boolean
)

object NfcShareManager {

    fun checkAvailability(context: Context): NfcAvailability {
        val adapter = NfcAdapter.getDefaultAdapter(context)
        return NfcAvailability(
            hasHardware = adapter != null,
            isEnabled = adapter?.isEnabled == true
        )
    }

    fun openNfcSettings(context: Context) {
        runCatching {
            val intent = Intent(Settings.ACTION_NFC_SETTINGS).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
        }
    }

    fun triggerTapHaptic(context: Context) {
        runCatching {
            val vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val vm = context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager
                vm?.defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
            }
            if (vibrator != null && vibrator.hasVibrator()) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    vibrator.vibrate(VibrationEffect.createOneShot(45L, VibrationEffect.DEFAULT_AMPLITUDE))
                } else {
                    @Suppress("DEPRECATION")
                    vibrator.vibrate(45L)
                }
            }
        }
    }

    fun extractUriFromIntent(intent: Intent?): String? {
        if (intent == null) return null
        val action = intent.action
        if (action == NfcAdapter.ACTION_NDEF_DISCOVERED ||
            action == NfcAdapter.ACTION_TECH_DISCOVERED ||
            action == NfcAdapter.ACTION_TAG_DISCOVERED
        ) {
            val rawMsgs = IntentCompat.getParcelableArrayExtra(
                intent,
                NfcAdapter.EXTRA_NDEF_MESSAGES,
                NdefMessage::class.java
            )
            if (rawMsgs != null) {
                for (parcelable in rawMsgs) {
                    val msg = parcelable as? NdefMessage ?: continue
                    extractUriFromNdefMessage(msg)?.let { return it }
                }
            }
            intent.dataString?.takeIf { it.isNotBlank() }?.let { return it }
        }
        return null
    }

    fun extractUriFromNdefMessage(message: NdefMessage): String? {
        for (record in message.records) {
            val uri = record.toUri()?.toString()
            if (!uri.isNullOrBlank()) return uri
            if (record.tnf == NdefRecord.TNF_WELL_KNOWN && record.type.contentEquals(NdefRecord.RTD_TEXT)) {
                val text = decodeTextRecord(record.payload)
                val parsed = NetworkUtils.parseShareInput(text)
                if (parsed.code != null) return text
            }
        }
        return null
    }

    suspend fun readUriFromTag(tag: Tag): String? = withContext(Dispatchers.IO) {
        // 1. Standard NDEF read (covers physical NDEF tags and most HCE Type 4 tags)
        val ndef = Ndef.get(tag)
        if (ndef != null) {
            try {
                ndef.connect()
                val msg = ndef.ndefMessage ?: ndef.cachedNdefMessage
                if (msg != null) {
                    extractUriFromNdefMessage(msg)?.let { return@withContext it }
                }
            } catch (_: Exception) {
            } finally {
                runCatching { ndef.close() }
            }
        }

        // 2. Raw ISO-DEP Type 4 NDEF read fallback (guarantees Phone-to-Phone HCE compatibility)
        val isoDep = IsoDep.get(tag) ?: return@withContext null
        try {
            isoDep.timeout = 2500
            isoDep.connect()

            // Select NFC Forum Type 4 AID (D2760000850101), fallback to custom AeroDrop AID
            val selectNdefAid = byteArrayOf(
                0x00, 0xA4.toByte(), 0x04, 0x00, 0x07,
                0xD2.toByte(), 0x76, 0x00, 0x00, 0x85.toByte(), 0x01, 0x01, 0x00
            )
            var resp = isoDep.transceive(selectNdefAid)
            if (!isSuccessSw(resp)) {
                val selectCustomAid = byteArrayOf(
                    0x00, 0xA4.toByte(), 0x04, 0x00, 0x09,
                    0xF0.toByte(), 0x41, 0x45, 0x52, 0x4F, 0x44, 0x52, 0x4F, 0x50, 0x00
                )
                resp = isoDep.transceive(selectCustomAid)
                if (!isSuccessSw(resp)) return@withContext null
            }

            // Select NDEF File E104
            val selectNdefFile = byteArrayOf(
                0x00, 0xA4.toByte(), 0x00, 0x0C, 0x02, 0xE1.toByte(), 0x04
            )
            resp = isoDep.transceive(selectNdefFile)
            if (!isSuccessSw(resp)) return@withContext null

            // Read 2-byte NLEN
            val readLenCmd = byteArrayOf(0x00, 0xB0.toByte(), 0x00, 0x00, 0x02)
            resp = isoDep.transceive(readLenCmd)
            if (!isSuccessSw(resp) || resp.size < 4) return@withContext null
            val nlen = ((resp[0].toInt() and 0xFF) shl 8) or (resp[1].toInt() and 0xFF)
            if (nlen <= 0 || nlen > 4096) return@withContext null

            // Read full NDEF message across chunks
            val ndefBytes = ByteArray(nlen)
            var offset = 0
            while (offset < nlen) {
                val filePos = 2 + offset
                val chunkLen = minOf(200, nlen - offset)
                val readCmd = byteArrayOf(
                    0x00,
                    0xB0.toByte(),
                    ((filePos ushr 8) and 0xFF).toByte(),
                    (filePos and 0xFF).toByte(),
                    chunkLen.toByte()
                )
                val chunkResp = isoDep.transceive(readCmd)
                if (!isSuccessSw(chunkResp) || chunkResp.size <= 2) return@withContext null
                val dataCount = minOf(chunkResp.size - 2, nlen - offset)
                System.arraycopy(chunkResp, 0, ndefBytes, offset, dataCount)
                offset += dataCount
            }

            val parsedMsg = NdefMessage(ndefBytes)
            extractUriFromNdefMessage(parsedMsg)
        } catch (_: Exception) {
            null
        } finally {
            runCatching { isoDep.close() }
        }
    }

    suspend fun writeUriToTag(
        context: Context,
        tag: Tag,
        uri: String,
        includeAar: Boolean = true
    ): Result<String> = withContext(Dispatchers.IO) {
        val records = buildList {
            add(NdefRecord.createUri(uri))
            if (includeAar) {
                add(NdefRecord.createApplicationRecord(context.packageName))
            }
        }.toTypedArray()
        val message = NdefMessage(records)
        val messageSize = message.toByteArray().size

        val ndef = Ndef.get(tag)
        if (ndef != null) {
            try {
                ndef.connect()
                if (!ndef.isWritable) {
                    return@withContext Result.failure(IllegalStateException("This NFC tag is read-only."))
                }
                if (ndef.maxSize < messageSize) {
                    // Retry without AAR if tag has small capacity (e.g., NTAG203 137 bytes)
                    val compactMsg = NdefMessage(arrayOf(NdefRecord.createUri(uri)))
                    if (ndef.maxSize < compactMsg.toByteArray().size) {
                        return@withContext Result.failure(
                            IllegalStateException("Tag too small (${ndef.maxSize}B). Needs ${compactMsg.toByteArray().size}B.")
                        )
                    }
                    ndef.writeNdefMessage(compactMsg)
                    return@withContext Result.success("Written compact AeroDrop link to NFC tag!")
                }
                ndef.writeNdefMessage(message)
                return@withContext Result.success("Written AeroDrop link to NFC tag!")
            } catch (e: Exception) {
                return@withContext Result.failure(
                    IllegalStateException(e.message ?: "Hold tag steady until vibration confirms write.")
                )
            } finally {
                runCatching { ndef.close() }
            }
        }

        val formatable = NdefFormatable.get(tag)
            ?: return@withContext Result.failure(IllegalStateException("Unsupported NFC tag type (not NDEF compatible)."))

        try {
            formatable.connect()
            formatable.format(message)
            Result.success("Formatted & wrote AeroDrop link to NFC tag!")
        } catch (e: Exception) {
            Result.failure(IllegalStateException(e.message ?: "Failed to format NFC tag."))
        } finally {
            runCatching { formatable.close() }
        }
    }

    fun enableReaderMode(
        activity: Activity,
        onTagDiscovered: (Tag) -> Unit
    ) {
        val adapter = NfcAdapter.getDefaultAdapter(activity) ?: return
        if (!adapter.isEnabled) return
        val flags = NfcAdapter.FLAG_READER_NFC_A or
            NfcAdapter.FLAG_READER_NFC_B or
            NfcAdapter.FLAG_READER_NFC_F or
            NfcAdapter.FLAG_READER_NFC_V or
            NfcAdapter.FLAG_READER_NO_PLATFORM_SOUNDS
        val options = Bundle().apply {
            putInt(NfcAdapter.EXTRA_READER_PRESENCE_CHECK_DELAY, 250)
        }
        runCatching {
            adapter.enableReaderMode(activity, { tag -> onTagDiscovered(tag) }, flags, options)
        }
    }

    fun disableReaderMode(activity: Activity) {
        val adapter = NfcAdapter.getDefaultAdapter(activity) ?: return
        runCatching { adapter.disableReaderMode(activity) }
    }

    private fun isSuccessSw(resp: ByteArray): Boolean {
        return resp.size >= 2 &&
            resp[resp.size - 2] == 0x90.toByte() &&
            resp[resp.size - 1] == 0x00.toByte()
    }

    private fun decodeTextRecord(payload: ByteArray): String {
        if (payload.isEmpty()) return ""
        val status = payload[0].toInt() and 0xFF
        val langLen = status and 0x3F
        if (1 + langLen >= payload.size) return ""
        val charset = if ((status and 0x80) == 0) Charsets.UTF_8 else Charsets.UTF_16
        return String(payload, 1 + langLen, payload.size - 1 - langLen, charset)
    }
}

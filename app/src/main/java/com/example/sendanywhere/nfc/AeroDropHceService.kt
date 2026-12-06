package com.example.sendanywhere.nfc

import android.nfc.cardemulation.HostApduService
import android.os.Bundle
import java.nio.ByteBuffer

/**
 * Pure Kotlin NFC Forum Type 4 Tag APDU state machine.
 * Emulates AID D2760000850101 (NDEF Tag Application) and custom AeroDrop AID F04145524F44524F50
 * so any Android phone tapping back-to-back reads the share link natively via HCE without
 * deprecated Android Beam.
 */
class Type4NdefTagEmulator(
    private val payloadProvider: () -> String
) {
    private enum class SelectedFile {
        NONE,
        CC,
        NDEF
    }

    private var selectedAid = false
    private var selectedFile = SelectedFile.NONE
    private var cachedNdefFile: ByteArray = buildNdefFile(payloadProvider())

    fun reset() {
        selectedAid = false
        selectedFile = SelectedFile.NONE
    }

    fun processCommandApdu(apdu: ByteArray): ByteArray {
        if (apdu.size < 4) return SW_WRONG_LENGTH

        val cla = apdu[0].toInt() and 0xFF
        val ins = apdu[1].toInt() and 0xFF
        val p1 = apdu[2].toInt() and 0xFF
        val p2 = apdu[3].toInt() and 0xFF

        if (cla != 0x00) return SW_CLASS_NOT_SUPPORTED

        return when (ins) {
            0xA4 -> handleSelect(apdu, p1, p2)
            0xB0 -> handleReadBinary(apdu, p1, p2)
            else -> SW_INS_NOT_SUPPORTED
        }
    }

    private fun handleSelect(apdu: ByteArray, p1: Int, p2: Int): ByteArray {
        if (apdu.size < 5) return SW_WRONG_LENGTH
        val lc = apdu[4].toInt() and 0xFF
        if (apdu.size < 5 + lc) return SW_WRONG_LENGTH
        val data = apdu.copyOfRange(5, 5 + lc)

        // Select by DF Name (AID)
        if (p1 == 0x04 && p2 == 0x00) {
            return if (data.contentEquals(NDEF_TAG_AID) || data.contentEquals(AERODROP_CUSTOM_AID)) {
                selectedAid = true
                selectedFile = SelectedFile.NONE
                cachedNdefFile = buildNdefFile(payloadProvider())
                SW_OK
            } else {
                selectedAid = false
                selectedFile = SelectedFile.NONE
                SW_FILE_NOT_FOUND
            }
        }

        // Select EF by File ID
        if (p1 == 0x00 && (p2 == 0x0C || p2 == 0x00) && lc == 2) {
            if (!selectedAid) return SW_COMMAND_NOT_ALLOWED
            return when {
                data.contentEquals(CC_FILE_ID) -> {
                    selectedFile = SelectedFile.CC
                    SW_OK
                }
                data.contentEquals(NDEF_FILE_ID) -> {
                    selectedFile = SelectedFile.NDEF
                    cachedNdefFile = buildNdefFile(payloadProvider())
                    SW_OK
                }
                else -> SW_FILE_NOT_FOUND
            }
        }

        return SW_WRONG_P1_P2
    }

    private fun handleReadBinary(apdu: ByteArray, p1: Int, p2: Int): ByteArray {
        if (!selectedAid || selectedFile == SelectedFile.NONE) return SW_COMMAND_NOT_ALLOWED
        val offset = (p1 shl 8) or p2
        val rawLe = if (apdu.size >= 5) (apdu[4].toInt() and 0xFF) else 0
        val requestedLen = if (rawLe == 0) 256 else rawLe

        val source = when (selectedFile) {
            SelectedFile.CC -> CC_FILE_BYTES
            SelectedFile.NDEF -> cachedNdefFile
            SelectedFile.NONE -> return SW_COMMAND_NOT_ALLOWED
        }

        if (offset < 0 || offset > source.size) return SW_WRONG_P1_P2
        val available = (source.size - offset).coerceAtLeast(0)
        val count = minOf(requestedLen, available)
        val response = ByteArray(count + 2)
        if (count > 0) {
            System.arraycopy(source, offset, response, 0, count)
        }
        response[count] = 0x90.toByte()
        response[count + 1] = 0x00.toByte()
        return response
    }

    companion object {
        val NDEF_TAG_AID = byteArrayOf(
            0xD2.toByte(), 0x76.toByte(), 0x00.toByte(), 0x00.toByte(),
            0x85.toByte(), 0x01.toByte(), 0x01.toByte()
        )
        val AERODROP_CUSTOM_AID = byteArrayOf(
            0xF0.toByte(), 0x41.toByte(), 0x45.toByte(), 0x52.toByte(),
            0x4F.toByte(), 0x44.toByte(), 0x52.toByte(), 0x4F.toByte(), 0x50.toByte()
        )
        val CC_FILE_ID = byteArrayOf(0xE1.toByte(), 0x03.toByte())
        val NDEF_FILE_ID = byteArrayOf(0xE1.toByte(), 0x04.toByte())

        // Standard NFC Forum Type 4 Tag Capability Container (15 bytes, NDEF max 4095 bytes, R=open, W=locked)
        val CC_FILE_BYTES = byteArrayOf(
            0x00.toByte(), 0x0F.toByte(), // CCLEN = 15
            0x20.toByte(),                // Mapping Version 2.0
            0x00.toByte(), 0xF9.toByte(), // MLe = 249
            0x00.toByte(), 0xFF.toByte(), // MLc = 255
            0x04.toByte(), 0x06.toByte(), // T=04 (NDEF File Control TLV), L=06
            0xE1.toByte(), 0x04.toByte(), // NDEF File ID = E104
            0x0F.toByte(), 0xFF.toByte(), // Max NDEF File Size = 4095 bytes
            0x00.toByte(),                // Read access granted
            0xFF.toByte()                 // Write access denied (read-only virtual tag)
        )

        val SW_OK = byteArrayOf(0x90.toByte(), 0x00.toByte())
        val SW_FILE_NOT_FOUND = byteArrayOf(0x6A.toByte(), 0x82.toByte())
        val SW_WRONG_P1_P2 = byteArrayOf(0x6A.toByte(), 0x86.toByte())
        val SW_WRONG_LENGTH = byteArrayOf(0x67.toByte(), 0x00.toByte())
        val SW_COMMAND_NOT_ALLOWED = byteArrayOf(0x69.toByte(), 0x86.toByte())
        val SW_INS_NOT_SUPPORTED = byteArrayOf(0x6D.toByte(), 0x00.toByte())
        val SW_CLASS_NOT_SUPPORTED = byteArrayOf(0x6E.toByte(), 0x00.toByte())

        fun encodeNdefUriMessage(uri: String): ByteArray {
            val clean = uri.trim().ifBlank { "aerodrop://open" }
            val (prefixCode, bodyStr) = when {
                clean.startsWith("https://") -> 0x04.toByte() to clean.removePrefix("https://")
                clean.startsWith("http://") -> 0x03.toByte() to clean.removePrefix("http://")
                else -> 0x00.toByte() to clean
            }
            val bodyBytes = bodyStr.toByteArray(Charsets.UTF_8)
            val payloadLen = 1 + bodyBytes.size

            return if (payloadLen <= 255) {
                ByteBuffer.allocate(4 + payloadLen).apply {
                    put(0xD1.toByte()) // MB=1, ME=1, CF=0, SR=1, IL=0, TNF=0x01
                    put(0x01.toByte()) // TYPE_LENGTH = 1
                    put(payloadLen.toByte())
                    put(0x55.toByte()) // 'U'
                    put(prefixCode)
                    put(bodyBytes)
                }.array()
            } else {
                ByteBuffer.allocate(7 + payloadLen).apply {
                    put(0xC1.toByte()) // MB=1, ME=1, CF=0, SR=0, IL=0, TNF=0x01
                    put(0x01.toByte()) // TYPE_LENGTH = 1
                    putInt(payloadLen)
                    put(0x55.toByte()) // 'U'
                    put(prefixCode)
                    put(bodyBytes)
                }.array()
            }
        }

        fun buildNdefFile(uri: String): ByteArray {
            val msg = encodeNdefUriMessage(uri)
            val nlen = msg.size
            val out = ByteArray(2 + nlen)
            out[0] = ((nlen ushr 8) and 0xFF).toByte()
            out[1] = (nlen and 0xFF).toByte()
            System.arraycopy(msg, 0, out, 2, nlen)
            return out
        }
    }
}

class AeroDropHceService : HostApduService() {

    private val emulator = Type4NdefTagEmulator {
        currentSharePayload
    }

    override fun processCommandApdu(commandApdu: ByteArray?, extras: Bundle?): ByteArray {
        val cmd = commandApdu ?: return Type4NdefTagEmulator.SW_WRONG_LENGTH
        val response = emulator.processCommandApdu(cmd)
        if (response.size > 2 && cmd.size >= 2 && cmd[1] == 0xB0.toByte()) {
            onPeerReadSharePayload?.invoke(currentSharePayload)
        }
        return response
    }

    override fun onDeactivated(reason: Int) {
        emulator.reset()
    }

    companion object {
        const val DEFAULT_OPEN_URI = "https://determined-charisma-production.up.railway.app/?open=1"

        @Volatile
        var currentSharePayload: String = DEFAULT_OPEN_URI

        @Volatile
        var onPeerReadSharePayload: ((String) -> Unit)? = null
    }
}

package com.example.sendanywhere.network

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.nio.ByteBuffer
import kotlin.random.Random

data class StunMappedEndpoint(
    val publicIp: String,
    val publicPort: Int,
    val localPort: Int
)

/**
 * Minimal zero-dependency RFC 5389 STUN Binding probe.
 * Discovers the device's reflexive public IPv4 & NAT port mapping in ~100ms
 * without requiring third-party WebRTC binaries.
 */
object StunProbe {

    private const val STUN_MAGIC_COOKIE = 0x2112A442
    private val STUN_SERVERS = listOf(
        "stun.l.google.com" to 19302,
        "stun.cloudflare.com" to 3478
    )

    suspend fun discoverPublicEndpoint(timeoutMs: Int = 1200): StunMappedEndpoint? = withContext(Dispatchers.IO) {
        for ((host, port) in STUN_SERVERS) {
            val res = querySingleServer(host, port, timeoutMs)
            if (res != null) return@withContext res
        }
        null
    }

    private fun querySingleServer(host: String, port: Int, timeoutMs: Int): StunMappedEndpoint? {
        return try {
            val txId = ByteArray(12).also { Random.nextBytes(it) }
            val request = ByteBuffer.allocate(20).apply {
                putShort(0x0001) // Binding Request
                putShort(0x0000) // Message Length = 0
                putInt(STUN_MAGIC_COOKIE)
                put(txId)
            }.array()

            DatagramSocket().use { socket ->
                socket.soTimeout = timeoutMs
                val addr = InetAddress.getByName(host)
                socket.send(DatagramPacket(request, request.size, addr, port))

                val buf = ByteArray(512)
                val packet = DatagramPacket(buf, buf.size)
                socket.receive(packet)
                parseStunBindingResponse(packet.data, packet.length, txId, socket.localPort)
            }
        } catch (_: Exception) {
            null
        }
    }

    internal fun parseStunBindingResponse(
        data: ByteArray,
        length: Int,
        expectedTxId: ByteArray,
        localPort: Int
    ): StunMappedEndpoint? {
        if (length < 20) return null
        val bb = ByteBuffer.wrap(data, 0, length)
        val msgType = bb.short.toInt() and 0xFFFF
        if (msgType != 0x0101) return null // Binding Success Response
        val msgLen = bb.short.toInt() and 0xFFFF
        val cookie = bb.int
        if (cookie != STUN_MAGIC_COOKIE) return null

        val rxTxId = ByteArray(12)
        bb.get(rxTxId)
        if (!rxTxId.contentEquals(expectedTxId)) return null

        val end = minOf(length, 20 + msgLen)
        while (bb.position() + 4 <= end) {
            val attrType = bb.short.toInt() and 0xFFFF
            val attrLen = bb.short.toInt() and 0xFFFF
            if (bb.position() + attrLen > end) break

            if ((attrType == 0x0020 || attrType == 0x0001) && attrLen >= 8) {
                bb.get() // reserved
                val family = bb.get().toInt() and 0xFF
                val rawPort = bb.short.toInt() and 0xFFFF
                if (family == 0x01) { // IPv4
                    val rawIp = bb.int
                    val mappedPort = if (attrType == 0x0020) rawPort xor (STUN_MAGIC_COOKIE ushr 16) else rawPort
                    val mappedIpInt = if (attrType == 0x0020) rawIp xor STUN_MAGIC_COOKIE else rawIp
                    val ip = listOf(
                        (mappedIpInt ushr 24) and 0xFF,
                        (mappedIpInt ushr 16) and 0xFF,
                        (mappedIpInt ushr 8) and 0xFF,
                        mappedIpInt and 0xFF
                    ).joinToString(".")
                    return StunMappedEndpoint(ip, mappedPort, localPort)
                } else {
                    bb.position(bb.position() + (attrLen - 4))
                }
            } else {
                bb.position(bb.position() + attrLen)
            }
            val pad = (4 - (attrLen % 4)) % 4
            if (bb.position() + pad <= end) {
                bb.position(bb.position() + pad)
            }
        }
        return null
    }
}

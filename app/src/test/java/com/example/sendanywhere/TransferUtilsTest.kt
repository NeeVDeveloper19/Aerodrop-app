package com.example.sendanywhere

import com.example.sendanywhere.model.DevicePlatform
import com.example.sendanywhere.model.FormatUtils
import com.example.sendanywhere.network.NetworkUtils
import com.example.sendanywhere.network.StunProbe
import com.example.sendanywhere.network.WebPortalHtml
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer

class TransferUtilsTest {

    @Test
    fun formatBytes_scalesProperly() {
        assertEquals("512 B", FormatUtils.formatBytes(512))
        assertEquals("1.5 KB", FormatUtils.formatBytes(1536))
        assertEquals("2.0 MB", FormatUtils.formatBytes(2L * 1024L * 1024L))
        assertEquals("1.50 GB", FormatUtils.formatBytes((1.5 * 1024 * 1024 * 1024).toLong()))
    }

    @Test
    fun formatCodeSpaced_splitsSixDigits() {
        assertEquals("482 915", FormatUtils.formatCodeSpaced("482915"))
        assertEquals("482", FormatUtils.formatCodeSpaced("482"))
    }

    @Test
    fun generate6DigitCode_producesSixNumericCharacters() {
        repeat(20) {
            val code = NetworkUtils.generate6DigitCode()
            assertEquals(6, code.length)
            assertTrue(code.all { it.isDigit() })
        }
    }

    @Test
    fun detectPlatformFromUserAgent_recognizesAppleAndAndroid() {
        assertEquals(
            DevicePlatform.APPLE_IOS,
            NetworkUtils.detectPlatformFromUserAgent("Mozilla/5.0 (iPhone; CPU iPhone OS 18_0 like Mac OS X)")
        )
        assertEquals(
            DevicePlatform.APPLE_MAC,
            NetworkUtils.detectPlatformFromUserAgent("Mozilla/5.0 (Macintosh; Intel Mac OS X 14_5)")
        )
        assertEquals(
            DevicePlatform.ANDROID,
            NetworkUtils.detectPlatformFromUserAgent("Mozilla/5.0 (Linux; Android 15; Pixel 9)")
        )
    }

    @Test
    fun webPortalHtml_containsAcceptAndUploadHooks() {
        val html = WebPortalHtml.buildHtml("Pixel Test")
        assertTrue(html.contains("/api/info"))
        assertTrue(html.contains("/api/accept"))
        assertTrue(html.contains("/api/download/"))
        assertTrue(html.contains("/api/upload"))
        assertTrue(html.contains("Pixel Test"))
    }

    @Test
    fun normalizeRelayWsUrl_handlesHttpHttpsWsWssAndBareHosts() {
        assertEquals("wss://relay.example.com", NetworkUtils.normalizeRelayWsUrl("https://relay.example.com/"))
        assertEquals("wss://relay.example.com", NetworkUtils.normalizeRelayWsUrl("wss://relay.example.com/"))
        assertEquals("ws://192.168.1.10:8080", NetworkUtils.normalizeRelayWsUrl("http://192.168.1.10:8080/"))
        assertEquals("wss://relay.example.com", NetworkUtils.normalizeRelayWsUrl("relay.example.com"))
        assertEquals("", NetworkUtils.normalizeRelayWsUrl("   "))
    }

    @Test
    fun relayWsToWebUrl_buildsShareableBrowserLink() {
        assertEquals(
            "https://relay.example.com/?code=482915",
            NetworkUtils.relayWsToWebUrl("wss://relay.example.com", "482915")
        )
        assertEquals(
            "http://10.0.0.5:8080/?code=123456",
            NetworkUtils.relayWsToWebUrl("ws://10.0.0.5:8080", "123456")
        )
    }

    @Test
    fun parseShareInput_parsesCodesLocalLinksRelayLinksAndDeepLinks() {
        val plain = NetworkUtils.parseShareInput("482 915")
        assertEquals("482915", plain.code)
        assertEquals(null, plain.relayWsUrl)
        assertEquals(null, plain.directHttpUrl)

        val lan = NetworkUtils.parseShareInput("http://192.168.1.42:8765/?code=901234")
        assertEquals("901234", lan.code)
        assertEquals("http://192.168.1.42:8765", lan.directHttpUrl)
        assertEquals(null, lan.relayWsUrl)

        val relayWeb = NetworkUtils.parseShareInput("https://aerodrop-relay.onrender.com/?code=554433")
        assertEquals("554433", relayWeb.code)
        assertEquals("wss://aerodrop-relay.onrender.com", relayWeb.relayWsUrl)
        assertEquals(null, relayWeb.directHttpUrl)

        val deepLink = NetworkUtils.parseShareInput("aerodrop://code/778899?relay=wss%3A%2F%2Frelay.aerodrop.app")
        assertEquals("778899", deepLink.code)
        assertEquals("wss://relay.aerodrop.app", deepLink.relayWsUrl)

        val smartDirect = NetworkUtils.buildSmartShareLink(
            code = "654321",
            relayWebUrl = null,
            directUrls = listOf("http://192.168.1.5:8765", "http://[2409:4050:1::2]:8765")
        )
        val parsedDirect = NetworkUtils.parseShareInput(smartDirect)
        assertEquals("654321", parsedDirect.code)
        assertEquals(2, parsedDirect.directUrls.size)
        assertEquals("http://192.168.1.5:8765", parsedDirect.directHttpUrl)
        assertEquals("http://[2409:4050:1::2]:8765", parsedDirect.directUrls[1])
    }

    @Test
    fun resolveEffectiveRelayUrl_prefersUserOverrideAndNormalizes() {
        assertEquals(
            "wss://custom.relay.dev",
            NetworkUtils.resolveEffectiveRelayUrl("https://custom.relay.dev/")
        )
        assertEquals(
            NetworkUtils.resolveCandidateRelayUrls("").first(),
            NetworkUtils.resolveEffectiveRelayUrl("   ")
        )
    }

    @Test
    fun parseStunBindingResponse_decodesXorMappedIpv4AndPort() {
        val txId = ByteArray(12) { (it + 1).toByte() }
        val magicCookie = 0x2112A442
        val expectedPort = 54321
        val expectedIp = (203 shl 24) or (0 shl 16) or (113 shl 8) or 42
        val xorPort = expectedPort xor (magicCookie ushr 16)
        val xorIp = expectedIp xor magicCookie

        val packet = ByteBuffer.allocate(32).apply {
            putShort(0x0101) // Binding Success Response
            putShort(12) // Attribute length (4 header + 8 value)
            putInt(magicCookie)
            put(txId)
            putShort(0x0020) // XOR-MAPPED-ADDRESS
            putShort(8)
            put(0)
            put(0x01) // IPv4
            putShort(xorPort.toShort())
            putInt(xorIp)
        }.array()

        val parsed = StunProbe.parseStunBindingResponse(packet, packet.size, txId, 8765)
        assertNotNull(parsed)
        assertEquals("203.0.113.42", parsed?.publicIp)
        assertEquals(54321, parsed?.publicPort)
        assertEquals(8765, parsed?.localPort)
    }

    @Test
    fun computeParallelRanges_covers100PercentContiguouslyWithoutGapsOrOverlap() {
        assertTrue(NetworkUtils.computeParallelRanges(0L).isEmpty())

        val small = NetworkUtils.computeParallelRanges(1024L * 1024L)
        assertEquals(1, small.size)
        assertEquals(0L, small[0].start)
        assertEquals(1024L * 1024L - 1L, small[0].end)

        val mediumSize = 10L * 1024L * 1024L + 777L
        val medium = NetworkUtils.computeParallelRanges(mediumSize)
        assertEquals(4, medium.size)
        assertEquals(0L, medium.first().start)
        assertEquals(mediumSize - 1L, medium.last().end)
        assertEquals(mediumSize, medium.sumOf { it.length })
        for (i in 1 until medium.size) {
            assertEquals(medium[i - 1].end + 1L, medium[i].start)
        }

        val largeSize = 96L * 1024L * 1024L + 12345L
        val large = NetworkUtils.computeParallelRanges(largeSize)
        assertEquals(6, large.size)
        assertEquals(0L, large.first().start)
        assertEquals(largeSize - 1L, large.last().end)
        assertEquals(largeSize, large.sumOf { it.length })
        for (i in 1 until large.size) {
            assertEquals(large[i - 1].end + 1L, large[i].start)
        }

        val jumboSize = 256L * 1024L * 1024L + 999L
        val jumbo = NetworkUtils.computeParallelRanges(jumboSize)
        assertEquals(8, jumbo.size)
        assertEquals(0L, jumbo.first().start)
        assertEquals(jumboSize - 1L, jumbo.last().end)
        assertEquals(jumboSize, jumbo.sumOf { it.length })
        for (i in 1 until jumbo.size) {
            assertEquals(jumbo[i - 1].end + 1L, jumbo[i].start)
        }
    }

    @Test
    fun resolveCandidateRelayUrls_mergesCustomCommaSeparatedAndDefaultRelays() {
        val builtInDefaults = NetworkUtils.resolveCandidateRelayUrls("")
        val list = NetworkUtils.resolveCandidateRelayUrls("https://india.example.com, wss://sg.example.com/")
        assertEquals(2 + builtInDefaults.size, list.size)
        assertEquals("wss://india.example.com", list[0])
        assertEquals("wss://sg.example.com", list[1])
        assertEquals(builtInDefaults, list.drop(2))
    }

    @Test
    fun appendAutoAcceptParam_appendsOnceWithoutDuplication() {
        assertEquals(
            "https://determined-charisma-production.up.railway.app/?code=482915&auto=1",
            NetworkUtils.appendAutoAcceptParam("https://determined-charisma-production.up.railway.app/?code=482915")
        )
        assertEquals(
            "https://determined-charisma-production.up.railway.app/?code=482915&auto=1",
            NetworkUtils.appendAutoAcceptParam("https://determined-charisma-production.up.railway.app/?code=482915&auto=1")
        )
        assertEquals(
            "aerodrop://code/123456?auto=1",
            NetworkUtils.appendAutoAcceptParam("aerodrop://code/123456")
        )
    }

    @Test
    fun parseShareInput_extractsWhatsappMultiLineMessageAndAutoFlag() {
        val whatsappMessage = """
            Tap to receive 3 files (125.4 MB) directly in AeroDrop:
            https://determined-charisma-production.up.railway.app/?code=839201&auto=1

            6-Digit Key: 839201
        """.trimIndent()
        val parsed = NetworkUtils.parseShareInput(whatsappMessage)
        assertEquals("839201", parsed.code)
        assertEquals("wss://determined-charisma-production.up.railway.app", parsed.relayWsUrl)
        assertTrue(parsed.autoAccept)
    }

    @Test
    fun offerCancelledException_isDistinctFromIoException() {
        val ex: Throwable = com.example.sendanywhere.network.OfferCancelledException("Cancelled by sender")
        assertTrue(ex is IllegalStateException)
        assertTrue(ex !is java.io.IOException)
    }
}

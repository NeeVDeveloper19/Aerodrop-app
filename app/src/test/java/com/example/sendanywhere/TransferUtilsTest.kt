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

    @Test
    fun smartShareLink_embedsAndParsesWifiDirectCredentials() {
        val link = NetworkUtils.buildSmartShareLink(
            code = "912345",
            relayWebUrl = "https://determined-charisma-production.up.railway.app/?code=912345",
            directUrls = listOf("http://192.168.49.1:8765"),
            wifiDirectSsid = "DIRECT-Aero-5G",
            wifiDirectPass = "pass1234"
        )
        val autoLink = NetworkUtils.appendAutoAcceptParam(link)
        val parsed = NetworkUtils.parseShareInput(autoLink)
        assertEquals("912345", parsed.code)
        assertEquals("DIRECT-Aero-5G", parsed.wifiDirectSsid)
        assertEquals("pass1234", parsed.wifiDirectPass)
        assertTrue(parsed.autoAccept)
        assertEquals("wss://determined-charisma-production.up.railway.app", parsed.relayWsUrl)
    }

    @Test
    fun bleBeaconPayload_roundTripsNamePortCodeAndWifiDirectFlag() {
        val encoded = com.example.sendanywhere.network.BleProximityManager.encodeBeaconPayload(
            deviceName = "Pixel 9 Pro Max Ultra",
            port = 8765,
            activeCode = "654321",
            hasWifiDirect = true
        )
        val decoded = com.example.sendanywhere.network.BleProximityManager.decodeBeaconPayload(encoded)
        assertNotNull(decoded)
        assertEquals(8765, decoded?.port)
        assertEquals("654321", decoded?.activeCode)
        assertTrue(decoded?.hasWifiDirect == true)
        assertTrue(decoded?.deviceName?.startsWith("Pixel 9 Pro") == true)

        val idleEncoded = com.example.sendanywhere.network.BleProximityManager.encodeBeaconPayload(
            deviceName = "Galaxy S25",
            port = 8766,
            activeCode = null,
            hasWifiDirect = false
        )
        val idleDecoded = com.example.sendanywhere.network.BleProximityManager.decodeBeaconPayload(idleEncoded)
        assertNotNull(idleDecoded)
        assertEquals("Galaxy S25", idleDecoded?.deviceName)
        assertEquals(null, idleDecoded?.activeCode)
        assertEquals(8766, idleDecoded?.port)
        assertEquals(false, idleDecoded?.hasWifiDirect)
    }

    @Test
    fun type4NdefTagEmulator_servesAidCcAndDynamicNdefUri() {
        val shareUrl = "https://determined-charisma-production.up.railway.app/?code=778899&auto=1"
        val emulator = com.example.sendanywhere.nfc.Type4NdefTagEmulator { shareUrl }

        // 1. Unknown AID returns 6A 82
        val badAid = emulator.processCommandApdu(
            byteArrayOf(0x00, 0xA4.toByte(), 0x04, 0x00, 0x04, 0x01, 0x02, 0x03, 0x04)
        )
        assertEquals(0x6A.toByte(), badAid[0])
        assertEquals(0x82.toByte(), badAid[1])

        // 2. Select NDEF Type 4 AID (D2760000850101)
        val selectAidResp = emulator.processCommandApdu(
            byteArrayOf(
                0x00, 0xA4.toByte(), 0x04, 0x00, 0x07,
                0xD2.toByte(), 0x76, 0x00, 0x00, 0x85.toByte(), 0x01, 0x01, 0x00
            )
        )
        assertEquals(2, selectAidResp.size)
        assertEquals(0x90.toByte(), selectAidResp[0])
        assertEquals(0x00.toByte(), selectAidResp[1])

        // 3. Select CC File E103 & Read 15 bytes
        val selectCc = emulator.processCommandApdu(
            byteArrayOf(0x00, 0xA4.toByte(), 0x00, 0x0C, 0x02, 0xE1.toByte(), 0x03)
        )
        assertEquals(0x90.toByte(), selectCc[0])
        val readCc = emulator.processCommandApdu(byteArrayOf(0x00, 0xB0.toByte(), 0x00, 0x00, 0x0F))
        assertEquals(17, readCc.size)
        assertEquals(0x20.toByte(), readCc[2]) // Type 4 v2.0

        // 4. Select NDEF File E104 & Read NLEN + Record
        val selectNdef = emulator.processCommandApdu(
            byteArrayOf(0x00, 0xA4.toByte(), 0x00, 0x0C, 0x02, 0xE1.toByte(), 0x04)
        )
        assertEquals(0x90.toByte(), selectNdef[0])
        val readLen = emulator.processCommandApdu(byteArrayOf(0x00, 0xB0.toByte(), 0x00, 0x00, 0x02))
        val nlen = ((readLen[0].toInt() and 0xFF) shl 8) or (readLen[1].toInt() and 0xFF)
        assertTrue(nlen > 10)

        val readPayload = emulator.processCommandApdu(byteArrayOf(0x00, 0xB0.toByte(), 0x00, 0x02, nlen.toByte()))
        assertEquals(nlen + 2, readPayload.size)
        // Record header 0xD1, Type 'U' (0x55), URI prefix 0x04 ("https://")
        assertEquals(0xD1.toByte(), readPayload[0])
        assertEquals(0x55.toByte(), readPayload[3])
        assertEquals(0x04.toByte(), readPayload[4])
        val decodedRest = String(readPayload, 5, nlen - 5, Charsets.UTF_8)
        assertEquals(shareUrl.removePrefix("https://"), decodedRest)
    }

    @Test
    fun shouldAutoSwitchToDirectHotspot_routesBySizeNetworkAndPermissions() {
        val shareModeNearby = com.example.sendanywhere.model.ShareMode.NEARBY
        val shareModeAnywhere = com.example.sendanywhere.model.ShareMode.ANYWHERE

        // Tiny single file (< 4 MB) on existing Wi-Fi LAN stays on LAN
        assertEquals(
            false,
            NetworkUtils.shouldAutoSwitchToDirectHotspot(
                autoHotspotBoost = true,
                shareMode = shareModeNearby,
                sourceUrl = "http://192.168.1.25:8765",
                wdSsid = "DIRECT-AB-AeroDrop",
                wdPass = "Secret1234",
                totalBytes = 1024L * 1024L,
                fileCount = 1,
                hasWifiDirectPermission = true
            )
        )

        // Large single file (>= 4 MB) on shared Wi-Fi upgrades to 5GHz Direct Hotspot
        assertTrue(
            NetworkUtils.shouldAutoSwitchToDirectHotspot(
                autoHotspotBoost = true,
                shareMode = shareModeNearby,
                sourceUrl = "http://192.168.1.25:8765",
                wdSsid = "DIRECT-AB-AeroDrop",
                wdPass = "Secret1234",
                totalBytes = 12L * 1024L * 1024L,
                fileCount = 1,
                hasWifiDirectPermission = true
            )
        )

        // Multiple small files on shared Wi-Fi also upgrade to 5GHz Direct Hotspot
        assertTrue(
            NetworkUtils.shouldAutoSwitchToDirectHotspot(
                autoHotspotBoost = true,
                shareMode = shareModeNearby,
                sourceUrl = "http://192.168.1.25:8765",
                wdSsid = "DIRECT-AB-AeroDrop",
                wdPass = "Secret1234",
                totalBytes = 1500L * 1024L,
                fileCount = 3,
                hasWifiDirectPermission = true
            )
        )

        // Already on 192.168.49.1 should not re-trigger upgrade
        assertEquals(
            false,
            NetworkUtils.shouldAutoSwitchToDirectHotspot(
                autoHotspotBoost = true,
                shareMode = shareModeNearby,
                sourceUrl = "http://192.168.49.1:8765",
                wdSsid = "DIRECT-AB-AeroDrop",
                wdPass = "Secret1234",
                totalBytes = 50L * 1024L * 1024L,
                fileCount = 1,
                hasWifiDirectPermission = true
            )
        )

        // Anywhere mode on remote cellular (no LAN URL) must NOT waste time probing Wi-Fi Direct
        assertEquals(
            false,
            NetworkUtils.shouldAutoSwitchToDirectHotspot(
                autoHotspotBoost = true,
                shareMode = shareModeAnywhere,
                sourceUrl = null,
                wdSsid = "DIRECT-AB-AeroDrop",
                wdPass = "Secret1234",
                totalBytes = 50L * 1024L * 1024L,
                fileCount = 1,
                hasWifiDirectPermission = true
            )
        )

        // Anywhere mode when both devices ARE confirmed on the same LAN upgrades to 5GHz Direct Hotspot
        assertTrue(
            NetworkUtils.shouldAutoSwitchToDirectHotspot(
                autoHotspotBoost = true,
                shareMode = shareModeAnywhere,
                sourceUrl = "http://192.168.1.25:8765",
                wdSsid = "DIRECT-AB-AeroDrop",
                wdPass = "Secret1234",
                totalBytes = 25L * 1024L * 1024L,
                fileCount = 1,
                hasWifiDirectPermission = true
            )
        )

        // Toggle OFF disables auto-switching
        assertEquals(
            false,
            NetworkUtils.shouldAutoSwitchToDirectHotspot(
                autoHotspotBoost = false,
                shareMode = shareModeNearby,
                sourceUrl = "http://192.168.1.25:8765",
                wdSsid = "DIRECT-AB-AeroDrop",
                wdPass = "Secret1234",
                totalBytes = 100L * 1024L * 1024L,
                fileCount = 2,
                hasWifiDirectPermission = true
            )
        )
    }

    @Test
    fun isDirectHotspotUrl_identifiesWifiDirectGroupOwnerAddress() {
        assertTrue(NetworkUtils.isDirectHotspotUrl("http://192.168.49.1:8765"))
        assertTrue(NetworkUtils.isDirectHotspotUrl("http://192.168.49.1:8765/?code=123456"))
        assertEquals(false, NetworkUtils.isDirectHotspotUrl("http://192.168.1.10:8765"))
        assertEquals(false, NetworkUtils.isDirectHotspotUrl(null))
    }
}

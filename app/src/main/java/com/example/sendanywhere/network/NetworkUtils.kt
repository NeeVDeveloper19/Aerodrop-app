package com.example.sendanywhere.network

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import com.example.sendanywhere.model.DevicePlatform
import com.example.sendanywhere.model.ShareMode
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.NetworkInterface
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import kotlin.random.Random

data class ParsedShareInput(
    val code: String?,
    val relayWsUrl: String? = null,
    val directHttpUrl: String? = null,
    val directUrls: List<String> = emptyList(),
    val autoAccept: Boolean = false,
    val wifiDirectSsid: String? = null,
    val wifiDirectPass: String? = null
)

data class ByteRange(
    val index: Int,
    val start: Long,
    val end: Long
) {
    val length: Long get() = (end - start) + 1L
}

object NetworkUtils {

    fun computeParallelRanges(
        totalBytes: Long,
        minParallelBytes: Long = 2L * 1024L * 1024L
    ): List<ByteRange> {
        if (totalBytes <= 0L) return emptyList()
        if (totalBytes < minParallelBytes) {
            return listOf(ByteRange(index = 0, start = 0L, end = totalBytes - 1L))
        }
        val streamCount = when {
            totalBytes >= 512L * 1024L * 1024L -> 10
            totalBytes >= 128L * 1024L * 1024L -> 8
            totalBytes >= 32L * 1024L * 1024L -> 6
            else -> 4
        }
        val chunkSize = totalBytes / streamCount
        val ranges = ArrayList<ByteRange>(streamCount)
        var offset = 0L
        for (i in 0 until streamCount) {
            val end = if (i == streamCount - 1) totalBytes - 1L else (offset + chunkSize - 1L)
            ranges.add(ByteRange(index = i, start = offset, end = end))
            offset = end + 1L
        }
        return ranges
    }

    /**
     * Built-in global zero-storage relay URL(s) (deployed from `relay-server/`).
     * Supports multiple comma-separated regional relays; AeroDrop auto-selects the lowest-latency
     * relay for the sender and races all regions automatically when looking up a 6-digit key.
     */
    const val DEFAULT_PUBLIC_RELAY_URL =
        "wss://aerodrop-relay-7fc7.onrender.com,wss://determined-charisma-production.up.railway.app"

    fun resolveCandidateRelayUrls(userConfiguredUrl: String): List<String> {
        val custom = userConfiguredUrl
            .split(',', '\n', ';')
            .map { normalizeRelayWsUrl(it) }
            .filter { it.isNotBlank() }
        val builtIn = DEFAULT_PUBLIC_RELAY_URL
            .split(',', '\n', ';')
            .map { normalizeRelayWsUrl(it) }
            .filter { it.isNotBlank() }
        return (custom + builtIn).distinct()
    }

    fun normalizeRelayUrlList(raw: String): String {
        return raw.split(',', '\n', ';')
            .map { normalizeRelayWsUrl(it) }
            .filter { it.isNotBlank() }
            .distinct()
            .joinToString(", ")
    }

    fun resolveEffectiveRelayUrl(userConfiguredUrl: String): String {
        return resolveCandidateRelayUrls(userConfiguredUrl).firstOrNull().orEmpty()
    }

    fun generate6DigitCode(): String {
        return Random.nextInt(100000, 1000000).toString()
    }

    fun getDefaultDeviceName(): String {
        val manufacturer = Build.MANUFACTURER?.trim().orEmpty()
        val model = Build.MODEL?.trim().orEmpty()
        return when {
            model.isEmpty() -> "Android Device"
            model.startsWith(manufacturer, ignoreCase = true) -> model
            manufacturer.isNotEmpty() -> "$manufacturer $model"
            else -> model
        }
    }

    fun getLocalIpAddress(): String? {
        return try {
            val interfaces = NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
            val candidates = mutableListOf<Pair<Int, String>>()

            for (ni in interfaces) {
                if (!ni.isUp || ni.isLoopback) continue
                val name = ni.name.lowercase()
                if (name.startsWith("rmnet") || name.startsWith("ccmni") ||
                    name.startsWith("pdp") || name.startsWith("tun") ||
                    name.startsWith("ppp") || name.startsWith("dummy")
                ) {
                    continue
                }
                val priority = when {
                    name.startsWith("wlan") -> 1
                    name.startsWith("ap") || name.startsWith("swlan") || name.startsWith("softap") -> 2
                    name.startsWith("eth") -> 3
                    else -> 4
                }
                for (addr in ni.inetAddresses) {
                    if (!addr.isLoopbackAddress && addr is Inet4Address) {
                        val host = addr.hostAddress ?: continue
                        if (!host.startsWith("127.")) {
                            candidates.add(priority to host)
                        }
                    }
                }
            }
            candidates.minByOrNull { it.first }?.second
        } catch (_: Exception) {
            null
        }
    }

    fun getGlobalIpv6Address(): String? {
        return try {
            val interfaces = NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
            val candidates = mutableListOf<Pair<Int, String>>()
            for (ni in interfaces) {
                if (!ni.isUp || ni.isLoopback) continue
                val name = ni.name.lowercase()
                if (name.startsWith("tun") || name.startsWith("dummy")) continue
                val priority = when {
                    name.startsWith("wlan") -> 1
                    name.startsWith("rmnet") || name.startsWith("ccmni") || name.startsWith("pdp") -> 2
                    else -> 3
                }
                for (addr in ni.inetAddresses) {
                    if (addr is Inet6Address &&
                        !addr.isLoopbackAddress &&
                        !addr.isLinkLocalAddress &&
                        !addr.isSiteLocalAddress &&
                        !addr.isMulticastAddress
                    ) {
                        val raw = addr.hostAddress?.substringBefore('%') ?: continue
                        val lower = raw.lowercase()
                        if (!lower.startsWith("fc") && !lower.startsWith("fd") && !lower.startsWith("fe80")) {
                            candidates.add(priority to raw)
                        }
                    }
                }
            }
            candidates.minByOrNull { it.first }?.second
        } catch (_: Exception) {
            null
        }
    }

    fun buildSmartShareLink(
        code: String,
        relayWebUrl: String?,
        directUrls: List<String>,
        wifiDirectSsid: String? = null,
        wifiDirectPass: String? = null
    ): String {
        val base = when {
            !relayWebUrl.isNullOrBlank() -> relayWebUrl
            else -> {
                val cleanDirects = directUrls.distinct().filter { it.isNotBlank() }
                when {
                    cleanDirects.size == 1 && !cleanDirects.first().contains("[") ->
                        "${cleanDirects.first()}/?code=$code"
                    cleanDirects.isNotEmpty() -> {
                        val encoded = URLEncoder.encode(cleanDirects.joinToString(","), StandardCharsets.UTF_8.name())
                        "aerodrop://code/$code?direct=$encoded"
                    }
                    else -> "aerodrop://code/$code"
                }
            }
        }
        return if (!wifiDirectSsid.isNullOrBlank() && !wifiDirectPass.isNullOrBlank()) {
            val sep = if ('?' in base) '&' else '?'
            val ssidEnc = URLEncoder.encode(wifiDirectSsid, StandardCharsets.UTF_8.name())
            val passEnc = URLEncoder.encode(wifiDirectPass, StandardCharsets.UTF_8.name())
            "${base}${sep}wdSsid=$ssidEnc&wdPass=$passEnc"
        } else {
            base
        }
    }

    fun isWifiConnected(context: Context): Boolean {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return false
        val network = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(network) ?: return false
        return caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
    }

    fun isLanOrHotspotAvailable(context: Context, localIp: String? = getLocalIpAddress()): Boolean {
        return isWifiConnected(context) || !localIp.isNullOrBlank()
    }

    fun detectPlatformFromUserAgent(userAgent: String?): DevicePlatform {
        val ua = userAgent?.lowercase().orEmpty()
        return when {
            "iphone" in ua || "ipad" in ua || "ipod" in ua -> DevicePlatform.APPLE_IOS
            "macintosh" in ua || "mac os x" in ua -> DevicePlatform.APPLE_MAC
            "android" in ua -> DevicePlatform.ANDROID
            ua.isNotBlank() -> DevicePlatform.WEB_BROWSER
            else -> DevicePlatform.UNKNOWN
        }
    }

    fun normalizeRelayWsUrl(raw: String): String {
        val trimmed = raw.trim().trimEnd('/')
        if (trimmed.isBlank()) return ""
        return when {
            trimmed.startsWith("wss://", ignoreCase = true) -> "wss://" + trimmed.substring(6)
            trimmed.startsWith("ws://", ignoreCase = true) -> "ws://" + trimmed.substring(5)
            trimmed.startsWith("https://", ignoreCase = true) -> "wss://" + trimmed.substring(8)
            trimmed.startsWith("http://", ignoreCase = true) -> "ws://" + trimmed.substring(7)
            else -> "wss://$trimmed"
        }
    }

    fun relayWsToWebUrl(relayWsUrl: String, code: String): String? {
        val clean = normalizeRelayWsUrl(relayWsUrl)
        if (clean.isBlank()) return null
        val httpBase = when {
            clean.startsWith("wss://") -> "https://" + clean.removePrefix("wss://")
            clean.startsWith("ws://") -> "http://" + clean.removePrefix("ws://")
            else -> return null
        }
        return "$httpBase/?code=$code"
    }

    fun appendAutoAcceptParam(url: String): String {
        val trimmed = url.trim()
        if (trimmed.isBlank()) return trimmed
        if (Regex("(^|[?&])auto=(1|true)($|&)", RegexOption.IGNORE_CASE).containsMatchIn(trimmed)) {
            return trimmed
        }
        val sep = if ('?' in trimmed) '&' else '?'
        return "${trimmed}${sep}auto=1"
    }

    fun parseShareInput(raw: String): ParsedShareInput {
        val trimmed = raw.trim()
        if (trimmed.isBlank()) return ParsedShareInput(null)

        val embeddedUrl = Regex("(https?://\\S+|wss?://\\S+|aerodrop://\\S+)", RegexOption.IGNORE_CASE)
            .find(trimmed)
            ?.value
            ?.trimEnd('.', ',', ')', ']', '>', '"', '\'')
        val candidateUrl = when {
            trimmed.startsWith("http://", ignoreCase = true) ||
                trimmed.startsWith("https://", ignoreCase = true) ||
                trimmed.startsWith("ws://", ignoreCase = true) ||
                trimmed.startsWith("wss://", ignoreCase = true) ||
                trimmed.startsWith("aerodrop://", ignoreCase = true) -> trimmed
            else -> embeddedUrl
        }

        val codeTarget = candidateUrl ?: trimmed
        val codeFromParam = Regex("code=(\\d{6})").find(codeTarget)?.groupValues?.getOrNull(1)
        val codeFromPath = Regex("aerodrop://code/(\\d{6})").find(codeTarget)?.groupValues?.getOrNull(1)
        val digitsOnly = codeTarget.filter { it.isDigit() }
        val fallbackCode = if (digitsOnly.length == 6) digitsOnly else null
        val code = codeFromParam ?: codeFromPath ?: fallbackCode

        if (candidateUrl != null) {
            return runCatching {
                val uri = URI(candidateUrl)
                val queryParams = uri.rawQuery
                    ?.split('&')
                    ?.mapNotNull { part ->
                        val eq = part.indexOf('=')
                        if (eq > 0) {
                            part.substring(0, eq) to URLDecoder.decode(part.substring(eq + 1), StandardCharsets.UTF_8.name())
                        } else null
                    }
                    ?.toMap()
                    .orEmpty()

                val autoAccept = queryParams["auto"] == "1" ||
                    queryParams["auto"].equals("true", ignoreCase = true)
                val wdSsid = queryParams["wdSsid"]?.takeIf { it.isNotBlank() }
                val wdPass = queryParams["wdPass"]?.takeIf { it.isNotBlank() }

                val directList = queryParams["direct"]
                    ?.split(',')
                    ?.map { it.trim().trimEnd('/') }
                    ?.filter { it.startsWith("http://") || it.startsWith("https://") }
                    .orEmpty()

                val relayParam = queryParams["relay"]?.takeIf { it.isNotBlank() }
                if (relayParam != null || directList.isNotEmpty()) {
                    return ParsedShareInput(
                        code = code,
                        relayWsUrl = relayParam?.let { normalizeRelayWsUrl(it) },
                        directHttpUrl = directList.firstOrNull(),
                        directUrls = directList,
                        autoAccept = autoAccept,
                        wifiDirectSsid = wdSsid,
                        wifiDirectPass = wdPass
                    )
                }

                val host = uri.host.orEmpty()
                val port = uri.port
                val scheme = uri.scheme?.lowercase().orEmpty()
                val isPrivateIp = host.startsWith("192.168.") ||
                    host.startsWith("10.") ||
                    Regex("^172\\.(1[6-9]|2\\d|3[0-1])\\.").containsMatchIn(host)

                if (scheme == "http" && (isPrivateIp || port in 8765..8767)) {
                    val base = if (port > 0) "http://$host:$port" else "http://$host"
                    ParsedShareInput(
                        code = code,
                        directHttpUrl = base,
                        directUrls = listOf(base),
                        autoAccept = autoAccept,
                        wifiDirectSsid = wdSsid,
                        wifiDirectPass = wdPass
                    )
                } else if (scheme == "http" || scheme == "https" || scheme == "ws" || scheme == "wss") {
                    val wsScheme = if (scheme == "https" || scheme == "wss") "wss" else "ws"
                    val authority = if (port > 0) "$host:$port" else host
                    ParsedShareInput(
                        code = code,
                        relayWsUrl = "$wsScheme://$authority",
                        autoAccept = autoAccept,
                        wifiDirectSsid = wdSsid,
                        wifiDirectPass = wdPass
                    )
                } else {
                    ParsedShareInput(
                        code = code,
                        autoAccept = autoAccept,
                        wifiDirectSsid = wdSsid,
                        wifiDirectPass = wdPass
                    )
                }
            }.getOrDefault(ParsedShareInput(code = code))
        }

        return ParsedShareInput(code = code)
    }

    const val AUTO_HOTSPOT_MIN_SINGLE_FILE_BYTES = 4L * 1024L * 1024L

    fun isDirectHotspotUrl(url: String?): Boolean {
        if (url.isNullOrBlank()) return false
        return url.contains(WifiDirectGroupInfo.DEFAULT_GO_IP)
    }

    fun shouldAutoSwitchToDirectHotspot(
        autoHotspotBoost: Boolean,
        shareMode: ShareMode,
        sourceUrl: String?,
        wdSsid: String?,
        wdPass: String?,
        totalBytes: Long,
        fileCount: Int,
        hasWifiDirectPermission: Boolean
    ): Boolean {
        if (!autoHotspotBoost || !hasWifiDirectPermission) return false
        if (wdSsid.isNullOrBlank() || wdPass.isNullOrBlank()) return false
        if (isDirectHotspotUrl(sourceUrl)) return false

        // When no LAN URL is available (e.g., no shared Wi-Fi router), always use Direct Hotspot
        // if we are in Nearby mode or have local direct credentials.
        if (sourceUrl.isNullOrBlank()) {
            return shareMode == ShareMode.NEARBY
        }

        // If on the same Wi-Fi LAN: tiny single-file transfers (< 4 MB) finish faster on the existing
        // LAN connection than a ~1.5s P2P group join; larger or multi-file transfers switch to 5 GHz Direct Hotspot.
        if (fileCount <= 1 && totalBytes in 1L until AUTO_HOTSPOT_MIN_SINGLE_FILE_BYTES) {
            return false
        }
        return true
    }
}

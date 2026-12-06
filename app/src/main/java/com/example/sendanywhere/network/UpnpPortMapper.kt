package com.example.sendanywhere.network

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.URI
import java.util.concurrent.TimeUnit

/**
 * Lightweight zero-dependency UPnP IGD port mapper.
 * Automatically asks a home/office Wi-Fi router to forward AeroDrop's local port
 * so remote phones can connect directly P2P without cloud file storage.
 */
object UpnpPortMapper {

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(1500, TimeUnit.MILLISECONDS)
        .readTimeout(1500, TimeUnit.MILLISECONDS)
        .writeTimeout(1500, TimeUnit.MILLISECONDS)
        .build()

    suspend fun tryMapPortAndGetExternalUrl(
        localIp: String,
        port: Int
    ): String? = withContext(Dispatchers.IO) {
        try {
            val locationUrl = discoverIgdLocation() ?: return@withContext null
            val controlInfo = fetchWanIpControlUrl(locationUrl) ?: return@withContext null
            val (controlUrl, serviceType) = controlInfo

            val mapped = addPortMapping(
                controlUrl = controlUrl,
                serviceType = serviceType,
                localIp = localIp,
                port = port
            )
            if (!mapped) return@withContext null

            val externalIp = getExternalIpAddress(controlUrl, serviceType) ?: return@withContext null
            if (externalIp.isBlank() || externalIp == "0.0.0.0" || externalIp.startsWith("192.168.") || externalIp.startsWith("10.")) {
                return@withContext null
            }
            "http://$externalIp:$port"
        } catch (_: Exception) {
            null
        }
    }

    private fun discoverIgdLocation(): String? {
        val searchTargets = listOf(
            "urn:schemas-upnp-org:device:InternetGatewayDevice:1",
            "urn:schemas-upnp-org:service:WANIPConnection:1",
            "urn:schemas-upnp-org:service:WANPPPConnection:1"
        )
        DatagramSocket().use { socket ->
            socket.soTimeout = 700
            val group = InetAddress.getByName("239.255.255.250")
            for (st in searchTargets) {
                val query = buildString {
                    append("M-SEARCH * HTTP/1.1\r\n")
                    append("HOST: 239.255.255.250:1900\r\n")
                    append("MAN: \"ssdp:discover\"\r\n")
                    append("MX: 1\r\n")
                    append("ST: $st\r\n\r\n")
                }.toByteArray(Charsets.UTF_8)
                try {
                    socket.send(DatagramPacket(query, query.size, group, 1900))
                } catch (_: Exception) {
                }
            }

            val buf = ByteArray(4096)
            val deadline = System.currentTimeMillis() + 900L
            while (System.currentTimeMillis() < deadline) {
                try {
                    val resp = DatagramPacket(buf, buf.size)
                    socket.receive(resp)
                    val text = String(resp.data, 0, resp.length, Charsets.UTF_8)
                    val locLine = text.lineSequence().firstOrNull {
                        it.startsWith("location:", ignoreCase = true)
                    }
                    val location = locLine?.substringAfter(':')?.trim()
                    if (!location.isNullOrBlank()) return location
                } catch (_: Exception) {
                    break
                }
            }
        }
        return null
    }

    private fun fetchWanIpControlUrl(locationUrl: String): Pair<String, String>? {
        val req = Request.Builder().url(locationUrl).get().build()
        val xml = httpClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return null
            resp.body.string()
        }
        val serviceRegex = Regex(
            "<service>.*?<serviceType>(urn:schemas-upnp-org:service:WAN(?:IP|PPP)Connection:\\d+)</serviceType>.*?<controlURL>(.*?)</controlURL>.*?</service>",
            setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE)
        )
        val match = serviceRegex.find(xml) ?: return null
        val serviceType = match.groupValues[1].trim()
        val rawControl = match.groupValues[2].trim()
        val baseUri = URI(locationUrl)
        val resolved = baseUri.resolve(rawControl).toString()
        return resolved to serviceType
    }

    private fun addPortMapping(
        controlUrl: String,
        serviceType: String,
        localIp: String,
        port: Int
    ): Boolean {
        val body = """
            <?xml version="1.0"?>
            <s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/">
              <s:Body>
                <u:AddPortMapping xmlns:u="$serviceType">
                  <NewRemoteHost></NewRemoteHost>
                  <NewExternalPort>$port</NewExternalPort>
                  <NewProtocol>TCP</NewProtocol>
                  <NewInternalPort>$port</NewInternalPort>
                  <NewInternalClient>$localIp</NewInternalClient>
                  <NewEnabled>1</NewEnabled>
                  <NewPortMappingDescription>AeroDrop P2P</NewPortMappingDescription>
                  <NewLeaseDuration>3600</NewLeaseDuration>
                </u:AddPortMapping>
              </s:Body>
            </s:Envelope>
        """.trimIndent()
        val req = Request.Builder()
            .url(controlUrl)
            .header("SOAPAction", "\"$serviceType#AddPortMapping\"")
            .post(body.toRequestBody("text/xml; charset=\"utf-8\"".toMediaType()))
            .build()
        return httpClient.newCall(req).execute().use { it.isSuccessful }
    }

    private fun getExternalIpAddress(controlUrl: String, serviceType: String): String? {
        val body = """
            <?xml version="1.0"?>
            <s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/">
              <s:Body>
                <u:GetExternalIPAddress xmlns:u="$serviceType" />
              </s:Body>
            </s:Envelope>
        """.trimIndent()
        val req = Request.Builder()
            .url(controlUrl)
            .header("SOAPAction", "\"$serviceType#GetExternalIPAddress\"")
            .post(body.toRequestBody("text/xml; charset=\"utf-8\"".toMediaType()))
            .build()
        val xml = httpClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return null
            resp.body.string()
        }
        return Regex("<NewExternalIPAddress>(.*?)</NewExternalIPAddress>", RegexOption.IGNORE_CASE)
            .find(xml)
            ?.groupValues
            ?.getOrNull(1)
            ?.trim()
    }
}

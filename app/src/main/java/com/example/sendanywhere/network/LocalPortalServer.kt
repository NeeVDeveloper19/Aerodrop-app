package com.example.sendanywhere.network

import android.content.Context
import android.net.Uri
import com.example.sendanywhere.model.DevicePlatform
import com.example.sendanywhere.model.IncomingTransferOffer
import com.example.sendanywhere.model.RemoteFileDescriptor
import com.example.sendanywhere.model.SelectedFileItem
import com.example.sendanywhere.model.ShareMode
import com.example.sendanywhere.utils.FileStorageHelper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.FileInputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.ByteBuffer
import java.nio.channels.Channels
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel
import java.util.Collections
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

class OfferCancelledException(message: String) : IllegalStateException(message)

class LocalPortalServer(
    private val context: Context,
    private val deviceNameProvider: () -> String,
    private val onReceiverAccepted: (code: String, platform: DevicePlatform, viaDirectHotspot: Boolean) -> Unit,
    private val onOutgoingProgress: (transferredBytes: Long, speedBytesPerSec: Long) -> Unit,
    private val onOutgoingCompleted: () -> Unit,
    private val onIncomingOfferDecision: suspend (IncomingTransferOffer) -> Boolean,
    private val onIncomingPeerPushOffer: (IncomingTransferOffer) -> Unit,
    private val onIncomingStreamStarted: (IncomingTransferOffer) -> Unit,
    private val onIncomingStreamProgress: (transferredBytes: Long, totalBytes: Long, speedBytesPerSec: Long) -> Unit,
    private val onIncomingStreamCompleted: (IncomingTransferOffer, List<Uri>, Long) -> Unit,
    private val onIncomingStreamFailed: (String) -> Unit,
    private val onTransferCancelledByPeer: (code: String) -> Unit = {}
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var serverSocketChannel: ServerSocketChannel? = null
    private val running = AtomicBoolean(false)

    @Volatile
    var port: Int = DEFAULT_PORT
        private set

    @Volatile
    private var activeCode: String = ""

    @Volatile
    private var offeredFiles: List<SelectedFileItem> = emptyList()

    @Volatile
    private var wifiDirectSsid: String? = null

    @Volatile
    private var wifiDirectPass: String? = null

    private val totalServedBytes = AtomicLong(0L)
    private val outgoingTickLock = Any()
    @Volatile
    private var lastOutgoingTickMs: Long = 0L
    private var outgoingBytesSinceTick: Long = 0L
    private val outgoingCompletedFired = AtomicBoolean(false)
    private val outgoingCancelled = AtomicBoolean(false)
    private val incomingCancelled = AtomicBoolean(false)
    private val activeOutgoingSockets = Collections.synchronizedSet(mutableSetOf<Socket>())
    private val activeIncomingCalls = Collections.synchronizedSet(mutableSetOf<Call>())

    private val httpClient = OkHttpClient.Builder()
        .dispatcher(Dispatcher().apply {
            maxRequests = 48
            maxRequestsPerHost = 20
        })
        .connectionPool(ConnectionPool(20, 2, TimeUnit.MINUTES))
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .writeTimeout(20, TimeUnit.SECONDS)
        .build()

    fun startServer(): Int {
        if (running.get() && serverSocketChannel != null) return port
        val candidates = listOf(DEFAULT_PORT, 8766, 8767, 0)
        for (p in candidates) {
            try {
                val ssc = ServerSocketChannel.open().apply {
                    configureBlocking(true)
                    socket().reuseAddress = true
                    runCatching { socket().receiveBufferSize = 2 * 1024 * 1024 }
                    socket().bind(InetSocketAddress(p), 64)
                }
                serverSocketChannel = ssc
                port = ssc.socket().localPort
                running.set(true)
                scope.launch { acceptLoop(ssc) }
                return port
            } catch (_: Exception) {
            }
        }
        return DEFAULT_PORT
    }

    fun updateWifiDirectCredentials(ssid: String?, pass: String?) {
        wifiDirectSsid = ssid?.takeIf { it.isNotBlank() }
        wifiDirectPass = pass?.takeIf { it.isNotBlank() }
    }

    fun setOfferedFiles(
        code: String,
        files: List<SelectedFileItem>,
        wdSsid: String? = wifiDirectSsid,
        wdPass: String? = wifiDirectPass
    ) {
        activeCode = code
        offeredFiles = files
        updateWifiDirectCredentials(wdSsid, wdPass)
        totalServedBytes.set(0L)
        outgoingCompletedFired.set(false)
        outgoingCancelled.set(false)
        synchronized(outgoingTickLock) {
            lastOutgoingTickMs = 0L
            outgoingBytesSinceTick = 0L
        }
    }

    fun clearOfferedFiles() {
        outgoingCancelled.set(true)
        activeCode = ""
        offeredFiles = emptyList()
        totalServedBytes.set(0L)
        outgoingCompletedFired.set(false)
        synchronized(outgoingTickLock) {
            lastOutgoingTickMs = 0L
            outgoingBytesSinceTick = 0L
        }
        closeActiveOutgoingSockets()
    }

    fun cancelActiveTransfers() {
        incomingCancelled.set(true)
        outgoingCancelled.set(true)
        synchronized(activeIncomingCalls) {
            activeIncomingCalls.forEach { runCatching { it.cancel() } }
            activeIncomingCalls.clear()
        }
        closeActiveOutgoingSockets()
    }

    fun notifyCancelToPeer(baseUrl: String, code: String) {
        val cleanBase = baseUrl.trim().trimEnd('/')
        if (cleanBase.isBlank() || code.isBlank()) return
        scope.launch(Dispatchers.IO) {
            runCatching {
                val req = Request.Builder()
                    .url("$cleanBase/api/cancel?code=$code")
                    .post(ByteArray(0).toRequestBody(null))
                    .build()
                httpClient.newCall(req).execute().close()
            }
        }
    }

    private fun closeActiveOutgoingSockets() {
        synchronized(activeOutgoingSockets) {
            activeOutgoingSockets.forEach { runCatching { it.close() } }
            activeOutgoingSockets.clear()
        }
    }

    fun stopServer() {
        running.set(false)
        try {
            serverSocketChannel?.close()
        } catch (_: Exception) {
        }
        serverSocketChannel = null
    }

    private suspend fun acceptLoop(ssc: ServerSocketChannel) = withContext(Dispatchers.IO) {
        while (running.get() && isActive) {
            try {
                val socketChannel = ssc.accept()
                scope.launch { handleClient(socketChannel) }
            } catch (_: Exception) {
                if (!running.get()) break
            }
        }
    }

    private suspend fun handleClient(socketChannel: SocketChannel) {
        socketChannel.use { ch ->
            val client = ch.socket()
            runCatching {
                client.tcpNoDelay = true
                client.sendBufferSize = 2 * 1024 * 1024
                client.receiveBufferSize = 2 * 1024 * 1024
                client.trafficClass = 0x10
            }
            val input = BufferedInputStream(client.getInputStream(), 512 * 1024)
            val output = BufferedOutputStream(client.getOutputStream(), 1024 * 1024)

            while (running.get()) {
                client.soTimeout = 30000
                val requestLine = readLineCrlf(input) ?: break
                if (requestLine.isBlank()) continue
                val parts = requestLine.split(" ")
                if (parts.size < 2) break
                val method = parts[0].uppercase()
                val fullPath = parts[1]
                val pathOnly = fullPath.substringBefore("?")
                val query = fullPath.substringAfter("?", "")

                val headers = mutableMapOf<String, String>()
                while (true) {
                    val line = readLineCrlf(input) ?: break
                    if (line.isEmpty()) break
                    val colon = line.indexOf(':')
                    if (colon > 0) {
                        val key = line.substring(0, colon).trim().lowercase()
                        val value = line.substring(colon + 1).trim()
                        headers[key] = value
                    }
                }

                // Disable socket timeout for long-running streaming & user accept prompts
                client.soTimeout = 0

                val wantsClose = headers["connection"]?.equals("close", ignoreCase = true) == true
                val keepAlive = !wantsClose
                val userAgent = headers["user-agent"]
                val platform = NetworkUtils.detectPlatformFromUserAgent(userAgent)
                val viaDirectHotspot = client.localAddress?.hostAddress == WifiDirectGroupInfo.DEFAULT_GO_IP ||
                    client.inetAddress?.hostAddress?.startsWith("192.168.49.") == true

                when {
                    method == "OPTIONS" -> {
                        val extra = "Access-Control-Allow-Methods: GET, POST, HEAD, OPTIONS\r\n" +
                            "Access-Control-Allow-Headers: *\r\n"
                        writeResponseHeader(output, "204 No Content", "text/plain", 0L, extra, keepAlive)
                        output.flush()
                    }

                    method == "GET" && pathOnly == "/" -> {
                        val html = WebPortalHtml.buildHtml(deviceNameProvider()).toByteArray(Charsets.UTF_8)
                        writeResponseHeader(output, "200 OK", "text/html; charset=utf-8", html.size.toLong(), keepAlive = keepAlive)
                        output.write(html)
                        output.flush()
                    }

                    method == "GET" && pathOnly == "/api/info" -> {
                        val json = buildOfferJson().toByteArray(Charsets.UTF_8)
                        writeResponseHeader(output, "200 OK", "application/json; charset=utf-8", json.size.toLong(), keepAlive = keepAlive)
                        output.write(json)
                        output.flush()
                    }

                    method == "POST" && pathOnly == "/api/accept" -> {
                        val reqCode = parseQueryParam(query, "code") ?: activeCode
                        if (reqCode == activeCode && offeredFiles.isNotEmpty()) {
                            onReceiverAccepted(reqCode, platform, viaDirectHotspot)
                            val body = """{"accepted":true}""".toByteArray(Charsets.UTF_8)
                            writeResponseHeader(output, "200 OK", "application/json", body.size.toLong(), keepAlive = keepAlive)
                            output.write(body)
                        } else {
                            val body = """{"accepted":false}""".toByteArray(Charsets.UTF_8)
                            writeResponseHeader(output, "404 Not Found", "application/json", body.size.toLong(), keepAlive = keepAlive)
                            output.write(body)
                        }
                        output.flush()
                    }

                    method == "POST" && pathOnly == "/api/cancel" -> {
                        val reqCode = parseQueryParam(query, "code") ?: activeCode
                        val body = """{"cancelled":true}""".toByteArray(Charsets.UTF_8)
                        writeResponseHeader(output, "200 OK", "application/json", body.size.toLong(), keepAlive = keepAlive)
                        output.write(body)
                        output.flush()
                        if (reqCode.isNotBlank() && reqCode == activeCode) {
                            clearOfferedFiles()
                            onTransferCancelledByPeer(reqCode)
                        }
                        break
                    }

                    (method == "GET" || method == "HEAD") && pathOnly.startsWith("/api/download/") -> {
                        val indexStr = pathOnly.removePrefix("/api/download/")
                        val index = indexStr.toIntOrNull()
                        val files = offeredFiles
                        if (index == null || index !in files.indices) {
                            val msg = "File not found".toByteArray()
                            writeResponseHeader(output, "404 Not Found", "text/plain", msg.size.toLong(), keepAlive = keepAlive)
                            if (method == "GET") output.write(msg)
                            output.flush()
                            if (!keepAlive) break
                            continue
                        }
                        val targetFile = files[index]
                        if (method == "HEAD") {
                            val extra = "Accept-Ranges: bytes\r\n"
                            writeResponseHeader(output, "200 OK", targetFile.mimeType, targetFile.sizeBytes, extra, keepAlive && targetFile.sizeBytes >= 0)
                            output.flush()
                            if (!keepAlive) break
                            continue
                        }
                        onReceiverAccepted(activeCode, platform, viaDirectHotspot)
                        val streamKeepAlive = keepAlive && targetFile.sizeBytes > 0L
                        activeOutgoingSockets.add(client)
                        try {
                            streamFileToSocket(
                                file = targetFile,
                                isLastFile = (index == files.lastIndex),
                                rangeHeader = headers["range"],
                                keepAlive = streamKeepAlive,
                                socketChannel = ch,
                                output = output
                            )
                        } finally {
                            activeOutgoingSockets.remove(client)
                        }
                        if (!streamKeepAlive || outgoingCancelled.get()) break
                    }

                    method == "POST" && pathOnly == "/api/upload" -> {
                        handleIncomingUpload(input, output, headers, platform)
                        break
                    }

                    method == "POST" && pathOnly == "/api/offer-notify" -> {
                        handleIncomingOfferNotify(client, input, output, headers)
                    }

                    else -> {
                        val body = "Not Found".toByteArray()
                        writeResponseHeader(output, "404 Not Found", "text/plain", body.size.toLong(), keepAlive = keepAlive)
                        output.write(body)
                        output.flush()
                    }
                }
                if (!keepAlive) break
            }
        }
    }

    private fun buildOfferJson(): String {
        val files = offeredFiles
        val json = JSONObject()
        json.put("active", files.isNotEmpty() && activeCode.isNotEmpty())
        json.put("code", activeCode)
        json.put("senderName", deviceNameProvider())
        json.put("senderPlatform", DevicePlatform.ANDROID.name)
        val total = files.sumOf { it.sizeBytes }
        json.put("totalBytes", total)
        val wdSsid = wifiDirectSsid
        val wdPass = wifiDirectPass
        if (!wdSsid.isNullOrBlank() && !wdPass.isNullOrBlank()) {
            json.put("wdSsid", wdSsid)
            json.put("wdPass", wdPass)
            json.put("wdIp", WifiDirectGroupInfo.DEFAULT_GO_IP)
        }
        val arr = JSONArray()
        files.forEachIndexed { idx, item ->
            arr.put(
                JSONObject().apply {
                    put("index", idx)
                    put("name", item.name)
                    put("sizeBytes", item.sizeBytes)
                    put("mimeType", item.mimeType)
                }
            )
        }
        json.put("files", arr)
        return json.toString()
    }

    private fun reportOutgoingChunk(read: Int, isProbeRange: Boolean) {
        if (isProbeRange || read <= 0) return
        val totalNow = totalServedBytes.addAndGet(read.toLong())
        var emitSpeed: Long? = null
        val now = System.currentTimeMillis()
        synchronized(outgoingTickLock) {
            if (lastOutgoingTickMs == 0L) lastOutgoingTickMs = now
            outgoingBytesSinceTick += read
            val dt = now - lastOutgoingTickMs
            if (dt >= 250L) {
                emitSpeed = (outgoingBytesSinceTick * 1000L) / dt.coerceAtLeast(1L)
                lastOutgoingTickMs = now
                outgoingBytesSinceTick = 0L
            }
        }
        emitSpeed?.let { onOutgoingProgress(totalNow, it) }
    }

    private fun streamFileToSocket(
        file: SelectedFileItem,
        isLastFile: Boolean,
        rangeHeader: String?,
        keepAlive: Boolean,
        socketChannel: SocketChannel,
        output: OutputStream
    ) {
        val totalSize = file.sizeBytes
        var startByte = 0L
        var endByte = if (totalSize > 0) totalSize - 1 else -1L
        var isPartial = false

        if (!rangeHeader.isNullOrBlank() && rangeHeader.startsWith("bytes=") && totalSize > 0) {
            val spec = rangeHeader.removePrefix("bytes=").trim()
            val dash = spec.indexOf('-')
            if (dash >= 0) {
                val startStr = spec.substring(0, dash).trim()
                val endStr = spec.substring(dash + 1).trim()
                startByte = startStr.toLongOrNull() ?: 0L
                if (endStr.isNotEmpty()) {
                    endByte = (endStr.toLongOrNull() ?: (totalSize - 1)).coerceAtMost(totalSize - 1)
                }
                if (startByte in 0..endByte) {
                    isPartial = true
                }
            }
        }

        val contentLength = if (totalSize > 0) (endByte - startByte + 1) else -1L
        val isProbeRange = isPartial && contentLength in 1..4 && startByte == 0L
        val encodedName = URLEncoder.encode(file.name, "UTF-8").replace("+", "%20")
        val extraHeaders = buildString {
            append("Accept-Ranges: bytes\r\n")
            append("Content-Disposition: attachment; filename=\"${file.name.replace("\"", "")}\"; filename*=UTF-8''$encodedName\r\n")
            if (isPartial && totalSize > 0) {
                append("Content-Range: bytes $startByte-$endByte/$totalSize\r\n")
            }
        }

        val status = if (isPartial) "206 Partial Content" else "200 OK"
        writeResponseHeader(output, status, file.mimeType, contentLength, extraHeaders, keepAlive)
        output.flush()

        val bufSize = 1024 * 1024
        val afd = runCatching { context.contentResolver.openAssetFileDescriptor(file.uri, "r") }.getOrNull()
        if (afd != null) {
            val fis = FileInputStream(afd.fileDescriptor)
            try {
                val channel = fis.channel
                var pos = afd.startOffset + startByte
                var remaining = if (contentLength > 0) contentLength else Long.MAX_VALUE

                // Kernel zero-copy sendfile path via FileChannel.transferTo -> SocketChannel
                var useFallbackRead = isProbeRange || contentLength <= 0
                if (!useFallbackRead) {
                    try {
                        while (remaining > 0 && !outgoingCancelled.get()) {
                            val burst = minOf(remaining, 4L * 1024L * 1024L)
                            val transferred = channel.transferTo(pos, burst, socketChannel)
                            if (transferred <= 0L) {
                                useFallbackRead = true
                                break
                            }
                            pos += transferred
                            remaining -= transferred
                            reportOutgoingChunk(transferred.toInt(), isProbeRange = false)
                        }
                    } catch (_: Exception) {
                        if (remaining > 0 && !outgoingCancelled.get()) {
                            useFallbackRead = true
                        }
                    }
                }

                if (useFallbackRead && remaining > 0 && !outgoingCancelled.get()) {
                    channel.position(pos)
                    val byteArray = ByteArray(bufSize)
                    val bb = ByteBuffer.wrap(byteArray)
                    while (remaining > 0 && !outgoingCancelled.get()) {
                        bb.clear()
                        if (remaining < bufSize) {
                            bb.limit(remaining.toInt())
                        }
                        val read = channel.read(bb)
                        if (read <= 0) break
                        output.write(byteArray, 0, read)
                        if (contentLength > 0) remaining -= read
                        reportOutgoingChunk(read, isProbeRange)
                    }
                }
            } finally {
                runCatching { fis.close() }
                runCatching { afd.close() }
            }
        } else {
            val stream = context.contentResolver.openInputStream(file.uri)
                ?: throw IllegalStateException("Cannot open ${file.name}")

            stream.use { input ->
                if (startByte > 0) {
                    var toSkip = startByte
                    while (toSkip > 0) {
                        val skipped = input.skip(toSkip)
                        if (skipped <= 0) break
                        toSkip -= skipped
                    }
                }
                val buffer = ByteArray(bufSize)
                var remaining = if (contentLength > 0) contentLength else Long.MAX_VALUE
                while (remaining > 0 && !outgoingCancelled.get()) {
                    val maxRead = minOf(buffer.size.toLong(), remaining).toInt()
                    val read = input.read(buffer, 0, maxRead)
                    if (read == -1) break
                    output.write(buffer, 0, read)
                    if (contentLength > 0) remaining -= read
                    reportOutgoingChunk(read, isProbeRange)
                }
            }
        }

        output.flush()
        if (!isProbeRange) {
            val finalTotal = totalServedBytes.get()
            val grandTotal = offeredFiles.sumOf { it.sizeBytes }
            if ((grandTotal > 0 && finalTotal >= grandTotal) || (totalSize <= 0 && isLastFile)) {
                if (outgoingCompletedFired.compareAndSet(false, true)) {
                    onOutgoingProgress(finalTotal, 0L)
                    onOutgoingCompleted()
                }
            }
        }
    }

    private suspend fun handleIncomingUpload(
        input: InputStream,
        output: OutputStream,
        headers: Map<String, String>,
        platform: DevicePlatform
    ) {
        val rawName = headers["x-file-name"]?.let {
            try { URLDecoder.decode(it, "UTF-8") } catch (_: Exception) { it }
        } ?: "incoming_file_${System.currentTimeMillis()}"
        val fileSize = headers["x-file-size"]?.toLongOrNull()
            ?: headers["content-length"]?.toLongOrNull()
            ?: -1L
        val mimeType = headers["x-mime-type"] ?: FileStorageHelper.guessMimeType(rawName) ?: "application/octet-stream"
        val senderName = headers["x-sender-name"] ?: platform.label

        val offer = IncomingTransferOffer(
            offerId = UUID.randomUUID().toString(),
            code = NetworkUtils.generate6DigitCode(),
            senderName = senderName,
            senderPlatform = platform,
            files = listOf(RemoteFileDescriptor(0, rawName, fileSize.coerceAtLeast(0L), mimeType)),
            totalBytes = fileSize.coerceAtLeast(0L),
            mode = ShareMode.NEARBY,
            isWebUpload = true
        )

        val accepted = onIncomingOfferDecision(offer)
        if (!accepted) {
            val body = """{"status":"declined"}""".toByteArray()
            writeResponseHeader(output, "403 Forbidden", "application/json", body.size.toLong())
            output.write(body)
            output.flush()
            return
        }

        onIncomingStreamStarted(offer)
        val contentLength = headers["content-length"]?.toLongOrNull() ?: fileSize
        val target = FileStorageHelper.openDownloadTarget(context, rawName, mimeType)

        try {
            val buffer = ByteArray(256 * 1024)
            var remaining = if (contentLength > 0) contentLength else Long.MAX_VALUE
            var received = 0L
            var lastTick = System.currentTimeMillis()
            var bytesSinceTick = 0L
            val startedAt = System.currentTimeMillis()

            BufferedOutputStream(target.outputStream, 512 * 1024).use { fileOut ->
                while (remaining > 0) {
                    val maxRead = minOf(buffer.size.toLong(), remaining).toInt()
                    val read = input.read(buffer, 0, maxRead)
                    if (read == -1) break
                    fileOut.write(buffer, 0, read)
                    if (contentLength > 0) remaining -= read
                    received += read
                    bytesSinceTick += read

                    val now = System.currentTimeMillis()
                    val dt = now - lastTick
                    if (dt >= 250L) {
                        val speed = (bytesSinceTick * 1000L) / dt.coerceAtLeast(1L)
                        onIncomingStreamProgress(received, contentLength.coerceAtLeast(received), speed)
                        lastTick = now
                        bytesSinceTick = 0L
                    }
                }
                fileOut.flush()
            }
            target.finalize()
            val elapsed = (System.currentTimeMillis() - startedAt).coerceAtLeast(1L)
            val avgSpeed = (received * 1000L) / elapsed
            onIncomingStreamCompleted(offer, listOf(target.uri), avgSpeed)

            val resp = """{"status":"ok","received":$received}""".toByteArray()
            writeResponseHeader(output, "200 OK", "application/json", resp.size.toLong())
            output.write(resp)
            output.flush()
        } catch (e: Exception) {
            target.abort()
            onIncomingStreamFailed(e.message ?: "Incoming stream interrupted")
            val err = """{"status":"error"}""".toByteArray()
            writeResponseHeader(output, "500 Internal Server Error", "application/json", err.size.toLong())
            output.write(err)
            output.flush()
        }
    }

    private fun handleIncomingOfferNotify(
        client: Socket,
        input: InputStream,
        output: OutputStream,
        headers: Map<String, String>
    ) {
        try {
            val contentLength = headers["content-length"]?.toIntOrNull()?.coerceIn(0, 65536) ?: 0
            if (contentLength <= 0) {
                val err = """{"ok":false}""".toByteArray()
                writeResponseHeader(output, "400 Bad Request", "application/json", err.size.toLong())
                output.write(err)
                output.flush()
                return
            }
            val bodyBytes = ByteArray(contentLength)
            var offset = 0
            while (offset < contentLength) {
                val read = input.read(bodyBytes, offset, contentLength - offset)
                if (read <= 0) break
                offset += read
            }
            val json = JSONObject(String(bodyBytes, 0, offset, Charsets.UTF_8))
            val peerIp = client.inetAddress?.hostAddress ?: return
            val peerPort = json.optInt("port", DEFAULT_PORT).coerceIn(1024, 65535)
            val code = json.optString("code", "")
            val senderName = json.optString("senderName", peerIp)
            val arr = json.optJSONArray("files") ?: JSONArray()
            val files = buildList {
                for (i in 0 until arr.length()) {
                    val obj = arr.getJSONObject(i)
                    add(
                        RemoteFileDescriptor(
                            index = obj.optInt("index", i),
                            name = obj.optString("name", "file_$i"),
                            sizeBytes = obj.optLong("sizeBytes", 0L),
                            mimeType = obj.optString("mimeType", "application/octet-stream")
                        )
                    )
                }
            }
            if (code.length == 6 && files.isNotEmpty()) {
                val wdSsid = json.optString("wdSsid").takeIf { it.isNotBlank() }
                val wdPass = json.optString("wdPass").takeIf { it.isNotBlank() }
                val offer = IncomingTransferOffer(
                    offerId = UUID.randomUUID().toString(),
                    code = code,
                    senderName = senderName,
                    senderPlatform = DevicePlatform.ANDROID,
                    files = files,
                    totalBytes = json.optLong("totalBytes", files.sumOf { it.sizeBytes }),
                    mode = ShareMode.NEARBY,
                    sourceUrl = "http://$peerIp:$peerPort",
                    wifiDirectSsid = wdSsid,
                    wifiDirectPass = wdPass
                )
                onIncomingPeerPushOffer(offer)
            }
            val resp = """{"ok":true}""".toByteArray()
            writeResponseHeader(output, "200 OK", "application/json", resp.size.toLong())
            output.write(resp)
            output.flush()
        } catch (_: Exception) {
            val err = """{"ok":false}""".toByteArray()
            writeResponseHeader(output, "400 Bad Request", "application/json", err.size.toLong())
            output.write(err)
            output.flush()
        }
    }

    suspend fun pushOfferInviteToPeer(
        peerHost: String,
        peerPort: Int,
        code: String,
        senderName: String,
        localPort: Int,
        files: List<SelectedFileItem>,
        wdSsid: String? = wifiDirectSsid,
        wdPass: String? = wifiDirectPass
    ): Boolean = withContext(Dispatchers.IO) {
        try {
            val arr = JSONArray()
            files.forEachIndexed { idx, f ->
                arr.put(
                    JSONObject().apply {
                        put("index", idx)
                        put("name", f.name)
                        put("sizeBytes", f.sizeBytes)
                        put("mimeType", f.mimeType)
                    }
                )
            }
            val payload = JSONObject().apply {
                put("code", code)
                put("senderName", senderName)
                put("port", localPort)
                put("totalBytes", files.sumOf { it.sizeBytes })
                put("files", arr)
                if (!wdSsid.isNullOrBlank() && !wdPass.isNullOrBlank()) {
                    put("wdSsid", wdSsid)
                    put("wdPass", wdPass)
                }
            }.toString()

            val req = Request.Builder()
                .url("http://$peerHost:$peerPort/api/offer-notify")
                .post(payload.toByteArray(Charsets.UTF_8).toRequestBody("application/json; charset=utf-8".toMediaType()))
                .build()
            httpClient.newCall(req).execute().use { it.isSuccessful }
        } catch (_: Exception) {
            false
        }
    }

    suspend fun scanLanSubnetForCode(localIp: String, code: String): IncomingTransferOffer? = withContext(Dispatchers.IO) {
        val parts = localIp.split(".")
        if (parts.size != 4) return@withContext null
        val prefix = "${parts[0]}.${parts[1]}.${parts[2]}"
        val selfLastOctet = parts[3].toIntOrNull()
        val probeClient = httpClient.newBuilder()
            .connectTimeout(350, TimeUnit.MILLISECONDS)
            .readTimeout(600, TimeUnit.MILLISECONDS)
            .build()

        val found = java.util.concurrent.atomic.AtomicReference<IncomingTransferOffer?>(null)
        coroutineScope {
            val semaphore = kotlinx.coroutines.sync.Semaphore(32)
            for (i in 1..254) {
                if (i == selfLastOctet) continue
                launch {
                    if (found.get() != null) return@launch
                    semaphore.acquire()
                    try {
                        if (found.get() != null) return@launch
                        val host = "$prefix.$i"
                        val req = Request.Builder().url("http://$host:$DEFAULT_PORT/api/info").get().build()
                        probeClient.newCall(req).execute().use { resp ->
                            if (!resp.isSuccessful) return@use
                            val body = resp.body.string()
                            val json = JSONObject(body)
                            val parsedOffer = parseOfferFromInfoJson(
                                json = json,
                                sourceUrl = "http://$host:$DEFAULT_PORT",
                                mode = ShareMode.NEARBY,
                                fallbackSenderName = host
                            )
                            if (parsedOffer != null && parsedOffer.code == code) {
                                found.compareAndSet(null, parsedOffer)
                            }
                        }
                    } catch (_: Exception) {
                    } finally {
                        semaphore.release()
                    }
                }
            }
        }
        found.get()
    }

    suspend fun fetchOfferFromPeer(host: String, peerPort: Int): IncomingTransferOffer? {
        return fetchOfferFromBaseUrl("http://$host:$peerPort", timeoutMs = 4000L, mode = ShareMode.NEARBY)
    }

    suspend fun fetchOfferFromBaseUrl(
        baseUrl: String,
        timeoutMs: Long = 1400L,
        mode: ShareMode = ShareMode.NEARBY
    ): IncomingTransferOffer? = withContext(Dispatchers.IO) {
        try {
            val cleanBase = baseUrl.trim().trimEnd('/')
            val probeClient = httpClient.newBuilder()
                .connectTimeout(timeoutMs, TimeUnit.MILLISECONDS)
                .readTimeout(timeoutMs, TimeUnit.MILLISECONDS)
                .build()
            val req = Request.Builder().url("$cleanBase/api/info").get().build()
            probeClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@withContext null
                val body = resp.body.string()
                val json = JSONObject(body)
                parseOfferFromInfoJson(
                    json = json,
                    sourceUrl = cleanBase,
                    mode = mode,
                    fallbackSenderName = cleanBase
                )
            }
        } catch (_: Exception) {
            null
        }
    }

    suspend fun downloadOfferFromHttpPeer(
        offer: IncomingTransferOffer,
        startFileIndex: Int = 0,
        onFileSaved: (Int, Uri) -> Unit = { _, _ -> },
        onProgress: (transferred: Long, speed: Long) -> Unit
    ): Result<Pair<List<Uri>, Long>> = withContext(Dispatchers.IO) {
        val baseUrl = offer.sourceUrl ?: return@withContext Result.failure(IllegalStateException("Missing peer URL"))
        incomingCancelled.set(false)
        try {
            val acceptReq = Request.Builder()
                .url("$baseUrl/api/accept?code=${offer.code}")
                .post(ByteArray(0).toRequestBody(null))
                .build()
            runCatching { httpClient.newCall(acceptReq).execute().close() }

            val savedUris = mutableListOf<Uri>()
            val initialCompletedBytes = offer.files
                .filter { it.index < startFileIndex }
                .sumOf { it.sizeBytes }
            val totalReceived = AtomicLong(initialCompletedBytes)
            val startedAt = System.currentTimeMillis()
            val progressLock = Any()
            var lastTick = startedAt
            var bytesSinceTick = 0L

            fun reportReceived(delta: Int) {
                if (delta <= 0) return
                val totalNow = totalReceived.addAndGet(delta.toLong())
                var emitSpeed: Long? = null
                val now = System.currentTimeMillis()
                synchronized(progressLock) {
                    bytesSinceTick += delta
                    val dt = now - lastTick
                    if (dt >= 250L) {
                        emitSpeed = (bytesSinceTick * 1000L) / dt.coerceAtLeast(1L)
                        lastTick = now
                        bytesSinceTick = 0L
                    }
                }
                emitSpeed?.let { onProgress(totalNow, it) }
            }

            for (file in offer.files) {
                if (file.index < startFileIndex) continue
                if (incomingCancelled.get() || !isActive) {
                    throw IllegalStateException("Cancelled")
                }
                val ranges = NetworkUtils.computeParallelRanges(file.sizeBytes)
                val target = FileStorageHelper.openParallelDownloadTarget(context, file.name, file.mimeType)
                try {
                    val channel = target.channel
                    if (channel != null && ranges.size > 1) {
                        coroutineScope {
                            ranges.map { range ->
                                async(Dispatchers.IO) {
                                    var rangeReceived = 0L
                                    var attempt = 0
                                    val maxRetries = 2
                                    val buf = ByteArray(256 * 1024)
                                    while (true) {
                                        if (incomingCancelled.get() || !isActive) {
                                            throw IllegalStateException("Cancelled")
                                        }
                                        val reqStart = range.start + rangeReceived
                                        val req = Request.Builder()
                                            .url("$baseUrl/api/download/${file.index}?code=${offer.code}")
                                            .header("Range", "bytes=$reqStart-${range.end}")
                                            .get()
                                            .build()
                                        val call = httpClient.newCall(req)
                                        activeIncomingCalls.add(call)
                                        try {
                                            call.execute().use { resp ->
                                                if (resp.code == 404) {
                                                    throw OfferCancelledException("Sender cancelled or closed the transfer.")
                                                }
                                                if (resp.code != 206) {
                                                    throw IllegalStateException("Peer does not support parallel range (HTTP ${resp.code})")
                                                }
                                                val input = resp.body.byteStream()
                                                while (isActive && !incomingCancelled.get() && rangeReceived < range.length) {
                                                    val maxRead = minOf(buf.size.toLong(), range.length - rangeReceived).toInt()
                                                    val read = input.read(buf, 0, maxRead)
                                                    if (read == -1) break
                                                    var writePos = range.start + rangeReceived
                                                    val bb = ByteBuffer.wrap(buf, 0, read)
                                                    while (bb.hasRemaining()) {
                                                        val written = channel.write(bb, writePos)
                                                        if (written <= 0) throw java.io.IOException("Channel write failed")
                                                        writePos += written
                                                    }
                                                    rangeReceived += read
                                                    reportReceived(read)
                                                }
                                            }
                                            if (incomingCancelled.get() || !isActive) {
                                                throw IllegalStateException("Download cancelled")
                                            }
                                            if (rangeReceived < range.length) {
                                                throw java.io.IOException("Incomplete range ($rangeReceived/${range.length})")
                                            }
                                            break
                                        } catch (ioe: java.io.IOException) {
                                            if (incomingCancelled.get() || !isActive || attempt >= maxRetries) throw ioe
                                            attempt++
                                            kotlinx.coroutines.delay(350L * attempt)
                                        } finally {
                                            activeIncomingCalls.remove(call)
                                        }
                                    }
                                }
                            }.awaitAll()
                        }
                    } else {
                        val rawOut = target.fallbackStream
                            ?: channel?.let { Channels.newOutputStream(it) }
                            ?: throw IllegalStateException("No writable output for ${file.name}")
                        var fileReceived = 0L
                        val buf = ByteArray(512 * 1024)
                        BufferedOutputStream(rawOut, 512 * 1024).use { out ->
                            var attempt = 0
                            val maxRetries = 2
                            while (true) {
                                if (incomingCancelled.get() || !isActive) {
                                    throw IllegalStateException("Cancelled")
                                }
                                val reqBuilder = Request.Builder()
                                    .url("$baseUrl/api/download/${file.index}?code=${offer.code}")
                                    .get()
                                if (fileReceived > 0L) {
                                    reqBuilder.header("Range", "bytes=$fileReceived-")
                                }
                                val call = httpClient.newCall(reqBuilder.build())
                                activeIncomingCalls.add(call)
                                try {
                                    call.execute().use { resp ->
                                        if (resp.code == 404) {
                                            throw OfferCancelledException("Sender cancelled or closed the transfer.")
                                        }
                                        if (fileReceived > 0L && resp.code != 206) {
                                            throw IllegalStateException("Peer does not support resume (HTTP ${resp.code})")
                                        }
                                        if (!resp.isSuccessful) {
                                            throw IllegalStateException("HTTP ${resp.code} downloading ${file.name}")
                                        }
                                        val input = resp.body.byteStream()
                                        while (isActive && !incomingCancelled.get()) {
                                            val read = input.read(buf)
                                            if (read == -1) break
                                            out.write(buf, 0, read)
                                            fileReceived += read
                                            reportReceived(read)
                                        }
                                    }
                                    if (incomingCancelled.get() || !isActive) {
                                        throw IllegalStateException("Download cancelled")
                                    }
                                    if (file.sizeBytes > 0L && fileReceived < file.sizeBytes) {
                                        throw java.io.IOException("Incomplete stream ($fileReceived/${file.sizeBytes})")
                                    }
                                    break
                                } catch (ioe: java.io.IOException) {
                                    if (incomingCancelled.get() || !isActive || attempt >= maxRetries || file.sizeBytes <= 0L) {
                                        throw ioe
                                    }
                                    attempt++
                                    out.flush()
                                    kotlinx.coroutines.delay(350L * attempt)
                                } finally {
                                    activeIncomingCalls.remove(call)
                                }
                            }
                            out.flush()
                        }
                    }
                    target.closeStreams()
                    target.finalize()
                    savedUris.add(target.uri)
                    onFileSaved(file.index, target.uri)
                } catch (e: Exception) {
                    target.abort()
                    throw e
                }
            }

            val finalBytes = totalReceived.get()
            val elapsed = (System.currentTimeMillis() - startedAt).coerceAtLeast(1L)
            val avgSpeed = (finalBytes * 1000L) / elapsed
            Result.success(savedUris to avgSpeed)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    private fun writeResponseHeader(
        output: OutputStream,
        status: String,
        contentType: String,
        contentLength: Long,
        extraHeaders: String = "",
        keepAlive: Boolean = true
    ) {
        val header = buildString {
            append("HTTP/1.1 $status\r\n")
            append("Content-Type: $contentType\r\n")
            if (contentLength >= 0) {
                append("Content-Length: $contentLength\r\n")
            }
            append("Access-Control-Allow-Origin: *\r\n")
            append(if (keepAlive && contentLength >= 0) "Connection: keep-alive\r\n" else "Connection: close\r\n")
            if (extraHeaders.isNotEmpty()) append(extraHeaders)
            append("\r\n")
        }
        output.write(header.toByteArray(Charsets.UTF_8))
    }

    private fun readLineCrlf(input: InputStream): String? {
        val baos = ByteArrayOutputStream()
        var prev = -1
        while (true) {
            val b = input.read()
            if (b == -1) {
                return if (baos.size() == 0) null else baos.toString("UTF-8")
            }
            if (b == '\n'.code) {
                val bytes = baos.toByteArray()
                val len = if (prev == '\r'.code && bytes.isNotEmpty()) bytes.size - 1 else bytes.size
                return String(bytes, 0, len, Charsets.UTF_8)
            }
            baos.write(b)
            prev = b
        }
    }

    private fun parseQueryParam(query: String, key: String): String? {
        if (query.isBlank()) return null
        return query.split("&")
            .mapNotNull {
                val eq = it.indexOf('=')
                if (eq > 0) it.substring(0, eq) to it.substring(eq + 1) else null
            }
            .firstOrNull { it.first == key }
            ?.second
            ?.let { try { URLDecoder.decode(it, "UTF-8") } catch (_: Exception) { it } }
    }

    companion object {
        const val DEFAULT_PORT = 8765

        fun parseOfferFromInfoJson(
            json: JSONObject,
            sourceUrl: String,
            mode: ShareMode = ShareMode.NEARBY,
            fallbackSenderName: String = sourceUrl
        ): IncomingTransferOffer? {
            if (!json.optBoolean("active", false)) return null
            val arr = json.optJSONArray("files") ?: return null
            val files = buildList {
                for (i in 0 until arr.length()) {
                    val obj = arr.getJSONObject(i)
                    add(
                        RemoteFileDescriptor(
                            index = obj.optInt("index", i),
                            name = obj.optString("name", "file_$i"),
                            sizeBytes = obj.optLong("sizeBytes", 0L),
                            mimeType = obj.optString("mimeType", "application/octet-stream")
                        )
                    )
                }
            }
            if (files.isEmpty()) return null
            val wdSsid = json.optString("wdSsid").takeIf { it.isNotBlank() }
            val wdPass = json.optString("wdPass").takeIf { it.isNotBlank() }
            return IncomingTransferOffer(
                offerId = UUID.randomUUID().toString(),
                code = json.optString("code", ""),
                senderName = json.optString("senderName", fallbackSenderName),
                senderPlatform = runCatching {
                    DevicePlatform.valueOf(json.optString("senderPlatform", "ANDROID"))
                }.getOrDefault(DevicePlatform.ANDROID),
                files = files,
                totalBytes = json.optLong("totalBytes", files.sumOf { it.sizeBytes }),
                mode = mode,
                sourceUrl = sourceUrl,
                wifiDirectSsid = wdSsid,
                wifiDirectPass = wdPass
            )
        }
    }
}

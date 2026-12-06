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
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.ConnectionPool
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

class LocalPortalServer(
    private val context: Context,
    private val deviceNameProvider: () -> String,
    private val onReceiverAccepted: (code: String, platform: DevicePlatform) -> Unit,
    private val onOutgoingProgress: (transferredBytes: Long, speedBytesPerSec: Long) -> Unit,
    private val onOutgoingCompleted: () -> Unit,
    private val onIncomingOfferDecision: suspend (IncomingTransferOffer) -> Boolean,
    private val onIncomingPeerPushOffer: (IncomingTransferOffer) -> Unit,
    private val onIncomingStreamStarted: (IncomingTransferOffer) -> Unit,
    private val onIncomingStreamProgress: (transferredBytes: Long, totalBytes: Long, speedBytesPerSec: Long) -> Unit,
    private val onIncomingStreamCompleted: (IncomingTransferOffer, List<Uri>, Long) -> Unit,
    private val onIncomingStreamFailed: (String) -> Unit
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var serverSocket: ServerSocket? = null
    private val running = AtomicBoolean(false)

    @Volatile
    var port: Int = DEFAULT_PORT
        private set

    @Volatile
    private var activeCode: String = ""

    @Volatile
    private var offeredFiles: List<SelectedFileItem> = emptyList()

    private val totalServedBytes = AtomicLong(0L)

    private val httpClient = OkHttpClient.Builder()
        .connectionPool(ConnectionPool(6, 2, TimeUnit.MINUTES))
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .writeTimeout(0, TimeUnit.MILLISECONDS)
        .build()

    fun startServer(): Int {
        if (running.get() && serverSocket != null) return port
        val candidates = listOf(DEFAULT_PORT, 8766, 8767, 0)
        for (p in candidates) {
            try {
                val ss = ServerSocket(p)
                serverSocket = ss
                port = ss.localPort
                running.set(true)
                scope.launch { acceptLoop(ss) }
                return port
            } catch (_: Exception) {
            }
        }
        return DEFAULT_PORT
    }

    fun setOfferedFiles(code: String, files: List<SelectedFileItem>) {
        activeCode = code
        offeredFiles = files
        totalServedBytes.set(0L)
    }

    fun clearOfferedFiles() {
        activeCode = ""
        offeredFiles = emptyList()
        totalServedBytes.set(0L)
    }

    fun stopServer() {
        running.set(false)
        try {
            serverSocket?.close()
        } catch (_: Exception) {
        }
        serverSocket = null
    }

    private suspend fun acceptLoop(ss: ServerSocket) = withContext(Dispatchers.IO) {
        while (running.get() && isActive) {
            try {
                val socket = ss.accept()
                scope.launch { handleClient(socket) }
            } catch (_: Exception) {
                if (!running.get()) break
            }
        }
    }

    private suspend fun handleClient(socket: Socket) {
        socket.use { client ->
            runCatching {
                client.tcpNoDelay = true
                client.sendBufferSize = 512 * 1024
                client.receiveBufferSize = 512 * 1024
            }
            client.soTimeout = 30000
            val input = BufferedInputStream(client.getInputStream(), 256 * 1024)
            val output = BufferedOutputStream(client.getOutputStream(), 256 * 1024)

            val requestLine = readLineCrlf(input) ?: return
            val parts = requestLine.split(" ")
            if (parts.size < 2) return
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

            val userAgent = headers["user-agent"]
            val platform = NetworkUtils.detectPlatformFromUserAgent(userAgent)

            when {
                method == "OPTIONS" -> {
                    val extra = "Access-Control-Allow-Methods: GET, POST, HEAD, OPTIONS\r\n" +
                        "Access-Control-Allow-Headers: *\r\n"
                    writeResponseHeader(output, "204 No Content", "text/plain", 0L, extra)
                    output.flush()
                }

                method == "GET" && pathOnly == "/" -> {
                    val html = WebPortalHtml.buildHtml(deviceNameProvider()).toByteArray(Charsets.UTF_8)
                    writeResponseHeader(output, "200 OK", "text/html; charset=utf-8", html.size.toLong())
                    output.write(html)
                    output.flush()
                }

                method == "GET" && pathOnly == "/api/info" -> {
                    val json = buildOfferJson().toByteArray(Charsets.UTF_8)
                    writeResponseHeader(output, "200 OK", "application/json; charset=utf-8", json.size.toLong())
                    output.write(json)
                    output.flush()
                }

                method == "POST" && pathOnly == "/api/accept" -> {
                    val reqCode = parseQueryParam(query, "code") ?: activeCode
                    if (reqCode == activeCode && offeredFiles.isNotEmpty()) {
                        onReceiverAccepted(reqCode, platform)
                        val body = """{"accepted":true}""".toByteArray(Charsets.UTF_8)
                        writeResponseHeader(output, "200 OK", "application/json", body.size.toLong())
                        output.write(body)
                    } else {
                        val body = """{"accepted":false}""".toByteArray(Charsets.UTF_8)
                        writeResponseHeader(output, "404 Not Found", "application/json", body.size.toLong())
                        output.write(body)
                    }
                    output.flush()
                }

                (method == "GET" || method == "HEAD") && pathOnly.startsWith("/api/download/") -> {
                    val indexStr = pathOnly.removePrefix("/api/download/")
                    val index = indexStr.toIntOrNull()
                    val files = offeredFiles
                    if (index == null || index !in files.indices) {
                        val msg = "File not found".toByteArray()
                        writeResponseHeader(output, "404 Not Found", "text/plain", msg.size.toLong())
                        if (method == "GET") output.write(msg)
                        output.flush()
                        return
                    }
                    if (method == "HEAD") {
                        val f = files[index]
                        val extra = "Accept-Ranges: bytes\r\n"
                        writeResponseHeader(output, "200 OK", f.mimeType, f.sizeBytes, extra)
                        output.flush()
                        return
                    }
                    onReceiverAccepted(activeCode, platform)
                    streamFileToSocket(
                        file = files[index],
                        isLastFile = (index == files.lastIndex),
                        rangeHeader = headers["range"],
                        output = output
                    )
                }

                method == "POST" && pathOnly == "/api/upload" -> {
                    handleIncomingUpload(input, output, headers, platform)
                }

                method == "POST" && pathOnly == "/api/offer-notify" -> {
                    handleIncomingOfferNotify(client, input, output, headers)
                }

                else -> {
                    val body = "Not Found".toByteArray()
                    writeResponseHeader(output, "404 Not Found", "text/plain", body.size.toLong())
                    output.write(body)
                    output.flush()
                }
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

    private fun streamFileToSocket(
        file: SelectedFileItem,
        isLastFile: Boolean,
        rangeHeader: String?,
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
        writeResponseHeader(output, status, file.mimeType, contentLength, extraHeaders)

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
            val buffer = ByteArray(256 * 1024)
            var remaining = if (contentLength > 0) contentLength else Long.MAX_VALUE
            var lastTickTime = System.currentTimeMillis()
            var bytesSinceTick = 0L

            while (remaining > 0) {
                val maxRead = minOf(buffer.size.toLong(), remaining).toInt()
                val read = input.read(buffer, 0, maxRead)
                if (read == -1) break
                output.write(buffer, 0, read)
                if (contentLength > 0) remaining -= read

                if (!isProbeRange) {
                    val totalNow = totalServedBytes.addAndGet(read.toLong())
                    bytesSinceTick += read
                    val now = System.currentTimeMillis()
                    val dt = now - lastTickTime
                    if (dt >= 250L) {
                        val speed = (bytesSinceTick * 1000L) / dt.coerceAtLeast(1L)
                        onOutgoingProgress(totalNow, speed)
                        lastTickTime = now
                        bytesSinceTick = 0L
                    }
                }
            }
            output.flush()
            if (!isProbeRange) {
                val finalTotal = totalServedBytes.get()
                onOutgoingProgress(finalTotal, 0L)
                val grandTotal = offeredFiles.sumOf { it.sizeBytes }
                if ((grandTotal > 0 && finalTotal >= grandTotal) || (totalSize <= 0 && isLastFile)) {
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
                val offer = IncomingTransferOffer(
                    offerId = UUID.randomUUID().toString(),
                    code = code,
                    senderName = senderName,
                    senderPlatform = DevicePlatform.ANDROID,
                    files = files,
                    totalBytes = json.optLong("totalBytes", files.sumOf { it.sizeBytes }),
                    mode = ShareMode.NEARBY,
                    sourceUrl = "http://$peerIp:$peerPort"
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
        files: List<SelectedFileItem>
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
        kotlinx.coroutines.coroutineScope {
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
                            val body = resp.body?.string() ?: return@use
                            val json = JSONObject(body)
                            if (json.optBoolean("active", false) && json.optString("code") == code) {
                                val arr = json.optJSONArray("files") ?: return@use
                                val files = buildList {
                                    for (idx in 0 until arr.length()) {
                                        val obj = arr.getJSONObject(idx)
                                        add(
                                            RemoteFileDescriptor(
                                                index = obj.optInt("index", idx),
                                                name = obj.optString("name", "file_$idx"),
                                                sizeBytes = obj.optLong("sizeBytes", 0L),
                                                mimeType = obj.optString("mimeType", "application/octet-stream")
                                            )
                                        )
                                    }
                                }
                                found.compareAndSet(
                                    null,
                                    IncomingTransferOffer(
                                        offerId = UUID.randomUUID().toString(),
                                        code = code,
                                        senderName = json.optString("senderName", host),
                                        senderPlatform = DevicePlatform.ANDROID,
                                        files = files,
                                        totalBytes = json.optLong("totalBytes", files.sumOf { it.sizeBytes }),
                                        mode = ShareMode.NEARBY,
                                        sourceUrl = "http://$host:$DEFAULT_PORT"
                                    )
                                )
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
                if (!json.optBoolean("active", false)) return@withContext null
                val arr = json.optJSONArray("files") ?: return@withContext null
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
                IncomingTransferOffer(
                    offerId = UUID.randomUUID().toString(),
                    code = json.optString("code", ""),
                    senderName = json.optString("senderName", cleanBase),
                    senderPlatform = DevicePlatform.ANDROID,
                    files = files,
                    totalBytes = json.optLong("totalBytes", files.sumOf { it.sizeBytes }),
                    mode = mode,
                    sourceUrl = cleanBase
                )
            }
        } catch (_: Exception) {
            null
        }
    }

    suspend fun downloadOfferFromHttpPeer(
        offer: IncomingTransferOffer,
        onProgress: (transferred: Long, speed: Long) -> Unit
    ): Result<Pair<List<Uri>, Long>> = withContext(Dispatchers.IO) {
        val baseUrl = offer.sourceUrl ?: return@withContext Result.failure(IllegalStateException("Missing peer URL"))
        try {
            val acceptReq = Request.Builder()
                .url("$baseUrl/api/accept?code=${offer.code}")
                .post(ByteArray(0).toRequestBody(null))
                .build()
            runCatching { httpClient.newCall(acceptReq).execute().close() }

            val savedUris = mutableListOf<Uri>()
            var totalReceived = 0L
            val startedAt = System.currentTimeMillis()
            var lastTick = startedAt
            var bytesSinceTick = 0L
            val buf = ByteArray(256 * 1024)

            for (file in offer.files) {
                val target = FileStorageHelper.openDownloadTarget(context, file.name, file.mimeType)
                var fileReceived = 0L
                try {
                    BufferedOutputStream(target.outputStream, 512 * 1024).use { out ->
                        var attempt = 0
                        val maxRetries = 3
                        while (true) {
                            try {
                                val reqBuilder = Request.Builder()
                                    .url("$baseUrl/api/download/${file.index}?code=${offer.code}")
                                    .get()
                                if (fileReceived > 0L) {
                                    reqBuilder.header("Range", "bytes=$fileReceived-")
                                }
                                httpClient.newCall(reqBuilder.build()).execute().use { resp ->
                                    if (fileReceived > 0L && resp.code != 206) {
                                        throw IllegalStateException("Peer does not support resume (HTTP ${resp.code})")
                                    }
                                    if (!resp.isSuccessful) {
                                        throw IllegalStateException("HTTP ${resp.code} downloading ${file.name}")
                                    }
                                    val input = resp.body.byteStream()
                                    while (isActive) {
                                        val read = input.read(buf)
                                        if (read == -1) break
                                        out.write(buf, 0, read)
                                        fileReceived += read
                                        totalReceived += read
                                        bytesSinceTick += read
                                        val now = System.currentTimeMillis()
                                        val dt = now - lastTick
                                        if (dt >= 250L) {
                                            val speed = (bytesSinceTick * 1000L) / dt.coerceAtLeast(1L)
                                            onProgress(totalReceived, speed)
                                            lastTick = now
                                            bytesSinceTick = 0L
                                        }
                                    }
                                }
                                if (!isActive) {
                                    throw IllegalStateException("Download cancelled")
                                }
                                if (file.sizeBytes > 0L && fileReceived < file.sizeBytes) {
                                    throw java.io.IOException("Incomplete stream ($fileReceived/${file.sizeBytes})")
                                }
                                break
                            } catch (ioe: java.io.IOException) {
                                if (!isActive || attempt >= maxRetries || file.sizeBytes <= 0L) {
                                    throw ioe
                                }
                                attempt++
                                out.flush()
                                kotlinx.coroutines.delay(600L * attempt)
                            }
                        }
                        out.flush()
                    }
                    target.finalize()
                    savedUris.add(target.uri)
                } catch (e: Exception) {
                    target.abort()
                    throw e
                }
            }

            val elapsed = (System.currentTimeMillis() - startedAt).coerceAtLeast(1L)
            val avgSpeed = (totalReceived * 1000L) / elapsed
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
        extraHeaders: String = ""
    ) {
        val header = buildString {
            append("HTTP/1.1 $status\r\n")
            append("Content-Type: $contentType\r\n")
            if (contentLength >= 0) {
                append("Content-Length: $contentLength\r\n")
            }
            append("Access-Control-Allow-Origin: *\r\n")
            append("Connection: close\r\n")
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
    }
}

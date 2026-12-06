package com.example.sendanywhere.network

import android.content.Context
import android.net.Uri
import com.example.sendanywhere.model.DevicePlatform
import com.example.sendanywhere.model.IncomingTransferOffer
import com.example.sendanywhere.model.RelayTransportMode
import com.example.sendanywhere.model.RemoteFileDescriptor
import com.example.sendanywhere.model.SelectedFileItem
import com.example.sendanywhere.model.ShareMode
import com.example.sendanywhere.utils.FileStorageHelper
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedOutputStream
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class ZeroWaitRelayClient(
    private val context: Context,
    private val scope: CoroutineScope
) {
    private val client = OkHttpClient.Builder()
        .connectTimeout(25, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .pingInterval(20, TimeUnit.SECONDS)
        .build()

    private var activeWebSocket: WebSocket? = null
    private var activeJob: Job? = null
    private val cancelled = AtomicBoolean(false)
    private val completedSuccessfully = AtomicBoolean(false)

    private sealed interface WsFrame {
        data class Text(val value: String) : WsFrame
        data class Binary(val bytes: ByteString) : WsFrame
        data class Failure(val error: String) : WsFrame
        data object Closed : WsFrame
    }

    private var receiverFrameChannel: Channel<WsFrame>? = null

    private data class LoopbackOffer(
        val code: String,
        val senderName: String,
        val files: List<SelectedFileItem>,
        val onAccepted: () -> Unit,
        val onProgress: (Long, Long) -> Unit,
        val onCompleted: () -> Unit
    )

    @Volatile
    private var loopbackOffer: LoopbackOffer? = null

    fun hasLoopbackOfferFor(code: String): Boolean = loopbackOffer?.code == code

    suspend fun testRelayConnection(relayUrl: String): Result<Long> = withContext(Dispatchers.IO) {
        val normalized = NetworkUtils.normalizeRelayWsUrl(relayUrl)
        if (normalized.isBlank()) {
            return@withContext Result.failure(IllegalArgumentException("Enter your wss:// relay URL first."))
        }
        val startedAt = System.currentTimeMillis()
        val deferred = CompletableDeferred<Result<Long>>()
        val req = runCatching { Request.Builder().url(normalized).build() }
            .getOrElse { return@withContext Result.failure(IllegalArgumentException("Invalid relay URL format.")) }

        val ws = client.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                val latency = (System.currentTimeMillis() - startedAt).coerceAtLeast(1L)
                webSocket.send(JSONObject().apply { put("type", "PING") }.toString())
                if (!deferred.isCompleted) {
                    deferred.complete(Result.success(latency))
                }
                webSocket.close(1000, "Health check complete")
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (!deferred.isCompleted) {
                    deferred.complete(
                        Result.failure(
                            IllegalStateException(t.message ?: "Could not connect to relay.")
                        )
                    )
                }
            }
        })

        val timeoutJob = scope.launch {
            delay(25000L)
            if (!deferred.isCompleted) {
                ws.close(1000, "Timeout")
                deferred.complete(Result.failure(IllegalStateException("Relay timed out after 25s.")))
            }
        }
        val result = deferred.await()
        timeoutJob.cancel()
        result
    }

    fun prewarmRelay(relayUrl: String) {
        val normalized = NetworkUtils.normalizeRelayWsUrl(relayUrl)
        if (normalized.isBlank()) return
        val httpUrl = when {
            normalized.startsWith("wss://") -> "https://" + normalized.removePrefix("wss://") + "/health"
            normalized.startsWith("ws://") -> "http://" + normalized.removePrefix("ws://") + "/health"
            else -> return
        }
        scope.launch(Dispatchers.IO) {
            runCatching {
                val req = Request.Builder().url(httpUrl).get().build()
                client.newCall(req).execute().close()
            }
        }
    }

    @Volatile
    private var lastOfferPayload: JSONObject? = null
    private val streamingStarted = AtomicBoolean(false)

    fun startSenderSession(
        relayUrl: String,
        code: String,
        senderName: String,
        files: List<SelectedFileItem>,
        directUrls: List<String> = emptyList(),
        onTransportModeResolved: (RelayTransportMode) -> Unit,
        onRelayConnected: () -> Unit = {},
        onReceiverAccepted: (DevicePlatform) -> Unit,
        onProgress: (transferred: Long, speed: Long) -> Unit,
        onCompleted: () -> Unit,
        onError: (String) -> Unit
    ) {
        cancelActive()
        cancelled.set(false)
        completedSuccessfully.set(false)
        streamingStarted.set(false)

        loopbackOffer = LoopbackOffer(
            code = code,
            senderName = senderName,
            files = files,
            onAccepted = { onReceiverAccepted(DevicePlatform.ANDROID) },
            onProgress = onProgress,
            onCompleted = onCompleted
        )

        val normalizedUrl = NetworkUtils.normalizeRelayWsUrl(relayUrl)
        if (normalizedUrl.isBlank()) {
            onTransportModeResolved(RelayTransportMode.ON_DEVICE_LOOPBACK)
            return
        }

        val req = runCatching { Request.Builder().url(normalizedUrl).build() }
            .getOrElse {
                onError("Invalid relay URL: $relayUrl")
                return
            }

        val offerJson = JSONObject().apply {
            put("type", "OFFER")
            put("code", code)
            put("senderName", senderName)
            put("senderPlatform", DevicePlatform.ANDROID.name)
            put("totalBytes", files.sumOf { it.sizeBytes })
            put("directUrls", JSONArray(directUrls))
            put("files", JSONArray().apply {
                files.forEachIndexed { idx, f ->
                    put(JSONObject().apply {
                        put("index", idx)
                        put("name", f.name)
                        put("sizeBytes", f.sizeBytes)
                        put("mimeType", f.mimeType)
                    })
                }
            })
        }
        lastOfferPayload = offerJson

        connectSenderWebSocket(
            req = req,
            offerJson = offerJson,
            code = code,
            files = files,
            attempt = 0,
            onTransportModeResolved = onTransportModeResolved,
            onRelayConnected = onRelayConnected,
            onReceiverAccepted = onReceiverAccepted,
            onProgress = onProgress,
            onCompleted = onCompleted,
            onError = onError
        )
    }

    private fun connectSenderWebSocket(
        req: Request,
        offerJson: JSONObject,
        code: String,
        files: List<SelectedFileItem>,
        attempt: Int,
        onTransportModeResolved: (RelayTransportMode) -> Unit,
        onRelayConnected: () -> Unit,
        onReceiverAccepted: (DevicePlatform) -> Unit,
        onProgress: (Long, Long) -> Unit,
        onCompleted: () -> Unit,
        onError: (String) -> Unit
    ) {
        if (cancelled.get() || completedSuccessfully.get()) return
        var reconnectCount = attempt
        activeWebSocket = client.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                reconnectCount = 0
                onTransportModeResolved(RelayTransportMode.CLOUD_P2P_RELAY)
                webSocket.send((lastOfferPayload ?: offerJson).toString())
                onRelayConnected()
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                val msg = runCatching { JSONObject(text) }.getOrNull() ?: return
                when (msg.optString("type")) {
                    "ACCEPT" -> {
                        streamingStarted.set(true)
                        val plat = runCatching {
                            DevicePlatform.valueOf(msg.optString("receiverPlatform", "WEB_BROWSER"))
                        }.getOrDefault(DevicePlatform.WEB_BROWSER)
                        onReceiverAccepted(plat)
                        activeJob = scope.launch(Dispatchers.IO) {
                            streamFilesOverWebSocket(webSocket, code, files, onProgress, onCompleted, onError)
                        }
                    }
                    "DECLINE" -> {
                        onError("Receiver declined the incoming transfer.")
                        cancelActive()
                    }
                    "ERROR" -> {
                        onError(msg.optString("message", "Relay returned an error."))
                    }
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (cancelled.get() || completedSuccessfully.get()) return
                if (!streamingStarted.get() && reconnectCount < 4) {
                    val nextAttempt = reconnectCount + 1
                    scope.launch {
                        delay(1500L * nextAttempt)
                        connectSenderWebSocket(
                            req = req,
                            offerJson = offerJson,
                            code = code,
                            files = files,
                            attempt = nextAttempt,
                            onTransportModeResolved = onTransportModeResolved,
                            onRelayConnected = onRelayConnected,
                            onReceiverAccepted = onReceiverAccepted,
                            onProgress = onProgress,
                            onCompleted = onCompleted,
                            onError = onError
                        )
                    }
                } else {
                    onError("Global relay unreachable (${t.message ?: "connection failed"}). Same Wi-Fi/Hotspot transfer still works.")
                }
            }

            override fun onClosed(webSocket: WebSocket, codeInt: Int, reason: String) {
                if (cancelled.get() || completedSuccessfully.get() || codeInt == 1000) return
                if (!streamingStarted.get() && reconnectCount < 4) {
                    val nextAttempt = reconnectCount + 1
                    scope.launch {
                        delay(1500L * nextAttempt)
                        connectSenderWebSocket(
                            req = req,
                            offerJson = offerJson,
                            code = code,
                            files = files,
                            attempt = nextAttempt,
                            onTransportModeResolved = onTransportModeResolved,
                            onRelayConnected = onRelayConnected,
                            onReceiverAccepted = onReceiverAccepted,
                            onProgress = onProgress,
                            onCompleted = onCompleted,
                            onError = onError
                        )
                    }
                } else {
                    onError("Global relay disconnected (${reason.ifBlank { "code $codeInt" }}).")
                }
            }
        })
    }

    fun updateDirectUrls(code: String, directUrls: List<String>) {
        val current = lastOfferPayload ?: return
        if (current.optString("code") != code) return
        val updated = JSONObject(current.toString()).apply {
            put("directUrls", JSONArray(directUrls))
        }
        lastOfferPayload = updated
        activeWebSocket?.send(updated.toString())
    }

    private suspend fun streamFilesOverWebSocket(
        ws: WebSocket,
        code: String,
        files: List<SelectedFileItem>,
        onProgress: (Long, Long) -> Unit,
        onCompleted: () -> Unit,
        onError: (String) -> Unit
    ) {
        try {
            var totalSent = 0L
            var lastTick = System.currentTimeMillis()
            var bytesSinceTick = 0L
            val buf = ByteArray(256 * 1024)

            for ((idx, file) in files.withIndex()) {
                if (cancelled.get()) return
                ws.send(JSONObject().apply {
                    put("type", "FILE_START")
                    put("code", code)
                    put("index", idx)
                    put("name", file.name)
                    put("sizeBytes", file.sizeBytes)
                    put("mimeType", file.mimeType)
                }.toString())

                val stream = context.contentResolver.openInputStream(file.uri)
                    ?: throw IllegalStateException("Unable to read ${file.name}")

                stream.use { input ->
                    while (!cancelled.get()) {
                        val read = input.read(buf)
                        if (read == -1) break
                        while (ws.queueSize() > 8L * 1024L * 1024L && !cancelled.get()) {
                            delay(4L)
                        }
                        if (cancelled.get()) return
                        ws.send(buf.toByteString(0, read))
                        totalSent += read
                        bytesSinceTick += read

                        val now = System.currentTimeMillis()
                        val dt = now - lastTick
                        if (dt >= 250L) {
                            val speed = (bytesSinceTick * 1000L) / dt.coerceAtLeast(1L)
                            onProgress(totalSent, speed)
                            lastTick = now
                            bytesSinceTick = 0L
                        }
                    }
                }

                ws.send(JSONObject().apply {
                    put("type", "FILE_END")
                    put("code", code)
                    put("index", idx)
                }.toString())
            }

            ws.send(JSONObject().apply {
                put("type", "TRANSFER_DONE")
                put("code", code)
            }.toString())
            completedSuccessfully.set(true)
            onProgress(totalSent, 0L)
            onCompleted()
        } catch (e: Exception) {
            if (!cancelled.get()) {
                onError(e.message ?: "Stream error")
            }
        }
    }

    suspend fun lookupOfferByCode(
        relayUrl: String,
        code: String
    ): Result<Pair<IncomingTransferOffer, RelayTransportMode>> = withContext(Dispatchers.IO) {
        val local = loopbackOffer
        if (local != null && local.code == code) {
            val offer = IncomingTransferOffer(
                offerId = UUID.randomUUID().toString(),
                code = code,
                senderName = local.senderName,
                senderPlatform = DevicePlatform.ANDROID,
                files = local.files.mapIndexed { idx, f ->
                    RemoteFileDescriptor(idx, f.name, f.sizeBytes, f.mimeType)
                },
                totalBytes = local.files.sumOf { it.sizeBytes },
                mode = ShareMode.ANYWHERE
            )
            return@withContext Result.success(offer to RelayTransportMode.ON_DEVICE_LOOPBACK)
        }

        val normalizedUrl = NetworkUtils.normalizeRelayWsUrl(relayUrl)
        if (normalizedUrl.isBlank()) {
            return@withContext Result.failure(
                IllegalStateException(
                    "Key $code was not found on nearby Wi-Fi. To receive across 4G/5G or different cities, paste the sender's share link or add your wss:// relay in Settings."
                )
            )
        }

        val frameChannel = Channel<WsFrame>(capacity = 256)
        receiverFrameChannel = frameChannel
        val deferred = CompletableDeferred<Result<Pair<IncomingTransferOffer, RelayTransportMode>>>()
        val req = runCatching { Request.Builder().url(normalizedUrl).build() }
            .getOrElse {
                return@withContext Result.failure(IllegalArgumentException("Invalid relay URL: $relayUrl"))
            }

        val ws = client.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                webSocket.send(JSONObject().apply {
                    put("type", "JOIN")
                    put("code", code)
                }.toString())
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (!deferred.isCompleted) {
                    val msg = runCatching { JSONObject(text) }.getOrNull() ?: return
                    if (msg.optString("type") == "OFFER") {
                        val arr = msg.optJSONArray("files") ?: JSONArray()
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
                        val directArr = msg.optJSONArray("directUrls")
                        val directUrls = buildList {
                            if (directArr != null) {
                                for (i in 0 until directArr.length()) {
                                    val u = directArr.optString(i, "").trim()
                                    if (u.isNotBlank()) add(u)
                                }
                            }
                        }
                        val offer = IncomingTransferOffer(
                            offerId = UUID.randomUUID().toString(),
                            code = code,
                            senderName = msg.optString("senderName", "Remote Sender"),
                            senderPlatform = runCatching {
                                DevicePlatform.valueOf(msg.optString("senderPlatform", "UNKNOWN"))
                            }.getOrDefault(DevicePlatform.UNKNOWN),
                            files = files,
                            totalBytes = msg.optLong("totalBytes", files.sumOf { it.sizeBytes }),
                            mode = ShareMode.ANYWHERE,
                            directUrls = directUrls
                        )
                        activeWebSocket = webSocket
                        deferred.complete(Result.success(offer to RelayTransportMode.CLOUD_P2P_RELAY))
                    } else if (msg.optString("type") == "ERROR") {
                        deferred.complete(Result.failure(IllegalStateException(msg.optString("message", "Code not found"))))
                        webSocket.close(1000, "Error")
                    }
                } else {
                    frameChannel.trySend(WsFrame.Text(text))
                }
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                frameChannel.trySend(WsFrame.Binary(bytes))
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                val err = t.message ?: "Relay connection failed"
                if (!deferred.isCompleted) {
                    deferred.complete(Result.failure(IllegalStateException(err)))
                } else {
                    frameChannel.trySend(WsFrame.Failure(err))
                }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                frameChannel.trySend(WsFrame.Closed)
            }
        })

        val timeoutJob = scope.launch {
            delay(25000L)
            if (!deferred.isCompleted) {
                ws.close(1000, "Timeout")
                deferred.complete(Result.failure(IllegalStateException("No sender found for key $code (timed out).")))
            }
        }
        val result = deferred.await()
        timeoutJob.cancel()
        result
    }

    suspend fun acceptAndStreamDownload(
        offer: IncomingTransferOffer,
        transportMode: RelayTransportMode,
        onProgress: (transferred: Long, speed: Long) -> Unit
    ): Result<Pair<List<Uri>, Long>> = withContext(Dispatchers.IO) {
        cancelled.set(false)
        if (transportMode == RelayTransportMode.ON_DEVICE_LOOPBACK) {
            val local = loopbackOffer
                ?: return@withContext Result.failure(IllegalStateException("Local offer expired"))
            return@withContext runLoopbackStream(local, onProgress)
        }

        val ws = activeWebSocket ?: return@withContext Result.failure(IllegalStateException("Relay socket closed"))
        val channel = receiverFrameChannel ?: return@withContext Result.failure(IllegalStateException("No receiver channel"))

        val savedUris = mutableListOf<Uri>()
        var currentTarget: FileStorageHelper.DownloadTarget? = null
        var currentBufferedOut: BufferedOutputStream? = null
        var receivedTotal = 0L
        val startedAt = System.currentTimeMillis()
        var lastTick = startedAt
        var bytesSinceTick = 0L

        return@withContext try {
            ws.send(JSONObject().apply {
                put("type", "ACCEPT")
                put("code", offer.code)
                put("receiverPlatform", DevicePlatform.ANDROID.name)
            }.toString())

            loop@ while (isActive && !cancelled.get()) {
                when (val frame = channel.receive()) {
                    is WsFrame.Text -> {
                        val json = runCatching { JSONObject(frame.value) }.getOrNull() ?: continue@loop
                        when (json.optString("type")) {
                            "FILE_START" -> {
                                runCatching { currentBufferedOut?.close() }
                                val name = json.optString("name", "received_file")
                                val mime = json.optString("mimeType", "application/octet-stream")
                                val target = FileStorageHelper.openDownloadTarget(context, name, mime)
                                currentTarget = target
                                currentBufferedOut = BufferedOutputStream(target.outputStream, 512 * 1024)
                            }
                            "FILE_END" -> {
                                currentBufferedOut?.flush()
                                currentBufferedOut?.close()
                                currentBufferedOut = null
                                currentTarget?.let { target ->
                                    target.finalize()
                                    savedUris.add(target.uri)
                                }
                                currentTarget = null
                            }
                            "TRANSFER_DONE" -> break@loop
                            "ERROR" -> throw IllegalStateException(json.optString("message", "Relay error"))
                        }
                    }
                    is WsFrame.Binary -> {
                        val out = currentBufferedOut
                        if (out != null) {
                            frame.bytes.write(out)
                            val chunkLen = frame.bytes.size
                            receivedTotal += chunkLen
                            bytesSinceTick += chunkLen
                            val now = System.currentTimeMillis()
                            val dt = now - lastTick
                            if (dt >= 200L) {
                                val speed = (bytesSinceTick * 1000L) / dt.coerceAtLeast(1L)
                                onProgress(receivedTotal, speed)
                                lastTick = now
                                bytesSinceTick = 0L
                            }
                        }
                    }
                    is WsFrame.Failure -> throw IllegalStateException(frame.error)
                    WsFrame.Closed -> break@loop
                }
            }

            if (cancelled.get()) {
                runCatching { currentBufferedOut?.close() }
                currentTarget?.abort()
                Result.failure(IllegalStateException("Cancelled"))
            } else {
                val elapsed = (System.currentTimeMillis() - startedAt).coerceAtLeast(1L)
                val avgSpeed = (receivedTotal * 1000L) / elapsed
                onProgress(receivedTotal, avgSpeed)
                Result.success(savedUris to avgSpeed)
            }
        } catch (e: Exception) {
            runCatching { currentBufferedOut?.close() }
            currentTarget?.abort()
            Result.failure(e)
        }
    }

    private suspend fun runLoopbackStream(
        local: LoopbackOffer,
        onProgress: (Long, Long) -> Unit
    ): Result<Pair<List<Uri>, Long>> = withContext(Dispatchers.IO) {
        try {
            local.onAccepted()
            val savedUris = mutableListOf<Uri>()
            val buf = ByteArray(256 * 1024)
            var totalBytes = 0L
            val startedAt = System.currentTimeMillis()
            var lastTick = startedAt
            var bytesSinceTick = 0L

            for (file in local.files) {
                if (cancelled.get()) {
                    return@withContext Result.failure(IllegalStateException("Cancelled"))
                }
                val target = FileStorageHelper.openDownloadTarget(context, file.name, file.mimeType)
                try {
                    val input = context.contentResolver.openInputStream(file.uri)
                        ?: throw IllegalStateException("Cannot read ${file.name}")
                    input.use { src ->
                        BufferedOutputStream(target.outputStream, 512 * 1024).use { dst ->
                            while (isActive && !cancelled.get()) {
                                val read = src.read(buf)
                                if (read == -1) break
                                dst.write(buf, 0, read)
                                totalBytes += read
                                bytesSinceTick += read
                                val now = System.currentTimeMillis()
                                val dt = now - lastTick
                                if (dt >= 200L) {
                                    val speed = (bytesSinceTick * 1000L) / dt.coerceAtLeast(1L)
                                    onProgress(totalBytes, speed)
                                    local.onProgress(totalBytes, speed)
                                    lastTick = now
                                    bytesSinceTick = 0L
                                }
                            }
                            dst.flush()
                        }
                    }
                    if (cancelled.get()) {
                        target.abort()
                        return@withContext Result.failure(IllegalStateException("Cancelled"))
                    }
                    target.finalize()
                    savedUris.add(target.uri)
                } catch (e: Exception) {
                    target.abort()
                    throw e
                }
            }

            val elapsed = (System.currentTimeMillis() - startedAt).coerceAtLeast(1L)
            val avgSpeed = (totalBytes * 1000L) / elapsed
            onProgress(totalBytes, avgSpeed)
            local.onProgress(totalBytes, avgSpeed)
            local.onCompleted()
            Result.success(savedUris to avgSpeed)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    fun declineOffer(code: String) {
        if (loopbackOffer?.code == code) {
            loopbackOffer = null
        }
        activeWebSocket?.send(JSONObject().apply {
            put("type", "DECLINE")
            put("code", code)
        }.toString())
        cancelActive()
    }

    fun cancelActive() {
        cancelled.set(true)
        activeJob?.cancel()
        activeJob = null
        receiverFrameChannel?.close()
        receiverFrameChannel = null
        try {
            activeWebSocket?.close(1000, "Cancelled")
        } catch (_: Exception) {
        }
        activeWebSocket = null
    }
}

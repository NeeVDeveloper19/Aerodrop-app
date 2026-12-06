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
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.BufferedSink
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedOutputStream
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.channels.Channels
import java.util.Collections
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume

data class RelayProbeResult(
    val wsUrl: String,
    val latencyMs: Long,
    val supportsPipe: Boolean,
    val supportsCache: Boolean = false
)

class ZeroWaitRelayClient(
    private val context: Context,
    private val scope: CoroutineScope
) {
    private val client = OkHttpClient.Builder()
        .dispatcher(Dispatcher().apply {
            maxRequests = 40
            maxRequestsPerHost = 16
        })
        .connectionPool(ConnectionPool(16, 2, TimeUnit.MINUTES))
        .connectTimeout(25, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .writeTimeout(0, TimeUnit.MILLISECONDS)
        .pingInterval(20, TimeUnit.SECONDS)
        .build()

    private val pipeClient = client.newBuilder()
        .protocols(listOf(Protocol.HTTP_1_1))
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .retryOnConnectionFailure(false)
        .build()

    private val pipeSupportCache = ConcurrentHashMap<String, Boolean>()
    private val cacheSupportCache = ConcurrentHashMap<String, Boolean>()
    private val activePipeCalls = Collections.synchronizedSet(mutableSetOf<Call>())

    @Volatile
    var onOfferRevoked: ((String) -> Unit)? = null

    @Volatile
    var onDirectUrlsAvailable: ((List<String>) -> Unit)? = null

    @Volatile
    private var activeRelayWsUrl: String = ""

    @Volatile
    private var activeSessionCode: String = ""

    @Volatile
    private var activeRoleIsSender: Boolean = false

    private val receiverStreamingStarted = AtomicBoolean(false)
    private val isParallelMode = AtomicBoolean(false)

    private var activeWebSocket: WebSocket? = null
    private var activeJob: Job? = null
    private var preStageJob: Job? = null
    private val preStagedFileIndices = Collections.synchronizedSet(mutableSetOf<Int>())
    private val preStagedBytesTotal = AtomicLong(0L)
    @Volatile
    private var isDraftPreStageSession: Boolean = false
    @Volatile
    private var preStageProgressCallback: ((Long, Long) -> Unit)? = null
    private val cancelled = AtomicBoolean(false)
    private val completedSuccessfully = AtomicBoolean(false)

    private data class SenderSessionConfig(
        val req: Request,
        val offerJson: JSONObject,
        val code: String,
        val files: List<SelectedFileItem>,
        val onTransportModeResolved: (RelayTransportMode) -> Unit,
        val onRelayConnected: () -> Unit,
        val onReceiverAccepted: (DevicePlatform) -> Unit,
        val onProgress: (Long, Long) -> Unit,
        val onCompleted: () -> Unit,
        val onError: (String) -> Unit
    )

    @Volatile
    private var lastSenderConfig: SenderSessionConfig? = null

    private val parallelSentBytes = AtomicLong(0L)
    private val parallelTickLock = Any()
    @Volatile
    private var parallelLastTickMs: Long = 0L
    private var parallelBytesSinceTick: Long = 0L
    private var parallelSmoothedSpeed: Long = 0L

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

    private fun wsToHttpBase(wsUrl: String): String? {
        val normalized = NetworkUtils.normalizeRelayWsUrl(wsUrl)
        return when {
            normalized.startsWith("wss://") -> "https://" + normalized.removePrefix("wss://")
            normalized.startsWith("ws://") -> "http://" + normalized.removePrefix("ws://")
            else -> null
        }
    }

    suspend fun selectFastestRelay(
        candidateWsUrls: List<String>,
        probeTimeoutMs: Long = 3500L
    ): RelayProbeResult? = withContext(Dispatchers.IO) {
        val cleanList = candidateWsUrls.map { NetworkUtils.normalizeRelayWsUrl(it) }
            .filter { it.isNotBlank() }
            .distinct()
        if (cleanList.isEmpty()) return@withContext null

        val probeClient = client.newBuilder()
            .connectTimeout(probeTimeoutMs, TimeUnit.MILLISECONDS)
            .readTimeout(probeTimeoutMs, TimeUnit.MILLISECONDS)
            .build()

        val results = coroutineScope {
            cleanList.map { wsUrl ->
                async(Dispatchers.IO) {
                    val httpBase = wsToHttpBase(wsUrl) ?: return@async null
                    val startMs = System.currentTimeMillis()
                    runCatching {
                        val req = Request.Builder().url("$httpBase/health").get().build()
                        probeClient.newCall(req).execute().use { resp ->
                            if (!resp.isSuccessful) return@use null
                            val elapsed = (System.currentTimeMillis() - startMs).coerceAtLeast(1L)
                            val json = runCatching { JSONObject(resp.body.string()) }.getOrNull()
                            val supportsPipe = json?.optBoolean("pipe", false) == true
                            val supportsCache = json?.optBoolean("cache", false) == true
                            pipeSupportCache[httpBase] = supportsPipe
                            cacheSupportCache[httpBase] = supportsCache
                            RelayProbeResult(
                                wsUrl = wsUrl,
                                latencyMs = elapsed,
                                supportsPipe = supportsPipe,
                                supportsCache = supportsCache
                            )
                        }
                    }.getOrNull()
                }
            }.awaitAll().filterNotNull()
        }

        // Prefer pipe-capable relays, then lowest measured latency
        results.minWithOrNull(compareByDescending<RelayProbeResult> { it.supportsPipe }.thenBy { it.latencyMs })
    }

    fun prewarmRelays(candidateWsUrls: List<String>, onBestSelected: (RelayProbeResult) -> Unit = {}) {
        if (candidateWsUrls.isEmpty()) return
        scope.launch(Dispatchers.IO) {
            val best = selectFastestRelay(candidateWsUrls, probeTimeoutMs = 15000L)
            if (best != null) {
                val httpBase = wsToHttpBase(best.wsUrl)
                if (httpBase != null) {
                    runCatching {
                        val req = Request.Builder().url("$httpBase/health").get().build()
                        pipeClient.newCall(req).execute().close()
                    }
                }
                onBestSelected(best)
            }
        }
    }

    fun prewarmRelay(relayUrl: String) {
        prewarmRelays(listOf(relayUrl))
    }

    private suspend fun supportsRawHttpPipe(relayHttpBase: String): Boolean = withContext(Dispatchers.IO) {
        if (pipeSupportCache[relayHttpBase] == true) return@withContext true
        runCatching {
            val probe = client.newBuilder()
                .connectTimeout(6000, TimeUnit.MILLISECONDS)
                .readTimeout(6000, TimeUnit.MILLISECONDS)
                .build()
            val req = Request.Builder().url("$relayHttpBase/health").get().build()
            probe.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use false
                val json = JSONObject(resp.body.string())
                val supported = json.optBoolean("pipe", false)
                val cacheSupported = json.optBoolean("cache", false)
                pipeSupportCache[relayHttpBase] = supported
                cacheSupportCache[relayHttpBase] = cacheSupported
                supported
            }
        }.getOrDefault(false)
    }

    @Volatile
    private var lastOfferPayload: JSONObject? = null
    private val streamingStarted = AtomicBoolean(false)

    fun isDraftActiveFor(code: String): Boolean =
        isDraftPreStageSession && activeRoleIsSender && activeSessionCode == code && !cancelled.get()

    fun startDraftPreStage(
        relayUrl: String,
        code: String,
        senderName: String,
        files: List<SelectedFileItem>,
        directUrls: List<String> = emptyList(),
        onPreStageProgress: (uploadedBytes: Long, targetBytes: Long) -> Unit = { _, _ -> }
    ) {
        val normalizedUrl = NetworkUtils.normalizeRelayWsUrl(relayUrl)
        if (normalizedUrl.isBlank() || files.isEmpty()) return

        if (isDraftPreStageSession && activeSessionCode == code && !cancelled.get()) {
            updateDraftPreStageFiles(code, senderName, files, directUrls, onPreStageProgress)
            return
        }

        cancelActive(notifyPeer = true)
        cancelled.set(false)
        completedSuccessfully.set(false)
        streamingStarted.set(false)
        isParallelMode.set(false)
        isDraftPreStageSession = true
        activeSessionCode = code
        activeRoleIsSender = true
        activeRelayWsUrl = normalizedUrl
        preStagedFileIndices.clear()
        preStagedBytesTotal.set(0L)
        preStageProgressCallback = onPreStageProgress

        val req = runCatching { Request.Builder().url(normalizedUrl).build() }.getOrNull() ?: return
        val offerJson = buildOfferJson(code, senderName, files, directUrls)
        lastOfferPayload = offerJson
        lastSenderConfig = SenderSessionConfig(
            req = req,
            offerJson = offerJson,
            code = code,
            files = files,
            onTransportModeResolved = {},
            onRelayConnected = {
                launchPreStageUpload(code, files, onPreStageProgress)
            },
            onReceiverAccepted = {},
            onProgress = { _, _ -> },
            onCompleted = {},
            onError = {}
        )
        connectSenderWebSocket(
            req = req,
            offerJson = offerJson,
            code = code,
            files = files,
            attempt = 0,
            onTransportModeResolved = {},
            onRelayConnected = {
                launchPreStageUpload(code, files, onPreStageProgress)
            },
            onReceiverAccepted = {},
            onProgress = { _, _ -> },
            onCompleted = {},
            onError = {}
        )
    }

    private fun updateDraftPreStageFiles(
        code: String,
        senderName: String,
        files: List<SelectedFileItem>,
        directUrls: List<String>,
        onPreStageProgress: (uploadedBytes: Long, targetBytes: Long) -> Unit
    ) {
        val cfg = lastSenderConfig ?: return
        val isAppendOnly = cfg.files.size <= files.size &&
            cfg.files.indices.all { idx -> cfg.files[idx].id == files[idx].id }
        if (!isAppendOnly) {
            preStageJob?.cancel()
            preStagedFileIndices.clear()
            preStagedBytesTotal.set(0L)
        }
        val offerJson = buildOfferJson(code, senderName, files, directUrls)
        lastOfferPayload = offerJson
        preStageProgressCallback = onPreStageProgress
        lastSenderConfig = cfg.copy(
            offerJson = offerJson,
            files = files
        )
        val wirePayload = if (!isAppendOnly) {
            JSONObject(offerJson.toString()).apply { put("resetCache", true) }
        } else {
            offerJson
        }
        activeWebSocket?.send(wirePayload.toString())
        launchPreStageUpload(code, files, onPreStageProgress)
    }

    fun promoteDraftToActiveSession(
        code: String,
        senderName: String,
        files: List<SelectedFileItem>,
        directUrls: List<String>,
        onTransportModeResolved: (RelayTransportMode) -> Unit,
        onRelayConnected: () -> Unit,
        onReceiverAccepted: (DevicePlatform) -> Unit,
        onProgress: (Long, Long) -> Unit,
        onCompleted: () -> Unit,
        onError: (String) -> Unit
    ): Boolean {
        if (!isDraftActiveFor(code)) return false
        val cfg = lastSenderConfig ?: return false
        isDraftPreStageSession = false
        val offerJson = buildOfferJson(code, senderName, files, directUrls)
        lastOfferPayload = offerJson
        val wrappedOnRelayConnected: () -> Unit = {
            onRelayConnected()
            if (preStageJob == null && !streamingStarted.get() && !cancelled.get()) {
                launchPreStageUpload(code, files, preStageProgressCallback ?: { _, _ -> })
            }
        }
        lastSenderConfig = cfg.copy(
            offerJson = offerJson,
            files = files,
            onTransportModeResolved = onTransportModeResolved,
            onRelayConnected = wrappedOnRelayConnected,
            onReceiverAccepted = onReceiverAccepted,
            onProgress = onProgress,
            onCompleted = onCompleted,
            onError = onError
        )
        loopbackOffer = LoopbackOffer(
            code = code,
            senderName = senderName,
            files = files,
            onAccepted = { onReceiverAccepted(DevicePlatform.ANDROID) },
            onProgress = onProgress,
            onCompleted = onCompleted
        )
        onTransportModeResolved(RelayTransportMode.CLOUD_P2P_RELAY)
        activeWebSocket?.send(offerJson.toString())
        wrappedOnRelayConnected()
        return true
    }

    private fun buildOfferJson(
        code: String,
        senderName: String,
        files: List<SelectedFileItem>,
        directUrls: List<String>,
        wdSsid: String? = null,
        wdPass: String? = null
    ): JSONObject = JSONObject().apply {
        put("type", "OFFER")
        put("code", code)
        put("senderName", senderName)
        put("senderPlatform", DevicePlatform.ANDROID.name)
        put("totalBytes", files.sumOf { it.sizeBytes })
        put("directUrls", JSONArray(directUrls))
        if (!wdSsid.isNullOrBlank() && !wdPass.isNullOrBlank()) {
            put("wdSsid", wdSsid)
            put("wdPass", wdPass)
        }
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

    fun startSenderSession(
        relayUrl: String,
        code: String,
        senderName: String,
        files: List<SelectedFileItem>,
        directUrls: List<String> = emptyList(),
        wdSsid: String? = null,
        wdPass: String? = null,
        enablePreStage: Boolean = true,
        onPreStageProgress: (uploadedBytes: Long, targetBytes: Long) -> Unit = { _, _ -> },
        onTransportModeResolved: (RelayTransportMode) -> Unit,
        onRelayConnected: () -> Unit = {},
        onReceiverAccepted: (DevicePlatform) -> Unit,
        onProgress: (transferred: Long, speed: Long) -> Unit,
        onCompleted: () -> Unit,
        onError: (String) -> Unit
    ) {
        if (enablePreStage && promoteDraftToActiveSession(
                code = code,
                senderName = senderName,
                files = files,
                directUrls = directUrls,
                onTransportModeResolved = onTransportModeResolved,
                onRelayConnected = onRelayConnected,
                onReceiverAccepted = onReceiverAccepted,
                onProgress = onProgress,
                onCompleted = onCompleted,
                onError = onError
            )
        ) {
            preStageProgressCallback = onPreStageProgress
            if (!wdSsid.isNullOrBlank() && !wdPass.isNullOrBlank()) {
                updateDirectUrls(code, directUrls, wdSsid, wdPass)
            }
            return
        }

        cancelActive(notifyPeer = false)
        cancelled.set(false)
        completedSuccessfully.set(false)
        streamingStarted.set(false)
        isParallelMode.set(false)
        isDraftPreStageSession = false
        preStagedFileIndices.clear()
        preStagedBytesTotal.set(0L)
        preStageProgressCallback = onPreStageProgress
        activeSessionCode = code
        activeRoleIsSender = true

        loopbackOffer = LoopbackOffer(
            code = code,
            senderName = senderName,
            files = files,
            onAccepted = { onReceiverAccepted(DevicePlatform.ANDROID) },
            onProgress = onProgress,
            onCompleted = onCompleted
        )

        val normalizedUrl = NetworkUtils.normalizeRelayWsUrl(relayUrl)
        activeRelayWsUrl = normalizedUrl
        if (normalizedUrl.isBlank()) {
            onTransportModeResolved(RelayTransportMode.ON_DEVICE_LOOPBACK)
            return
        }

        val req = runCatching { Request.Builder().url(normalizedUrl).build() }
            .getOrElse {
                onError("Invalid relay URL: $relayUrl")
                return
            }

        val offerJson = buildOfferJson(code, senderName, files, directUrls, wdSsid, wdPass)
        lastOfferPayload = offerJson
        lastSenderConfig = SenderSessionConfig(
            req = req,
            offerJson = offerJson,
            code = code,
            files = files,
            onTransportModeResolved = onTransportModeResolved,
            onRelayConnected = onRelayConnected,
            onReceiverAccepted = onReceiverAccepted,
            onProgress = onProgress,
            onCompleted = onCompleted,
            onError = onError
        )

        connectSenderWebSocket(
            req = req,
            offerJson = offerJson,
            code = code,
            files = files,
            attempt = 0,
            onTransportModeResolved = onTransportModeResolved,
            onRelayConnected = {
                onRelayConnected()
                if (enablePreStage) {
                    launchPreStageUpload(code, files, onPreStageProgress)
                }
            },
            onReceiverAccepted = onReceiverAccepted,
            onProgress = onProgress,
            onCompleted = onCompleted,
            onError = onError
        )
    }

    private fun launchPreStageUpload(
        code: String,
        files: List<SelectedFileItem>,
        onPreStageProgress: (Long, Long) -> Unit
    ) {
        val httpBase = wsToHttpBase(activeRelayWsUrl) ?: return
        preStageJob?.cancel()
        preStageJob = scope.launch(Dispatchers.IO) {
            if (cacheSupportCache[httpBase] != true) {
                val ok = supportsRawHttpPipe(httpBase)
                if (!ok || cacheSupportCache[httpBase] != true) return@launch
            }
            val maxCacheTotal = 32L * 1024L * 1024L
            val targetTotal = files.sumOf { it.sizeBytes }.coerceAtMost(maxCacheTotal)
            if (targetTotal <= 0L) return@launch

            val pendingChunks = mutableListOf<Triple<Int, SelectedFileItem, ByteRange>>()
            var plannedBytes = preStagedBytesTotal.get()
            for ((idx, f) in files.withIndex()) {
                if (idx in preStagedFileIndices || f.sizeBytes <= 0L) continue
                val remainingBudget = maxCacheTotal - plannedBytes
                if (remainingBudget <= 0L) break
                val chunks = computeRelayChunks(f.sizeBytes)
                var allChunksFit = true
                for (c in chunks) {
                    if (plannedBytes + c.length > maxCacheTotal) {
                        allChunksFit = false
                        break
                    }
                    pendingChunks.add(Triple(idx, f, c))
                    plannedBytes += c.length
                }
                if (allChunksFit) preStagedFileIndices.add(idx)
            }
            if (pendingChunks.isEmpty()) {
                onPreStageProgress(preStagedBytesTotal.get(), targetTotal)
                return@launch
            }

            onPreStageProgress(preStagedBytesTotal.get(), targetTotal)
            val queue = Channel<Triple<Int, SelectedFileItem, ByteRange>>(pendingChunks.size)
            pendingChunks.forEach { queue.trySend(it) }
            queue.close()
            val workers = minOf(2, pendingChunks.size)
            coroutineScope {
                repeat(workers) {
                    launch(Dispatchers.IO) {
                        for ((idx, file, range) in queue) {
                            if (!isActive || cancelled.get() || completedSuccessfully.get() || activeSessionCode != code) {
                                break
                            }
                            if (streamingStarted.get()) break
                            val uploaded = uploadPreStageChunk(httpBase, code, idx, file, range)
                            if (uploaded) {
                                val nowCached = preStagedBytesTotal.addAndGet(range.length)
                                (preStageProgressCallback ?: onPreStageProgress).invoke(nowCached, targetTotal)
                            }
                        }
                    }
                }
            }
        }
    }

    private fun uploadPreStageChunk(
        relayHttpBase: String,
        code: String,
        fileIndex: Int,
        file: SelectedFileItem,
        range: ByteRange
    ): Boolean {
        if (cancelled.get() || activeSessionCode != code) return false
        val length = range.length
        val body = object : RequestBody() {
            override fun contentType(): MediaType = "application/octet-stream".toMediaType()
            override fun contentLength(): Long = length
            override fun isOneShot(): Boolean = true

            override fun writeTo(sink: BufferedSink) {
                val bufSize = 128 * 1024
                val afd = runCatching { context.contentResolver.openAssetFileDescriptor(file.uri, "r") }.getOrNull()
                if (afd != null) {
                    val fis = FileInputStream(afd.fileDescriptor)
                    try {
                        val channel = fis.channel
                        channel.position(afd.startOffset + range.start)
                        val byteArray = ByteArray(bufSize)
                        val bb = ByteBuffer.wrap(byteArray)
                        var remaining = length
                        while (remaining > 0 && !cancelled.get()) {
                            bb.clear()
                            if (remaining < bufSize) bb.limit(remaining.toInt())
                            val read = channel.read(bb)
                            if (read <= 0) break
                            sink.write(byteArray, 0, read)
                            remaining -= read
                        }
                        sink.flush()
                    } finally {
                        runCatching { fis.close() }
                        runCatching { afd.close() }
                    }
                } else {
                    val stream = context.contentResolver.openInputStream(file.uri)
                        ?: throw IllegalStateException("Unable to read ${file.name}")
                    stream.use { input ->
                        var toSkip = range.start
                        while (toSkip > 0) {
                            val skipped = input.skip(toSkip)
                            if (skipped <= 0) break
                            toSkip -= skipped
                        }
                        val buf = ByteArray(bufSize)
                        var remaining = length
                        while (remaining > 0 && !cancelled.get()) {
                            val maxRead = minOf(buf.size.toLong(), remaining).toInt()
                            val read = input.read(buf, 0, maxRead)
                            if (read == -1) break
                            sink.write(buf, 0, read)
                            remaining -= read
                        }
                        sink.flush()
                    }
                }
            }
        }
        val req = Request.Builder()
            .url("$relayHttpBase/cache/$code/$fileIndex/${range.start}/${range.end}")
            .put(body)
            .build()
        val call = pipeClient.newCall(req)
        activePipeCalls.add(call)
        return try {
            call.execute().use { it.isSuccessful }
        } catch (_: Exception) {
            false
        } finally {
            activePipeCalls.remove(call)
        }
    }

    fun reconnectSenderOnNetworkSwitch() {
        val cfg = lastSenderConfig ?: return
        if (!activeRoleIsSender || cancelled.get() || completedSuccessfully.get()) return
        if (streamingStarted.get() && !isParallelMode.get()) return
        runCatching { activeWebSocket?.close(4000, "Network switch") }
        activeWebSocket = null
        connectSenderWebSocket(
            req = cfg.req,
            offerJson = cfg.offerJson,
            code = cfg.code,
            files = cfg.files,
            attempt = 0,
            isReattach = true,
            onTransportModeResolved = cfg.onTransportModeResolved,
            onRelayConnected = cfg.onRelayConnected,
            onReceiverAccepted = cfg.onReceiverAccepted,
            onProgress = cfg.onProgress,
            onCompleted = cfg.onCompleted,
            onError = cfg.onError
        )
    }

    private fun connectSenderWebSocket(
        req: Request,
        offerJson: JSONObject,
        code: String,
        files: List<SelectedFileItem>,
        attempt: Int,
        isReattach: Boolean = false,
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
                val cfg = lastSenderConfig
                (cfg?.onTransportModeResolved ?: onTransportModeResolved)(RelayTransportMode.CLOUD_P2P_RELAY)
                val payload = JSONObject((lastOfferPayload ?: offerJson).toString()).apply {
                    if (isReattach || attempt > 0) put("reattach", true)
                }
                webSocket.send(payload.toString())
                (cfg?.onRelayConnected ?: onRelayConnected)()
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                val msg = runCatching { JSONObject(text) }.getOrNull() ?: return
                val cfg = lastSenderConfig
                val activeFiles = cfg?.files ?: files
                when (msg.optString("type")) {
                    "ACCEPT" -> {
                        streamingStarted.set(true)
                        isParallelMode.set(false)
                        val plat = runCatching {
                            DevicePlatform.valueOf(msg.optString("receiverPlatform", "WEB_BROWSER"))
                        }.getOrDefault(DevicePlatform.WEB_BROWSER)
                        (cfg?.onReceiverAccepted ?: onReceiverAccepted)(plat)
                        activeJob = scope.launch(Dispatchers.IO) {
                            streamFilesOverWebSocket(
                                webSocket,
                                code,
                                activeFiles,
                                cfg?.onProgress ?: onProgress,
                                cfg?.onCompleted ?: onCompleted,
                                cfg?.onError ?: onError
                            )
                        }
                    }
                    "ACCEPT_PARALLEL" -> {
                        streamingStarted.set(true)
                        isParallelMode.set(true)
                        parallelSentBytes.set(0L)
                        synchronized(parallelTickLock) {
                            parallelLastTickMs = System.currentTimeMillis()
                            parallelBytesSinceTick = 0L
                            parallelSmoothedSpeed = 0L
                        }
                        val plat = runCatching {
                            DevicePlatform.valueOf(msg.optString("receiverPlatform", "ANDROID"))
                        }.getOrDefault(DevicePlatform.ANDROID)
                        (cfg?.onReceiverAccepted ?: onReceiverAccepted)(plat)
                    }
                    "CACHE_HIT" -> {
                        val bytes = msg.optLong("bytes", 0L).coerceAtLeast(0L).toInt()
                        if (bytes > 0) {
                            reportParallelSent(bytes, cfg?.onProgress ?: onProgress)
                        }
                    }
                    "PULL_RANGE" -> {
                        val fileIndex = msg.optInt("fileIndex", -1)
                        val streamId = msg.optString("streamId", "")
                        val start = msg.optLong("start", 0L)
                        val end = msg.optLong("end", -1L)
                        val httpBase = wsToHttpBase(activeRelayWsUrl)
                        if (httpBase != null && fileIndex in activeFiles.indices && streamId.isNotBlank() && end >= start) {
                            scope.launch(Dispatchers.IO) {
                                pushFileRangeToPipe(
                                    relayHttpBase = httpBase,
                                    code = code,
                                    fileIndex = fileIndex,
                                    file = activeFiles[fileIndex],
                                    streamId = streamId,
                                    start = start,
                                    end = end,
                                    onProgress = cfg?.onProgress ?: onProgress
                                )
                            }
                        }
                    }
                    "TRANSFER_DONE" -> {
                        if (!completedSuccessfully.getAndSet(true)) {
                            (cfg?.onProgress ?: onProgress)(activeFiles.sumOf { it.sizeBytes }, 0L)
                            (cfg?.onCompleted ?: onCompleted)()
                        }
                    }
                    "DECLINE" -> {
                        if (!completedSuccessfully.get() && !cancelled.get()) {
                            cancelActive(notifyPeer = false)
                            (cfg?.onError ?: onError)("Receiver declined the incoming transfer.")
                        }
                    }
                    "CANCEL" -> {
                        if (!completedSuccessfully.get() && !cancelled.get()) {
                            cancelActive(notifyPeer = false)
                            (cfg?.onError ?: onError)(msg.optString("message", "Receiver cancelled the transfer."))
                        }
                    }
                    "ERROR" -> {
                        (cfg?.onError ?: onError)(msg.optString("message", "Relay returned an error."))
                    }
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (cancelled.get() || completedSuccessfully.get()) return
                if ((!streamingStarted.get() || isParallelMode.get()) && reconnectCount < 4) {
                    val nextAttempt = reconnectCount + 1
                    scope.launch {
                        delay(1500L * nextAttempt)
                        connectSenderWebSocket(
                            req = req,
                            offerJson = offerJson,
                            code = code,
                            files = files,
                            attempt = nextAttempt,
                            isReattach = true,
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
                if (cancelled.get() || completedSuccessfully.get() || codeInt == 1000 || codeInt == 4000) return
                if ((!streamingStarted.get() || isParallelMode.get()) && reconnectCount < 4) {
                    val nextAttempt = reconnectCount + 1
                    scope.launch {
                        delay(1500L * nextAttempt)
                        connectSenderWebSocket(
                            req = req,
                            offerJson = offerJson,
                            code = code,
                            files = files,
                            attempt = nextAttempt,
                            isReattach = true,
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

    private fun reportParallelSent(delta: Int, onProgress: (Long, Long) -> Unit) {
        if (delta <= 0) return
        val totalNow = parallelSentBytes.addAndGet(delta.toLong())
        var emitSpeed: Long? = null
        val now = System.currentTimeMillis()
        synchronized(parallelTickLock) {
            if (parallelLastTickMs == 0L) parallelLastTickMs = now
            parallelBytesSinceTick += delta
            val dt = now - parallelLastTickMs
            if (dt >= 300L) {
                val instant = (parallelBytesSinceTick * 1000L) / dt.coerceAtLeast(1L)
                parallelSmoothedSpeed = if (parallelSmoothedSpeed <= 0L) {
                    instant
                } else {
                    ((instant * 35L) + (parallelSmoothedSpeed * 65L)) / 100L
                }
                emitSpeed = parallelSmoothedSpeed
                parallelLastTickMs = now
                parallelBytesSinceTick = 0L
            }
        }
        emitSpeed?.let { onProgress(totalNow, it) }
    }

    private fun pushFileRangeToPipe(
        relayHttpBase: String,
        code: String,
        fileIndex: Int,
        file: SelectedFileItem,
        streamId: String,
        start: Long,
        end: Long,
        onProgress: (Long, Long) -> Unit
    ) {
        if (cancelled.get() || completedSuccessfully.get()) return
        val length = (end - start) + 1L
        val body = object : RequestBody() {
            override fun contentType(): MediaType = "application/octet-stream".toMediaType()
            override fun contentLength(): Long = length
            override fun isOneShot(): Boolean = true

            override fun writeTo(sink: BufferedSink) {
                val bufSize = 128 * 1024
                var flushCounter = 0
                val afd = runCatching { context.contentResolver.openAssetFileDescriptor(file.uri, "r") }.getOrNull()
                if (afd != null) {
                    val fis = FileInputStream(afd.fileDescriptor)
                    try {
                        val channel = fis.channel
                        channel.position(afd.startOffset + start)
                        val byteArray = ByteArray(bufSize)
                        val bb = ByteBuffer.wrap(byteArray)
                        var remaining = length
                        while (remaining > 0 && !cancelled.get()) {
                            bb.clear()
                            if (remaining < bufSize) {
                                bb.limit(remaining.toInt())
                            }
                            val read = channel.read(bb)
                            if (read <= 0) break
                            sink.write(byteArray, 0, read)
                            flushCounter++
                            if (flushCounter % 2 == 0) sink.flush()
                            remaining -= read
                            reportParallelSent(read, onProgress)
                        }
                        sink.flush()
                    } finally {
                        runCatching { fis.close() }
                        runCatching { afd.close() }
                    }
                } else {
                    val stream = context.contentResolver.openInputStream(file.uri)
                        ?: throw IllegalStateException("Unable to read ${file.name}")
                    stream.use { input ->
                        var toSkip = start
                        while (toSkip > 0) {
                            val skipped = input.skip(toSkip)
                            if (skipped <= 0) break
                            toSkip -= skipped
                        }
                        val buf = ByteArray(bufSize)
                        var remaining = length
                        while (remaining > 0 && !cancelled.get()) {
                            val maxRead = minOf(buf.size.toLong(), remaining).toInt()
                            val read = input.read(buf, 0, maxRead)
                            if (read == -1) break
                            sink.write(buf, 0, read)
                            flushCounter++
                            if (flushCounter % 2 == 0) sink.flush()
                            remaining -= read
                            reportParallelSent(read, onProgress)
                        }
                        sink.flush()
                    }
                }
            }
        }

        val req = Request.Builder()
            .url("$relayHttpBase/pipe/$code/$fileIndex/$streamId")
            .put(body)
            .build()
        val call = pipeClient.newCall(req)
        activePipeCalls.add(call)
        try {
            call.execute().use { /* pipe completed or dropped; receiver handles per-range retries */ }
        } catch (_: Exception) {
        } finally {
            activePipeCalls.remove(call)
        }
    }

    fun updateDirectUrls(
        code: String,
        directUrls: List<String>,
        wdSsid: String? = null,
        wdPass: String? = null
    ) {
        val current = lastOfferPayload ?: return
        if (current.optString("code") != code) return
        val updated = JSONObject(current.toString()).apply {
            put("directUrls", JSONArray(directUrls))
            if (!wdSsid.isNullOrBlank() && !wdPass.isNullOrBlank()) {
                put("wdSsid", wdSsid)
                put("wdPass", wdPass)
            }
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
            val buf = ByteArray(128 * 1024)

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
                        while (ws.queueSize() > 2L * 1024L * 1024L && !cancelled.get()) {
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

    private data class RelayLookupMatch(
        val offer: IncomingTransferOffer,
        val wsUrl: String,
        val ws: WebSocket,
        val frameChannel: Channel<WsFrame>
    )

    suspend fun lookupOfferAcrossRelays(
        candidateWsUrls: List<String>,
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

        val cleanList = candidateWsUrls.map { NetworkUtils.normalizeRelayWsUrl(it) }
            .filter { it.isNotBlank() }
            .distinct()
        if (cleanList.isEmpty()) {
            return@withContext Result.failure(
                IllegalStateException(
                    "Key $code was not found on nearby Wi-Fi. To receive across 4G/5G or different cities, paste the sender's share link or add your wss:// relay in Settings."
                )
            )
        }

        if (cleanList.size == 1) {
            return@withContext lookupOfferByCode(cleanList.first(), code)
        }

        val winnerDeferred = CompletableDeferred<RelayLookupMatch?>()
        val remaining = AtomicInteger(cleanList.size)
        val firstError = AtomicReference<String?>(null)

        coroutineScope {
            val probeJobs = cleanList.map { wsUrl ->
                launch(Dispatchers.IO) {
                    val res = lookupSingleRelay(wsUrl, code)
                    res.fold(
                        onSuccess = { match ->
                            if (!winnerDeferred.complete(match)) {
                                runCatching { match.ws.close(1000, "Resolved elsewhere") }
                                match.frameChannel.close()
                            }
                        },
                        onFailure = { err ->
                            firstError.compareAndSet(null, err.message)
                            if (remaining.decrementAndGet() == 0) {
                                winnerDeferred.complete(null)
                            }
                        }
                    )
                }
            }
            val winner = winnerDeferred.await()
            probeJobs.forEach { it.cancel() }
            if (winner != null) {
                activeRelayWsUrl = winner.wsUrl
                activeWebSocket = winner.ws
                receiverFrameChannel = winner.frameChannel
                receiverStreamingStarted.set(false)
                activeSessionCode = code
                activeRoleIsSender = false
                Result.success(winner.offer to RelayTransportMode.CLOUD_P2P_RELAY)
            } else {
                Result.failure(IllegalStateException(firstError.get() ?: "No sender found for key $code."))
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

        lookupSingleRelay(normalizedUrl, code).map { match ->
            activeRelayWsUrl = match.wsUrl
            activeWebSocket = match.ws
            receiverFrameChannel = match.frameChannel
            receiverStreamingStarted.set(false)
            activeSessionCode = code
            activeRoleIsSender = false
            match.offer to RelayTransportMode.CLOUD_P2P_RELAY
        }
    }

    private suspend fun lookupSingleRelay(
        normalizedUrl: String,
        code: String
    ): Result<RelayLookupMatch> = suspendCancellableCoroutine { cont ->
        val frameChannel = Channel<WsFrame>(capacity = 256)
        val settled = AtomicBoolean(false)
        val offerRevoked = AtomicBoolean(false)
        val req = runCatching { Request.Builder().url(normalizedUrl).build() }
            .getOrElse {
                cont.resume(Result.failure(IllegalArgumentException("Invalid relay URL: $normalizedUrl")))
                return@suspendCancellableCoroutine
            }

        lateinit var timeoutJob: Job
        val ws = client.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                webSocket.send(JSONObject().apply {
                    put("type", "JOIN")
                    put("code", code)
                }.toString())
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (!settled.get()) {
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
                        val wdSsid = msg.optString("wdSsid").takeIf { it.isNotBlank() }
                        val wdPass = msg.optString("wdPass").takeIf { it.isNotBlank() }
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
                            directUrls = directUrls,
                            wifiDirectSsid = wdSsid,
                            wifiDirectPass = wdPass
                        )
                        if (settled.compareAndSet(false, true)) {
                            timeoutJob.cancel()
                            cont.resume(Result.success(RelayLookupMatch(offer, normalizedUrl, webSocket, frameChannel)))
                        }
                    } else if (msg.optString("type") == "ERROR") {
                        if (settled.compareAndSet(false, true)) {
                            timeoutJob.cancel()
                            cont.resume(Result.failure(IllegalStateException(msg.optString("message", "Code not found"))))
                        }
                        webSocket.close(1000, "Error")
                        frameChannel.close()
                    }
                } else {
                    val msg = runCatching { JSONObject(text) }.getOrNull()
                    val type = msg?.optString("type")
                    if (activeWebSocket === webSocket && !cancelled.get()) {
                        if (type == "DIRECT_URLS_AVAILABLE") {
                            val arr = msg.optJSONArray("directUrls")
                            val urls = buildList {
                                if (arr != null) {
                                    for (i in 0 until arr.length()) {
                                        val u = arr.optString(i, "").trim()
                                        if (u.isNotBlank()) add(u)
                                    }
                                }
                            }
                            if (urls.isNotEmpty()) {
                                onDirectUrlsAvailable?.invoke(urls)
                            }
                            return
                        }
                        if (!receiverStreamingStarted.get() && (type == "CANCEL" || type == "ERROR")) {
                            if (offerRevoked.compareAndSet(false, true)) {
                                val reason = msg.optString("message", "Sender cancelled the transfer.")
                                onOfferRevoked?.invoke(reason)
                            }
                            runCatching { webSocket.close(1000, "Revoked") }
                            frameChannel.close()
                            return
                        }
                    }
                    frameChannel.trySend(WsFrame.Text(text))
                }
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                frameChannel.trySend(WsFrame.Binary(bytes))
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                val err = t.message ?: "Relay connection failed"
                if (settled.compareAndSet(false, true)) {
                    timeoutJob.cancel()
                    frameChannel.close()
                    cont.resume(Result.failure(IllegalStateException(err)))
                } else {
                    frameChannel.trySend(WsFrame.Failure(err))
                    if (activeWebSocket === webSocket &&
                        !receiverStreamingStarted.get() &&
                        !cancelled.get() &&
                        offerRevoked.compareAndSet(false, true)
                    ) {
                        onOfferRevoked?.invoke("Sender disconnected or connection lost.")
                    }
                }
            }

            override fun onClosed(webSocket: WebSocket, closeCode: Int, reason: String) {
                frameChannel.trySend(WsFrame.Closed)
                if (settled.get() &&
                    activeWebSocket === webSocket &&
                    !receiverStreamingStarted.get() &&
                    !cancelled.get() &&
                    reason != "Resolved elsewhere" &&
                    offerRevoked.compareAndSet(false, true)
                ) {
                    onOfferRevoked?.invoke("Sender cancelled or disconnected.")
                }
            }
        })

        timeoutJob = scope.launch {
            delay(25000L)
            if (settled.compareAndSet(false, true)) {
                ws.close(1000, "Timeout")
                frameChannel.close()
                cont.resume(Result.failure(IllegalStateException("No sender found for key $code (timed out).")))
            }
        }

        cont.invokeOnCancellation {
            timeoutJob.cancel()
            if (settled.compareAndSet(false, true)) {
                runCatching { ws.close(1000, "Cancelled") }
                frameChannel.close()
            }
        }
    }

    suspend fun acceptAndStreamDownload(
        offer: IncomingTransferOffer,
        transportMode: RelayTransportMode,
        startFileIndex: Int = 0,
        onFileSaved: (Int, Uri) -> Unit = { _, _ -> },
        onProgress: (transferred: Long, speed: Long) -> Unit
    ): Result<Pair<List<Uri>, Long>> = withContext(Dispatchers.IO) {
        cancelled.set(false)
        if (transportMode == RelayTransportMode.ON_DEVICE_LOOPBACK) {
            val local = loopbackOffer
                ?: return@withContext Result.failure(IllegalStateException("Local offer expired"))
            return@withContext runLoopbackStream(local, startFileIndex, onFileSaved, onProgress)
        }

        val ws = activeWebSocket ?: return@withContext Result.failure(IllegalStateException("Relay socket closed"))
        val channel = receiverFrameChannel ?: return@withContext Result.failure(IllegalStateException("No receiver channel"))
        receiverStreamingStarted.set(true)
        activeSessionCode = offer.code
        activeRoleIsSender = false

        val relayHttpBase = wsToHttpBase(activeRelayWsUrl)
        if (relayHttpBase != null &&
            offer.files.isNotEmpty() &&
            offer.files.all { it.sizeBytes > 0L } &&
            supportsRawHttpPipe(relayHttpBase)
        ) {
            return@withContext acceptAndStreamParallelPipe(
                ws = ws,
                channel = channel,
                relayHttpBase = relayHttpBase,
                offer = offer,
                startFileIndex = startFileIndex,
                onFileSaved = onFileSaved,
                onProgress = onProgress
            )
        }

        val savedUris = mutableListOf<Uri>()
        var currentTarget: FileStorageHelper.DownloadTarget? = null
        var currentBufferedOut: BufferedOutputStream? = null
        var currentFileIndex = 0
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
                                currentFileIndex = json.optInt("index", currentFileIndex)
                                val name = json.optString("name", "received_file")
                                val mime = json.optString("mimeType", "application/octet-stream")
                                val target = FileStorageHelper.openDownloadTarget(context, name, mime)
                                currentTarget = target
                                currentBufferedOut = BufferedOutputStream(target.outputStream, 512 * 1024)
                            }
                            "FILE_END" -> {
                                val finishedIdx = json.optInt("index", currentFileIndex)
                                currentBufferedOut?.flush()
                                currentBufferedOut?.close()
                                currentBufferedOut = null
                                currentTarget?.let { target ->
                                    target.finalize()
                                    savedUris.add(target.uri)
                                    onFileSaved(finishedIdx, target.uri)
                                }
                                currentFileIndex = finishedIdx + 1
                                currentTarget = null
                            }
                            "TRANSFER_DONE" -> break@loop
                            "CANCEL", "ERROR" -> throw IllegalStateException(
                                json.optString("message", "Sender cancelled the transfer.")
                            )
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

    private fun computeRelayChunks(totalBytes: Long): List<ByteRange> {
        if (totalBytes <= 0L) return emptyList()
        if (totalBytes < 2L * 1024L * 1024L) {
            return listOf(ByteRange(index = 0, start = 0L, end = totalBytes - 1L))
        }
        val chunkSize = if (totalBytes >= 32L * 1024L * 1024L) {
            4L * 1024L * 1024L
        } else {
            2L * 1024L * 1024L
        }
        val result = ArrayList<ByteRange>(((totalBytes + chunkSize - 1L) / chunkSize).toInt())
        var offset = 0L
        var idx = 0
        while (offset < totalBytes) {
            val end = minOf(totalBytes - 1L, offset + chunkSize - 1L)
            result.add(ByteRange(index = idx++, start = offset, end = end))
            offset = end + 1L
        }
        return result
    }

    private suspend fun acceptAndStreamParallelPipe(
        ws: WebSocket,
        channel: Channel<WsFrame>,
        relayHttpBase: String,
        offer: IncomingTransferOffer,
        startFileIndex: Int = 0,
        onFileSaved: (Int, Uri) -> Unit = { _, _ -> },
        onProgress: (Long, Long) -> Unit
    ): Result<Pair<List<Uri>, Long>> = withContext(Dispatchers.IO) {
        val savedUris = mutableListOf<Uri>()
        val initialCompletedBytes = offer.files
            .filter { it.index < startFileIndex }
            .sumOf { it.sizeBytes }
        val totalReceived = AtomicLong(initialCompletedBytes)
        val startedAt = System.currentTimeMillis()
        val progressLock = Any()
        var lastTick = startedAt
        var bytesSinceTick = 0L
        var smoothedSpeed = 0L

        fun reportProgress(delta: Int) {
            if (delta <= 0) return
            val totalNow = totalReceived.addAndGet(delta.toLong())
            var emitSpeed: Long? = null
            val now = System.currentTimeMillis()
            synchronized(progressLock) {
                bytesSinceTick += delta
                val dt = now - lastTick
                if (dt >= 300L) {
                    val instant = (bytesSinceTick * 1000L) / dt.coerceAtLeast(1L)
                    smoothedSpeed = if (smoothedSpeed <= 0L) {
                        instant
                    } else {
                        ((instant * 35L) + (smoothedSpeed * 65L)) / 100L
                    }
                    emitSpeed = smoothedSpeed
                    lastTick = now
                    bytesSinceTick = 0L
                }
            }
            emitSpeed?.let { onProgress(totalNow, it) }
        }

        val remoteFailure = AtomicReference<String?>(null)
        val watcherJob = launch {
            try {
                while (isActive && !cancelled.get()) {
                    when (val frame = channel.receive()) {
                        is WsFrame.Text -> {
                            val json = runCatching { JSONObject(frame.value) }.getOrNull() ?: continue
                            val type = json.optString("type")
                            if (type == "ERROR" || type == "CANCEL") {
                                remoteFailure.compareAndSet(
                                    null,
                                    json.optString("message", "Sender cancelled the transfer.")
                                )
                                cancelAllPipeCalls()
                                break
                            }
                        }
                        is WsFrame.Failure -> {
                            remoteFailure.compareAndSet(null, frame.error)
                            cancelAllPipeCalls()
                            break
                        }
                        WsFrame.Closed -> {
                            remoteFailure.compareAndSet(null, "Relay connection closed")
                            cancelAllPipeCalls()
                            break
                        }
                        is WsFrame.Binary -> Unit
                    }
                }
            } catch (_: Exception) {
            }
        }

        return@withContext try {
            ws.send(JSONObject().apply {
                put("type", "ACCEPT_PARALLEL")
                put("code", offer.code)
                put("receiverPlatform", DevicePlatform.ANDROID.name)
            }.toString())

            for (file in offer.files) {
                if (file.index < startFileIndex) continue
                if (cancelled.get()) throw IllegalStateException("Cancelled")
                val chunks = computeRelayChunks(file.sizeBytes)
                val target = FileStorageHelper.openParallelDownloadTarget(context, file.name, file.mimeType)
                try {
                    val fileChannel = target.channel
                    if (fileChannel != null && chunks.size > 1) {
                        val workQueue = Channel<ByteRange>(chunks.size)
                        chunks.forEach { workQueue.trySend(it) }
                        workQueue.close()
                        val workerCount = minOf(4, chunks.size)

                        coroutineScope {
                            List(workerCount) {
                                async(Dispatchers.IO) {
                                    val buf = ByteArray(128 * 1024)
                                    for (range in workQueue) {
                                        var rangeReceived = 0L
                                        var attempt = 0
                                        val maxRetries = 4
                                        while (true) {
                                            remoteFailure.get()?.let { throw IllegalStateException(it) }
                                            val reqStart = range.start + rangeReceived
                                            val streamId = "${file.index}_${range.index}_${attempt}_${System.nanoTime()}"
                                            ws.send(JSONObject().apply {
                                                put("type", "PULL_RANGE")
                                                put("code", offer.code)
                                                put("fileIndex", file.index)
                                                put("streamId", streamId)
                                                put("start", reqStart)
                                                put("end", range.end)
                                            }.toString())

                                            val req = Request.Builder()
                                                .url("$relayHttpBase/pipe/${offer.code}/${file.index}/$streamId")
                                                .get()
                                                .build()
                                            val call = pipeClient.newCall(req)
                                            activePipeCalls.add(call)
                                            try {
                                                call.execute().use { resp ->
                                                    if (!resp.isSuccessful) {
                                                        throw java.io.IOException("Pipe HTTP ${resp.code}")
                                                    }
                                                    val input = resp.body.byteStream()
                                                    while (isActive && !cancelled.get() && rangeReceived < range.length) {
                                                        val maxRead = minOf(buf.size.toLong(), range.length - rangeReceived).toInt()
                                                        val read = input.read(buf, 0, maxRead)
                                                        if (read == -1) break
                                                        var writePos = range.start + rangeReceived
                                                        val bb = ByteBuffer.wrap(buf, 0, read)
                                                        while (bb.hasRemaining()) {
                                                            val written = fileChannel.write(bb, writePos)
                                                            if (written <= 0) throw java.io.IOException("Channel write failed")
                                                            writePos += written
                                                        }
                                                        rangeReceived += read
                                                        reportProgress(read)
                                                    }
                                                }
                                                if (cancelled.get() || !isActive) {
                                                    throw IllegalStateException("Cancelled")
                                                }
                                                if (rangeReceived < range.length) {
                                                    throw java.io.IOException("Incomplete pipe chunk ($rangeReceived/${range.length})")
                                                }
                                                break
                                            } catch (ioe: java.io.IOException) {
                                                if (cancelled.get() || !isActive || attempt >= maxRetries || remoteFailure.get() != null) {
                                                    throw ioe
                                                }
                                                attempt++
                                                delay(400L * attempt)
                                            } finally {
                                                activePipeCalls.remove(call)
                                            }
                                        }
                                    }
                                }
                            }.awaitAll()
                        }
                    } else {
                        val rawOut = target.fallbackStream
                            ?: fileChannel?.let { Channels.newOutputStream(it) }
                            ?: throw IllegalStateException("No writable output for ${file.name}")
                        var fileReceived = 0L
                        val buf = ByteArray(256 * 1024)
                        BufferedOutputStream(rawOut, 512 * 1024).use { out ->
                            var attempt = 0
                            val maxRetries = 4
                            while (true) {
                                remoteFailure.get()?.let { throw IllegalStateException(it) }
                                val streamId = "${file.index}_0_${attempt}_${System.nanoTime()}"
                                ws.send(JSONObject().apply {
                                    put("type", "PULL_RANGE")
                                    put("code", offer.code)
                                    put("fileIndex", file.index)
                                    put("streamId", streamId)
                                    put("start", fileReceived)
                                    put("end", file.sizeBytes - 1L)
                                }.toString())
                                val req = Request.Builder()
                                    .url("$relayHttpBase/pipe/${offer.code}/${file.index}/$streamId")
                                    .get()
                                    .build()
                                val call = pipeClient.newCall(req)
                                activePipeCalls.add(call)
                                try {
                                    call.execute().use { resp ->
                                        if (!resp.isSuccessful) {
                                            throw java.io.IOException("Pipe HTTP ${resp.code}")
                                        }
                                        val input = resp.body.byteStream()
                                        while (isActive && !cancelled.get() && fileReceived < file.sizeBytes) {
                                            val maxRead = minOf(buf.size.toLong(), file.sizeBytes - fileReceived).toInt()
                                            val read = input.read(buf, 0, maxRead)
                                            if (read == -1) break
                                            out.write(buf, 0, read)
                                            fileReceived += read
                                            reportProgress(read)
                                        }
                                    }
                                    if (cancelled.get() || !isActive) {
                                        throw IllegalStateException("Cancelled")
                                    }
                                    if (fileReceived < file.sizeBytes) {
                                        throw java.io.IOException("Incomplete pipe file ($fileReceived/${file.sizeBytes})")
                                    }
                                    break
                                } catch (ioe: java.io.IOException) {
                                    if (cancelled.get() || !isActive || attempt >= maxRetries || remoteFailure.get() != null) {
                                        throw ioe
                                    }
                                    attempt++
                                    out.flush()
                                    delay(400L * attempt)
                                } finally {
                                    activePipeCalls.remove(call)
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

            watcherJob.cancel()
            ws.send(JSONObject().apply {
                put("type", "TRANSFER_DONE")
                put("code", offer.code)
            }.toString())
            val finalBytes = totalReceived.get()
            val elapsed = (System.currentTimeMillis() - startedAt).coerceAtLeast(1L)
            val avgSpeed = (finalBytes * 1000L) / elapsed
            onProgress(finalBytes, avgSpeed)
            Result.success(savedUris to avgSpeed)
        } catch (e: Exception) {
            watcherJob.cancel()
            Result.failure(e)
        }
    }

    private suspend fun runLoopbackStream(
        local: LoopbackOffer,
        startFileIndex: Int = 0,
        onFileSaved: (Int, Uri) -> Unit = { _, _ -> },
        onProgress: (Long, Long) -> Unit
    ): Result<Pair<List<Uri>, Long>> = withContext(Dispatchers.IO) {
        try {
            local.onAccepted()
            val savedUris = mutableListOf<Uri>()
            val buf = ByteArray(256 * 1024)
            var totalBytes = local.files
                .filterIndexed { idx, _ -> idx < startFileIndex }
                .sumOf { it.sizeBytes }
            val startedAt = System.currentTimeMillis()
            var lastTick = startedAt
            var bytesSinceTick = 0L

            for ((idx, file) in local.files.withIndex()) {
                if (idx < startFileIndex) continue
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
                    onFileSaved(idx, target.uri)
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

    private fun cancelAllPipeCalls() {
        synchronized(activePipeCalls) {
            activePipeCalls.forEach { runCatching { it.cancel() } }
            activePipeCalls.clear()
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
        cancelActive(notifyPeer = false)
    }

    fun cancelDraftPreStage() {
        if (isDraftPreStageSession) {
            cancelActive(notifyPeer = true)
        }
    }

    fun cancelActive(notifyPeer: Boolean = true, closeCode: Int = 1000) {
        cancelled.set(true)
        receiverStreamingStarted.set(false)
        preStageJob?.cancel()
        preStageJob = null
        isDraftPreStageSession = false
        preStagedFileIndices.clear()
        preStagedBytesTotal.set(0L)
        preStageProgressCallback = null
        val codeToNotify = activeSessionCode
        val wasSender = activeRoleIsSender
        activeSessionCode = ""
        lastSenderConfig = null
        if (notifyPeer && codeToNotify.isNotBlank()) {
            runCatching {
                activeWebSocket?.send(JSONObject().apply {
                    put("type", "CANCEL")
                    put("code", codeToNotify)
                    put("message", if (wasSender) "Sender cancelled transfer." else "Receiver cancelled transfer.")
                }.toString())
            }
        }
        cancelAllPipeCalls()
        activeJob?.cancel()
        activeJob = null
        receiverFrameChannel?.close()
        receiverFrameChannel = null
        try {
            activeWebSocket?.close(closeCode, if (closeCode == 4000) "Switching transport" else "Cancelled")
        } catch (_: Exception) {
        }
        activeWebSocket = null
    }
}

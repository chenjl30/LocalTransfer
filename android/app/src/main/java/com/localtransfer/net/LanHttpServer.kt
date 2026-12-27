package com.localtransfer.net

import com.localtransfer.crypto.TlsIdentity
import com.localtransfer.protocol.ClipboardEvent
import com.localtransfer.protocol.PairRequest
import com.localtransfer.protocol.PairResponse
import com.localtransfer.protocol.ProtocolConstants
import com.localtransfer.protocol.ProtocolJson
import com.localtransfer.protocol.TransferCompleteRequest
import com.localtransfer.protocol.TransferCompleteResponse
import com.localtransfer.protocol.TransferInitRequest
import com.localtransfer.storage.ChunkHashMismatchException
import com.localtransfer.storage.ConfigRepository
import com.localtransfer.storage.FileHashMismatchException
import com.localtransfer.storage.IncompleteTransferException
import com.localtransfer.storage.InsufficientSpaceException
import com.localtransfer.storage.InvalidChunkIndexException
import com.localtransfer.storage.InvalidPathException
import com.localtransfer.storage.MetadataMismatchException
import com.localtransfer.storage.StoreException
import com.localtransfer.storage.TransferNotFoundException
import com.localtransfer.storage.TransferStore
import com.localtransfer.storage.TrustedPeer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.Base64
import java.util.Locale
import javax.net.ssl.SSLPeerUnverifiedException
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket

sealed class ServerEvent {
    data class PeerPaired(val peer: TrustedPeer) : ServerEvent()
    data class TransferProgress(
        val transferId: String,
        val fileName: String,
        val bytesReceived: Long,
        val totalBytes: Long
    ) : ServerEvent()

    data class FileReceived(
        val transferId: String,
        val fileName: String,
        val savedPath: File,
        val fileSize: Long,
        val peerAlias: String
    ) : ServerEvent()

    data class ClipboardReceived(
        val event: ClipboardEvent,
        val peerAlias: String
    ) : ServerEvent()
}

class LanHttpServer(
    private val configRepo: ConfigRepository,
    private val transferStore: TransferStore,
    private val tlsIdentity: TlsIdentity,
    private val onEvent: (ServerEvent) -> Unit
) {
    private data class ActivePin(
        val pin: String,
        val expiresAtNanos: Long
    )

    private data class ActiveTransferMeta(
        val fileName: String,
        val fileSize: Long,
        val chunkSize: Long,
        val completedChunks: MutableSet<Long>
    ) {
        fun bytesReceived(): Long {
            var total = 0L
            for (index in completedChunks) {
                if (index < 0L) continue
                val offset = try {
                    Math.multiplyExact(index, chunkSize)
                } catch (_: ArithmeticException) {
                    continue
                }
                if (offset < fileSize) {
                    val len = minOf(fileSize - offset, chunkSize)
                    total = (total + len).coerceAtMost(fileSize)
                }
            }
            return total.coerceAtMost(fileSize)
        }
    }

    @Serializable
    private data class ErrorBody(
        @SerialName("error") val error: String
    )

    @Serializable
    private data class OkBody(
        @SerialName("ok") val ok: Boolean = true
    )

    private sealed class Route(
        val requiresTrust: Boolean,
        val requiresAutoAccept: Boolean,
        val maxBodyBytes: Int
    ) {
        data object PairRequestRoute : Route(false, false, MAX_CONTROL_BODY_BYTES)
        data object PairConfirmRoute : Route(true, false, MAX_CONTROL_BODY_BYTES)
        data object TransferInitRoute : Route(true, true, MAX_CONTROL_BODY_BYTES)
        data class UploadChunkRoute(val transferId: String, val chunkIndex: Long) :
            Route(true, true, MAX_CHUNK_BODY_BYTES)

        data class TransferCompleteRoute(val transferId: String) :
            Route(true, true, MAX_CONTROL_BODY_BYTES)

        data object ClipboardRoute : Route(true, false, MAX_CLIPBOARD_BODY_BYTES)
    }

    private class HttpError(val statusCode: Int, val reason: String, val errorMessage: String) :
        Exception(errorMessage)

    private val lifecycleLock = Any()
    private val pinLock = Any()
    private val transfersLock = Any()
    private val secureRandom = SecureRandom()

    private var activePin: ActivePin? = null
    private val activeTransfers = HashMap<String, ActiveTransferMeta>()

    @Volatile
    private var serverSocket: SSLServerSocket? = null

    @Volatile
    private var _boundPort: Int = -1

    private var serverJob: Job? = null

    val boundPort: Int
        get() = _boundPort

    fun generatePairPin(): String = synchronized(pinLock) {
        val code = secureRandom.nextInt(1_000_000)
        val pin = String.format(Locale.US, "%06d", code)
        val expiresAtNanos = System.nanoTime() + PAIR_PIN_TTL_SECS * NANOS_PER_SECOND
        activePin = ActivePin(pin = pin, expiresAtNanos = expiresAtNanos)
        pin
    }

    fun activePinInfo(): Pair<String, Long>? = synchronized(pinLock) {
        val current = activePin ?: return@synchronized null
        val remainingNanos = current.expiresAtNanos - System.nanoTime()
        if (remainingNanos <= 0L) {
            activePin = null
            return@synchronized null
        }
        val remainingSecs = ((remainingNanos + NANOS_PER_SECOND - 1L) / NANOS_PER_SECOND)
            .coerceAtLeast(1L)
        current.pin to remainingSecs
    }

    fun start(port: Int, scope: CoroutineScope): Int = synchronized(lifecycleLock) {
        stopLocked()

        val sslContext = tlsIdentity.createServerSslContext()
        val socket = (sslContext.serverSocketFactory.createServerSocket() as SSLServerSocket).apply {
            reuseAddress = true
            sslParameters = sslParameters.apply {
                wantClientAuth = true
                applicationProtocols = arrayOf("http/1.1")
            }
            wantClientAuth = true
            bind(InetSocketAddress(port), 64)
        }

        serverSocket = socket
        _boundPort = socket.localPort

        val supervisor = SupervisorJob(scope.coroutineContext[Job])
        val acceptScope = CoroutineScope(scope.coroutineContext + supervisor + Dispatchers.IO)
        serverJob = supervisor

        acceptScope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                awaitCancellation()
            } finally {
                runCatching { socket.close() }
            }
        }

        acceptScope.launch {
            while (isActive && !socket.isClosed) {
                val clientSocket = try {
                    socket.accept() as SSLSocket
                } catch (_: IOException) {
                    if (socket.isClosed || !isActive) break else continue
                }

                acceptScope.launch {
                    handleConnection(clientSocket)
                }
            }
        }

        _boundPort
    }

    fun stop() = synchronized(lifecycleLock) {
        stopLocked()
    }

    private fun stopLocked() {
        val job = serverJob
        serverJob = null
        job?.cancel()

        val sock = serverSocket
        serverSocket = null
        _boundPort = -1
        try {
            sock?.close()
        } catch (_: Exception) {
            // Best-effort close
        }
    }

    private fun handleConnection(sslSocket: SSLSocket) {
        sslSocket.use { socket ->
            try {
                socket.tcpNoDelay = true
                socket.soTimeout = SOCKET_READ_TIMEOUT_MS
                runCatching {
                    val params = socket.sslParameters
                    params.applicationProtocols = arrayOf("http/1.1")
                    socket.sslParameters = params
                }

                val input = BufferedInputStream(socket.inputStream, IO_BUFFER_SIZE)
                val output = BufferedOutputStream(socket.outputStream, IO_BUFFER_SIZE)

                // CRITICAL TLS 1.3 ORDERING:
                // Read HTTP request line and headers FIRST so the client's TLS 1.3 Certificate +
                // Finished flight is guaranteed processed before inspecting peerCertificates.
                val head = try {
                    readHttpHead(input)
                } catch (e: HttpError) {
                    writeErrorResponse(output, e.statusCode, e.reason, e.errorMessage)
                    return
                } catch (_: IOException) {
                    return
                } ?: return

                val peerFingerprint = extractPeerFingerprint(socket)
                val remoteIp = (socket.remoteSocketAddress as? InetSocketAddress)?.address?.hostAddress

                try {
                    processRequest(head, peerFingerprint, remoteIp, input, output)
                } catch (e: HttpError) {
                    writeErrorResponse(output, e.statusCode, e.reason, e.errorMessage)
                } catch (e: StoreException) {
                    val mapped = mapStoreException(e)
                    writeErrorResponse(output, mapped.statusCode, mapped.reason, mapped.errorMessage)
                } catch (e: SerializationException) {
                    writeErrorResponse(output, 400, "Bad Request", "Invalid JSON body: ${e.message}")
                } catch (e: Exception) {
                    writeErrorResponse(output, 500, "Internal Server Error", e.message ?: "Internal server error")
                }
            } catch (_: IOException) {
                // Client disconnected or TLS handshake aborted
            }
        }
    }

    private fun processRequest(
        head: HttpRequestHead,
        peerFingerprint: String?,
        remoteIp: String?,
        input: BufferedInputStream,
        output: BufferedOutputStream
    ) {
        val route = matchRoute(head.method, head.path)

        // Check peer trust & policy BEFORE reading any request body!
        var trustedPeer: TrustedPeer? = null
        if (route.requiresTrust) {
            if (peerFingerprint == null) {
                throw HttpError(403, "Forbidden", "client TLS certificate required")
            }
            val peer = configRepo.findTrustedByFingerprint(peerFingerprint)
                ?: throw HttpError(403, "Forbidden", "untrusted peer certificate")
            val cfg = configRepo.snapshot()
            if (route.requiresAutoAccept && !cfg.autoAccept) {
                throw HttpError(403, "Forbidden", "auto-accept is disabled")
            }
            if (route is Route.ClipboardRoute && (!cfg.clipboardSyncEnabled || !peer.clipboardSync)) {
                throw HttpError(403, "Forbidden", "clipboard sync disabled")
            }
            trustedPeer = peer
        }

        // Fail fast on missing required chunk header before buffering a 4 MiB body.
        var expectedChunkSha256: String? = null
        if (route is Route.UploadChunkRoute) {
            val shaHeader = head.headers["x-chunk-sha256"]?.trim().orEmpty()
            if (shaHeader.isEmpty()) {
                throw HttpError(400, "Bad Request", "missing X-Chunk-Sha256 header")
            }
            expectedChunkSha256 = shaHeader
        }

        // Validate Content-Length & Transfer-Encoding BEFORE reading request body.
        val transferEncoding = head.headers["transfer-encoding"]?.lowercase(Locale.US)
        val isChunked = transferEncoding?.contains("chunked") == true
        val contentLengthHeader = head.headers["content-length"]
        val contentLength: Long? = if (contentLengthHeader != null) {
            val parsed = contentLengthHeader.trim().toLongOrNull()
            if (parsed == null || parsed < 0L) {
                throw HttpError(400, "Bad Request", "invalid Content-Length header")
            }
            if (parsed > route.maxBodyBytes.toLong()) {
                throw HttpError(
                    413,
                    "Payload Too Large",
                    "request body size $parsed exceeds maximum ${route.maxBodyBytes} bytes"
                )
            }
            parsed
        } else {
            null
        }

        // Honor HTTP/1.1 Expect: 100-continue ONLY after auth and size checks pass.
        val expectHeader = head.headers["expect"]?.trim()
        if (expectHeader != null &&
            expectHeader.equals("100-continue", ignoreCase = true) &&
            (isChunked || (contentLength != null && contentLength > 0L))
        ) {
            output.write(CONTINUE_RESPONSE_BYTES)
            output.flush()
        }

        val bodyBytes = when {
            isChunked -> readChunkedBody(input, route.maxBodyBytes)
            contentLength != null -> readExactBody(input, contentLength.toInt())
            else -> ByteArray(0)
        }

        when (route) {
            Route.PairRequestRoute -> handlePairRequest(bodyBytes, peerFingerprint, remoteIp, output)
            Route.PairConfirmRoute -> handlePairConfirm(output)
            Route.TransferInitRoute -> handleTransferInit(bodyBytes, output)
            is Route.UploadChunkRoute -> handleUploadChunk(
                route.transferId,
                route.chunkIndex,
                expectedChunkSha256!!,
                bodyBytes,
                output
            )

            is Route.TransferCompleteRoute -> handleTransferComplete(
                route.transferId,
                bodyBytes,
                trustedPeer!!,
                output
            )

            Route.ClipboardRoute -> handleClipboard(bodyBytes, trustedPeer!!, output)
        }
    }

    private fun handlePairRequest(
        bodyBytes: ByteArray,
        peerFingerprint: String?,
        remoteIp: String?,
        output: OutputStream
    ) {
        val req = ProtocolJson.decodeFromString<PairRequest>(bodyBytes.toString(Charsets.UTF_8))
        if (req.deviceId.isBlank()) {
            throw HttpError(400, "Bad Request", "device_id cannot be empty")
        }
        if (!isValidSha256Hex(req.certFingerprint)) {
            throw HttpError(400, "Bad Request", "cert_fingerprint must be a 64-character hex SHA-256 digest")
        }
        val reqFp = req.certFingerprint.lowercase(Locale.US)
        if (peerFingerprint != null && peerFingerprint != reqFp) {
            throw HttpError(
                400,
                "Bad Request",
                "request cert_fingerprint does not match client TLS certificate"
            )
        }

        verifyAndConsumePin(req.pin)

        val trusted = TrustedPeer(
            deviceId = req.deviceId,
            alias = req.alias,
            platform = req.platform,
            certFingerprint = reqFp,
            clipboardSync = true,
            lastIp = remoteIp,
            lastPort = null
        )
        val updatedCfg = configRepo.upsertTrustedPeer(trusted)
        onEvent(ServerEvent.PeerPaired(trusted))

        val resp = PairResponse(
            accepted = true,
            deviceId = updatedCfg.deviceId,
            alias = updatedCfg.alias,
            platform = PLATFORM_ANDROID,
            certFingerprint = tlsIdentity.fingerprintSha256
        )
        writeJsonResponse(output, 200, "OK", ProtocolJson.encodeToString(resp))
    }

    private fun handlePairConfirm(output: OutputStream) {
        val cfg = configRepo.snapshot()
        val resp = PairResponse(
            accepted = true,
            deviceId = cfg.deviceId,
            alias = cfg.alias,
            platform = PLATFORM_ANDROID,
            certFingerprint = tlsIdentity.fingerprintSha256
        )
        writeJsonResponse(output, 200, "OK", ProtocolJson.encodeToString(resp))
    }

    private fun handleTransferInit(bodyBytes: ByteArray, output: OutputStream) {
        val req = ProtocolJson.decodeFromString<TransferInitRequest>(bodyBytes.toString(Charsets.UTF_8))
        val resp = transferStore.initTransfer(req)

        synchronized(transfersLock) {
            activeTransfers[req.transferId] = ActiveTransferMeta(
                fileName = req.fileName,
                fileSize = req.fileSize,
                chunkSize = req.chunkSize,
                completedChunks = resp.completedChunks.toMutableSet()
            )
        }

        writeJsonResponse(output, 200, "OK", ProtocolJson.encodeToString(resp))
    }

    private fun handleUploadChunk(
        transferId: String,
        chunkIndex: Long,
        expectedSha256: String,
        bodyBytes: ByteArray,
        output: OutputStream
    ) {
        transferStore.writeChunk(transferId, chunkIndex, bodyBytes, expectedSha256)

        val progressEvent = synchronized(transfersLock) {
            activeTransfers[transferId]?.let { meta ->
                meta.completedChunks.add(chunkIndex)
                ServerEvent.TransferProgress(
                    transferId = transferId,
                    fileName = meta.fileName,
                    bytesReceived = meta.bytesReceived(),
                    totalBytes = meta.fileSize
                )
            }
        }
        if (progressEvent != null) {
            onEvent(progressEvent)
        }

        writeJsonResponse(output, 200, "OK", ProtocolJson.encodeToString(OkBody(ok = true)))
    }

    private fun handleTransferComplete(
        transferId: String,
        bodyBytes: ByteArray,
        trustedPeer: TrustedPeer,
        output: OutputStream
    ) {
        val req = if (bodyBytes.isEmpty()) {
            TransferCompleteRequest(fileSha256 = null)
        } else {
            ProtocolJson.decodeFromString<TransferCompleteRequest>(bodyBytes.toString(Charsets.UTF_8))
        }

        val savedPath = transferStore.completeTransfer(transferId, req.fileSha256)
        val meta = synchronized(transfersLock) {
            activeTransfers.remove(transferId)
        }

        val fileName = meta?.fileName ?: savedPath.name
        val fileSize = meta?.fileSize ?: savedPath.length()

        onEvent(
            ServerEvent.FileReceived(
                transferId = transferId,
                fileName = fileName,
                savedPath = savedPath,
                fileSize = fileSize,
                peerAlias = trustedPeer.alias
            )
        )

        val resp = TransferCompleteResponse(savedPath = savedPath.absolutePath)
        writeJsonResponse(output, 200, "OK", ProtocolJson.encodeToString(resp))
    }

    private fun handleClipboard(
        bodyBytes: ByteArray,
        trustedPeer: TrustedPeer,
        output: OutputStream
    ) {
        if (bodyBytes.size > MAX_CLIPBOARD_BODY_BYTES) {
            throw HttpError(413, "Payload Too Large", "clipboard request exceeds maximum body size")
        }

        val event = ProtocolJson.decodeFromString<ClipboardEvent>(bodyBytes.toString(Charsets.UTF_8))
        val decoded = try {
            Base64.getDecoder().decode(event.payloadBase64)
        } catch (e: IllegalArgumentException) {
            throw HttpError(400, "Bad Request", "invalid base64 payload: ${e.message}")
        }

        if (decoded.size > ProtocolConstants.MAX_CLIPBOARD_IMAGE_BYTES) {
            throw HttpError(
                413,
                "Payload Too Large",
                "clipboard payload size ${decoded.size} exceeds maximum ${ProtocolConstants.MAX_CLIPBOARD_IMAGE_BYTES} bytes"
            )
        }

        onEvent(ServerEvent.ClipboardReceived(event = event, peerAlias = trustedPeer.alias))
        writeJsonResponse(output, 200, "OK", ProtocolJson.encodeToString(OkBody(ok = true)))
    }

    private fun verifyAndConsumePin(candidatePin: String) = synchronized(pinLock) {
        val current = activePin
            ?: throw HttpError(401, "Unauthorized", "no active pairing PIN")
        if (System.nanoTime() > current.expiresAtNanos) {
            activePin = null
            throw HttpError(401, "Unauthorized", "pairing PIN expired")
        }
        val expectedBytes = current.pin.toByteArray(Charsets.UTF_8)
        val candidateBytes = candidatePin.trim().toByteArray(Charsets.UTF_8)
        if (!MessageDigest.isEqual(expectedBytes, candidateBytes)) {
            throw HttpError(401, "Unauthorized", "invalid pairing PIN")
        }
        activePin = null
    }

    private fun extractPeerFingerprint(socket: SSLSocket): String? {
        return try {
            val certs = socket.session.peerCertificates
            val leaf = certs.firstOrNull() as? X509Certificate ?: return null
            TlsIdentity.certFingerprintSha256(leaf)
        } catch (_: SSLPeerUnverifiedException) {
            null
        } catch (_: Exception) {
            null
        }
    }

    private fun matchRoute(method: String, rawPath: String): Route {
        val path = rawPath.substringBefore('?')
        val upperMethod = method.uppercase(Locale.US)

        when (path) {
            "/api/v1/pair/request" -> {
                if (upperMethod == "POST") return Route.PairRequestRoute
                throw HttpError(405, "Method Not Allowed", "expected POST")
            }

            "/api/v1/pair/confirm" -> {
                if (upperMethod == "POST") return Route.PairConfirmRoute
                throw HttpError(405, "Method Not Allowed", "expected POST")
            }

            "/api/v1/transfers/init" -> {
                if (upperMethod == "POST") return Route.TransferInitRoute
                throw HttpError(405, "Method Not Allowed", "expected POST")
            }

            "/api/v1/clipboard" -> {
                if (upperMethod == "POST") return Route.ClipboardRoute
                throw HttpError(405, "Method Not Allowed", "expected POST")
            }
        }

        val segments = path.split('/')
        // Expected: ["", "api", "v1", "transfers", "<id>", "chunks", "<index>"]
        if (segments.size == 7 &&
            segments[0].isEmpty() &&
            segments[1] == "api" &&
            segments[2] == "v1" &&
            segments[3] == "transfers" &&
            segments[5] == "chunks"
        ) {
            if (upperMethod != "PUT") {
                throw HttpError(405, "Method Not Allowed", "expected PUT")
            }
            val transferId = percentDecodeSegment(segments[4])
            val indexStr = percentDecodeSegment(segments[6])
            val chunkIndex = indexStr.toLongOrNull()
                ?: throw HttpError(400, "Bad Request", "invalid chunk index: $indexStr")
            if (chunkIndex < 0L) {
                throw HttpError(400, "Bad Request", "chunk index must be non-negative")
            }
            return Route.UploadChunkRoute(transferId = transferId, chunkIndex = chunkIndex)
        }

        // Expected: ["", "api", "v1", "transfers", "<id>", "complete"]
        if (segments.size == 6 &&
            segments[0].isEmpty() &&
            segments[1] == "api" &&
            segments[2] == "v1" &&
            segments[3] == "transfers" &&
            segments[5] == "complete"
        ) {
            if (upperMethod != "POST") {
                throw HttpError(405, "Method Not Allowed", "expected POST")
            }
            val transferId = percentDecodeSegment(segments[4])
            return Route.TransferCompleteRoute(transferId = transferId)
        }

        throw HttpError(404, "Not Found", "route not found: $path")
    }

    private data class HttpRequestHead(
        val method: String,
        val path: String,
        val headers: Map<String, String>
    )

    private fun readHttpHead(input: InputStream): HttpRequestHead? {
        val remainingBudget = intArrayOf(MAX_HEADER_BYTES)
        val requestLine = readHeaderLine(input, remainingBudget) ?: return null
        if (requestLine.isEmpty()) {
            throw HttpError(400, "Bad Request", "empty request line")
        }

        val parts = requestLine.split(' ')
        if (parts.size != 3) {
            throw HttpError(400, "Bad Request", "malformed HTTP request line")
        }
        val method = parts[0]
        val target = parts[1]
        val version = parts[2]
        if (method.isEmpty() || target.isEmpty() || !version.startsWith("HTTP/")) {
            throw HttpError(400, "Bad Request", "malformed HTTP request line")
        }

        val normalizedPath = if (target.startsWith("/")) {
            target
        } else {
            val schemeIdx = target.indexOf("://")
            if (schemeIdx > 0) {
                val pathStart = target.indexOf('/', schemeIdx + 3)
                if (pathStart >= 0) target.substring(pathStart) else "/"
            } else {
                throw HttpError(400, "Bad Request", "invalid request target")
            }
        }

        val headers = LinkedHashMap<String, String>()
        while (true) {
            val line = readHeaderLine(input, remainingBudget)
                ?: throw HttpError(400, "Bad Request", "unexpected EOF in headers")
            if (line.isEmpty()) break

            val colonIdx = line.indexOf(':')
            if (colonIdx <= 0) {
                throw HttpError(400, "Bad Request", "malformed HTTP header")
            }
            val key = line.substring(0, colonIdx).trim().lowercase(Locale.US)
            val value = line.substring(colonIdx + 1).trim()
            if (key == "content-length" && headers.containsKey(key) && headers[key] != value) {
                throw HttpError(400, "Bad Request", "conflicting Content-Length headers")
            }
            val prev = headers[key]
            headers[key] = if (prev == null || key == "content-length") value else "$prev, $value"
        }

        return HttpRequestHead(method = method, path = normalizedPath, headers = headers)
    }

    private fun readHeaderLine(input: InputStream, remainingBudget: IntArray): String? {
        val lineBuf = ByteArrayOutputStream(128)
        while (true) {
            val b = input.read()
            if (b == -1) {
                return if (lineBuf.size() == 0) {
                    null
                } else {
                    String(lineBuf.toByteArray(), Charsets.ISO_8859_1)
                }
            }
            remainingBudget[0]--
            if (remainingBudget[0] < 0) {
                throw HttpError(431, "Request Header Fields Too Large", "HTTP header block too large")
            }
            if (b == '\n'.code) {
                val raw = lineBuf.toByteArray()
                val len = if (raw.isNotEmpty() && raw[raw.size - 1] == '\r'.code.toByte()) {
                    raw.size - 1
                } else {
                    raw.size
                }
                return String(raw, 0, len, Charsets.ISO_8859_1)
            }
            lineBuf.write(b)
        }
    }

    private fun readExactBody(input: InputStream, length: Int): ByteArray {
        if (length == 0) return ByteArray(0)
        val out = ByteArray(length)
        var offset = 0
        while (offset < length) {
            val n = input.read(out, offset, length - offset)
            if (n == -1) {
                throw HttpError(400, "Bad Request", "unexpected EOF while reading request body")
            }
            offset += n
        }
        return out
    }

    private fun readChunkedBody(input: InputStream, maxBodyBytes: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val copyBuf = ByteArray(8192)
        var totalRead = 0L

        while (true) {
            val sizeLine = readHeaderLine(input, intArrayOf(MAX_CHUNK_LINE_BYTES))
                ?: throw HttpError(400, "Bad Request", "unexpected EOF in chunked body")
            val sizeToken = sizeLine.substringBefore(';').trim()
            val chunkSize = sizeToken.toLongOrNull(16)
                ?: throw HttpError(400, "Bad Request", "invalid chunk size: $sizeToken")
            if (chunkSize < 0L) {
                throw HttpError(400, "Bad Request", "negative chunk size")
            }
            if (chunkSize == 0L) {
                // Consume optional trailing headers until blank line
                val trailerBudget = intArrayOf(MAX_HEADER_BYTES)
                while (true) {
                    val trailer = readHeaderLine(input, trailerBudget) ?: break
                    if (trailer.isEmpty()) break
                }
                return out.toByteArray()
            }

            val remainingCapacity = maxBodyBytes.toLong() - totalRead
            if (chunkSize > remainingCapacity) {
                throw HttpError(
                    413,
                    "Payload Too Large",
                    "chunked request body exceeds maximum $maxBodyBytes bytes"
                )
            }

            var remaining = chunkSize
            while (remaining > 0L) {
                val toRead = minOf(remaining, copyBuf.size.toLong()).toInt()
                val n = input.read(copyBuf, 0, toRead)
                if (n == -1) {
                    throw HttpError(400, "Bad Request", "unexpected EOF inside chunk data")
                }
                out.write(copyBuf, 0, n)
                remaining -= n.toLong()
                totalRead += n.toLong()
            }

            val crlf = readHeaderLine(input, intArrayOf(16))
                ?: throw HttpError(400, "Bad Request", "unexpected EOF after chunk data")
            if (crlf.isNotEmpty()) {
                throw HttpError(400, "Bad Request", "missing CRLF after chunk data")
            }
        }
    }

    private fun mapStoreException(err: StoreException): HttpError {
        return when (err) {
            is InvalidPathException,
            is MetadataMismatchException,
            is ChunkHashMismatchException,
            is FileHashMismatchException,
            is InvalidChunkIndexException,
            is IncompleteTransferException -> HttpError(400, "Bad Request", err.message ?: "Bad request")

            is TransferNotFoundException -> HttpError(404, "Not Found", err.message ?: "Transfer not found")
            is InsufficientSpaceException -> HttpError(
                507,
                "Insufficient Storage",
                err.message ?: "Insufficient storage"
            )
        }
    }

    private fun writeErrorResponse(output: OutputStream, statusCode: Int, reason: String, message: String) {
        val json = ProtocolJson.encodeToString(ErrorBody(error = message))
        writeJsonResponse(output, statusCode, reason, json)
    }

    private fun writeJsonResponse(output: OutputStream, statusCode: Int, reason: String, jsonBody: String) {
        val bodyBytes = jsonBody.toByteArray(Charsets.UTF_8)
        val header = buildString {
            append("HTTP/1.1 ").append(statusCode).append(' ').append(reason).append("\r\n")
            append("Content-Type: application/json; charset=utf-8\r\n")
            append("Content-Length: ").append(bodyBytes.size).append("\r\n")
            append("Connection: close\r\n")
            append("\r\n")
        }
        output.write(header.toByteArray(Charsets.ISO_8859_1))
        output.write(bodyBytes)
        output.flush()
    }

    companion object {
        const val PAIR_PIN_TTL_SECS: Long = 120L
        const val MAX_CONTROL_BODY_BYTES: Int = 1 * 1024 * 1024
        const val MAX_CHUNK_BODY_BYTES: Int = 8 * 1024 * 1024
        const val MAX_CLIPBOARD_BODY_BYTES: Int = 28 * 1024 * 1024
        private const val MAX_HEADER_BYTES: Int = 64 * 1024
        private const val MAX_CHUNK_LINE_BYTES: Int = 4096
        private const val IO_BUFFER_SIZE: Int = 16 * 1024
        private const val SOCKET_READ_TIMEOUT_MS: Int = 30_000
        private const val NANOS_PER_SECOND: Long = 1_000_000_000L
        private const val PLATFORM_ANDROID = "android"
        private val CONTINUE_RESPONSE_BYTES = "HTTP/1.1 100 Continue\r\n\r\n".toByteArray(Charsets.ISO_8859_1)

        private fun isValidSha256Hex(fp: String): Boolean {
            if (fp.length != 64) return false
            return fp.all { c ->
                c in '0'..'9' || c in 'a'..'f' || c in 'A'..'F'
            }
        }

        private fun percentDecodeSegment(raw: String): String {
            if (!raw.contains('%')) return raw
            val out = ByteArrayOutputStream(raw.length)
            var i = 0
            while (i < raw.length) {
                val ch = raw[i]
                if (ch == '%' && i + 2 < raw.length) {
                    val hex = raw.substring(i + 1, i + 3).toIntOrNull(16)
                    if (hex != null) {
                        out.write(hex)
                        i += 3
                        continue
                    }
                }
                val bytes = ch.toString().toByteArray(Charsets.UTF_8)
                out.write(bytes)
                i++
            }
            return String(out.toByteArray(), Charsets.UTF_8)
        }
    }
}

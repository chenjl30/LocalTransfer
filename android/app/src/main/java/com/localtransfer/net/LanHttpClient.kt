package com.localtransfer.net

import com.localtransfer.crypto.TlsIdentity
import com.localtransfer.protocol.ClipboardEvent
import com.localtransfer.protocol.PairRequest
import com.localtransfer.protocol.PairResponse
import com.localtransfer.protocol.ProtocolConstants
import com.localtransfer.protocol.ProtocolJson
import com.localtransfer.protocol.TransferCompleteRequest
import com.localtransfer.protocol.TransferInitRequest
import com.localtransfer.protocol.TransferInitResponse
import com.localtransfer.protocol.TransferState
import com.localtransfer.storage.TransferHashing
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Pure-JVM random-access data source for chunked file transfers.
 * Enables zero-copy streaming from both java.io.File and Android ParcelFileDescriptor FileChannel.
 */
interface ChunkDataSource : Closeable {
    val fileName: String
    val fileSize: Long
    fun readAt(offset: Long, length: Int): ByteArray
    fun sha256Hex(): String
    fun quickFingerprint(): String
    override fun close() {}
}

class FileChunkDataSource(private val file: File) : ChunkDataSource {
    override val fileName: String = file.name.ifEmpty {
        throw IOException("File has empty name: ${file.absolutePath}")
    }

    override val fileSize: Long = run {
        if (!file.isFile) {
            throw IOException("File does not exist or is not a regular file: ${file.absolutePath}")
        }
        file.length()
    }

    override fun readAt(offset: Long, length: Int): ByteArray {
        val buf = ByteArray(length)
        RandomAccessFile(file, "r").use { raf ->
            raf.seek(offset)
            raf.readFully(buf)
        }
        return buf
    }

    override fun sha256Hex(): String = TransferHashing.sha256FileHex(file)

    override fun quickFingerprint(): String = TransferHashing.computeQuickFingerprint(file)
}

class TransferControl {
    private enum class ControlState { ACTIVE, PAUSED, CANCELLED }

    private val state = MutableStateFlow(ControlState.ACTIVE)

    fun pause() {
        state.update { current ->
            if (current == ControlState.CANCELLED) ControlState.CANCELLED else ControlState.PAUSED
        }
    }

    fun resume() {
        state.update { current ->
            if (current == ControlState.CANCELLED) ControlState.CANCELLED else ControlState.ACTIVE
        }
    }

    fun cancel() {
        state.value = ControlState.CANCELLED
    }

    fun isPaused(): Boolean = state.value == ControlState.PAUSED

    fun isCancelled(): Boolean = state.value == ControlState.CANCELLED

    suspend fun awaitIfPaused(): Boolean {
        val resolved = state.first { it != ControlState.PAUSED }
        return resolved == ControlState.ACTIVE
    }

    internal suspend fun awaitCancelled() {
        state.first { it == ControlState.CANCELLED }
    }
}

data class SendProgress(
    val transferId: String,
    val fileName: String,
    val bytesSent: Long,
    val totalBytes: Long,
    val state: TransferState
)

sealed class ClientException(message: String, cause: Throwable? = null) : Exception(message, cause) {
    class CancelledException(message: String = "Transfer cancelled") : ClientException(message)
    class HttpStatusException(val code: Int, val body: String) :
        ClientException("Server returned HTTP $code: $body")

    class NetworkException(message: String, cause: Throwable? = null) : ClientException(message, cause)
}

class LanHttpClient(private val identity: TlsIdentity) {

    private data class HttpResponse(
        val code: Int,
        val isSuccessful: Boolean,
        val body: String
    )

    private data class FileMeta(
        val fileName: String,
        val fileSize: Long,
        val quickFp: String
    )

    suspend fun pair(host: String, port: Int, req: PairRequest): PairResponse {
        val client = buildClient(expectedServerFp = null)
        try {
            val url = "${baseUrl(host, port)}/api/v1/pair/request"
            val body = ProtocolJson.encodeToString(req).toRequestBody(JSON_MEDIA_TYPE)
            val request = Request.Builder()
                .url(url)
                .post(body)
                .build()

            val response = executeCancellable(client, request)
            if (!response.isSuccessful) {
                throw ClientException.HttpStatusException(response.code, response.body)
            }
            return try {
                ProtocolJson.decodeFromString<PairResponse>(response.body)
            } catch (e: SerializationException) {
                throw ClientException.NetworkException("Invalid pair response JSON: ${e.message}", e)
            }
        } finally {
            closeClient(client)
        }
    }

    suspend fun sendFile(
        host: String,
        port: Int,
        expectedServerFp: String,
        file: File,
        relativePath: String,
        control: TransferControl = TransferControl(),
        onProgress: (SendProgress) -> Unit = {}
    ): String {
        if (!control.awaitIfPaused()) {
            throw ClientException.CancelledException()
        }

        val source = withContext(Dispatchers.IO) {
            try {
                FileChunkDataSource(file)
            } catch (e: IOException) {
                throw ClientException.NetworkException(
                    e.message ?: "Failed to open file: ${file.absolutePath}",
                    e
                )
            }
        }
        return source.use {
            sendDataSource(
                host = host,
                port = port,
                expectedServerFp = expectedServerFp,
                source = it,
                relativePath = relativePath,
                control = control,
                onProgress = onProgress
            )
        }
    }

    suspend fun sendDataSource(
        host: String,
        port: Int,
        expectedServerFp: String,
        source: ChunkDataSource,
        relativePath: String,
        control: TransferControl = TransferControl(),
        onProgress: (SendProgress) -> Unit = {}
    ): String {
        if (!control.awaitIfPaused()) {
            throw ClientException.CancelledException()
        }

        val fileMeta = withContext(Dispatchers.IO) {
            val name = source.fileName.ifEmpty {
                throw ClientException.NetworkException("Data source has empty file name")
            }
            val size = source.fileSize
            if (size < 0L) {
                throw ClientException.NetworkException("Data source has negative file size: $size")
            }
            val fp = try {
                source.quickFingerprint()
            } catch (e: IOException) {
                throw ClientException.NetworkException("Failed to fingerprint file: ${e.message}", e)
            }
            FileMeta(fileName = name, fileSize = size, quickFp = fp)
        }

        val fileName = fileMeta.fileName
        val fileSize = fileMeta.fileSize
        val transferId = TransferHashing.computeTransferId(fileName, fileSize, fileMeta.quickFp)
        val normalizedRel = if (relativePath.isBlank()) fileName else relativePath.replace('\\', '/')
        val totalChunks = if (fileSize == 0L) {
            0L
        } else {
            (fileSize - 1L) / ProtocolConstants.CHUNK_SIZE + 1L
        }

        val base = baseUrl(host, port)
        val client = buildClient(expectedServerFp = expectedServerFp)

        try {
            val initReq = TransferInitRequest(
                transferId = transferId,
                fileName = fileName,
                relativePath = normalizedRel,
                fileSize = fileSize,
                chunkSize = ProtocolConstants.CHUNK_SIZE,
                totalChunks = totalChunks,
                fileSha256 = null
            )
            val initHttpReq = Request.Builder()
                .url("$base/api/v1/transfers/init")
                .post(ProtocolJson.encodeToString(initReq).toRequestBody(JSON_MEDIA_TYPE))
                .build()

            val initHttpResp = executeCancellable(client, initHttpReq)
            if (!initHttpResp.isSuccessful) {
                throw ClientException.HttpStatusException(initHttpResp.code, initHttpResp.body)
            }
            val initResp: TransferInitResponse = try {
                ProtocolJson.decodeFromString<TransferInitResponse>(initHttpResp.body)
            } catch (e: SerializationException) {
                throw ClientException.NetworkException("Invalid init response JSON: ${e.message}", e)
            }

            if (!initResp.accepted) {
                throw ClientException.HttpStatusException(403, "Transfer rejected by peer")
            }

            val completedSet = initResp.completedChunks.toHashSet()
            var initialBytes = 0L
            for (index in completedSet) {
                if (index in 0L until totalChunks) {
                    val offset = index * ProtocolConstants.CHUNK_SIZE
                    val len = minOf(fileSize - offset, ProtocolConstants.CHUNK_SIZE)
                    initialBytes = (initialBytes + len).coerceAtMost(fileSize)
                }
            }
            val bytesSent = AtomicLong(initialBytes)

            onProgress(
                SendProgress(
                    transferId = transferId,
                    fileName = fileName,
                    bytesSent = bytesSent.get(),
                    totalBytes = fileSize,
                    state = TransferState.ACTIVE
                )
            )

            val remainingChunks = (0L until totalChunks).filter { it !in completedSet }
            if (remainingChunks.isNotEmpty()) {
                val semaphore = Semaphore(DEFAULT_CHUNK_CONCURRENCY)
                val firstError = AtomicReference<ClientException?>(null)

                coroutineScope {
                    val uploadsJob = Job(coroutineContext[Job])
                    val uploadScope = CoroutineScope(coroutineContext + uploadsJob)
                    val watcher = launch {
                        control.awaitCancelled()
                        uploadsJob.cancel(CancellationException("Transfer cancelled"))
                    }
                    val launchedJobs = ArrayList<Job>(remainingChunks.size)

                    try {
                        for (chunkIndex in remainingChunks) {
                            if (firstError.get() != null || control.isCancelled()) break

                            if (control.isPaused()) {
                                onProgress(
                                    SendProgress(
                                        transferId = transferId,
                                        fileName = fileName,
                                        bytesSent = bytesSent.get(),
                                        totalBytes = fileSize,
                                        state = TransferState.PAUSED
                                    )
                                )
                            }
                            if (!control.awaitIfPaused()) {
                                uploadsJob.cancel(CancellationException("Transfer cancelled"))
                                break
                            }

                            semaphore.acquire()
                            if (firstError.get() != null || !control.awaitIfPaused()) {
                                semaphore.release()
                                if (control.isCancelled()) {
                                    uploadsJob.cancel(CancellationException("Transfer cancelled"))
                                }
                                break
                            }

                            val job = try {
                                uploadScope.launch(Dispatchers.IO) {
                                    try {
                                        if (!control.awaitIfPaused()) {
                                            uploadsJob.cancel(CancellationException("Transfer cancelled"))
                                            return@launch
                                        }

                                        val offset = chunkIndex * ProtocolConstants.CHUNK_SIZE
                                        val chunkLen = minOf(fileSize - offset, ProtocolConstants.CHUNK_SIZE).toInt()
                                        val chunkData = source.readAt(offset, chunkLen)
                                        val chunkSha256 = TransferHashing.sha256Hex(chunkData)

                                        if (!control.awaitIfPaused()) {
                                            uploadsJob.cancel(CancellationException("Transfer cancelled"))
                                            return@launch
                                        }

                                        val chunkReq = Request.Builder()
                                            .url("$base/api/v1/transfers/$transferId/chunks/$chunkIndex")
                                            .header("X-Chunk-Sha256", chunkSha256)
                                            .put(chunkData.toRequestBody(OCTET_STREAM_MEDIA_TYPE))
                                            .build()

                                        val chunkResp = executeCancellable(client, chunkReq)
                                        if (!chunkResp.isSuccessful) {
                                            val err = ClientException.HttpStatusException(
                                                chunkResp.code,
                                                chunkResp.body
                                            )
                                            firstError.compareAndSet(null, err)
                                            uploadsJob.cancel(CancellationException("Chunk upload failed"))
                                            return@launch
                                        }

                                        val updatedSent = bytesSent.addAndGet(chunkLen.toLong()).coerceAtMost(fileSize)
                                        onProgress(
                                            SendProgress(
                                                transferId = transferId,
                                                fileName = fileName,
                                                bytesSent = updatedSent,
                                                totalBytes = fileSize,
                                                state = TransferState.ACTIVE
                                            )
                                        )
                                        if (control.isCancelled()) {
                                            uploadsJob.cancel(CancellationException("Transfer cancelled"))
                                        }
                                    } catch (e: CancellationException) {
                                        throw e
                                    } catch (e: ClientException) {
                                        if (!control.isCancelled()) {
                                            firstError.compareAndSet(null, e)
                                            uploadsJob.cancel(CancellationException("Chunk upload failed"))
                                        }
                                    } catch (e: IOException) {
                                        if (!control.isCancelled()) {
                                            firstError.compareAndSet(
                                                null,
                                                ClientException.NetworkException(
                                                    "Chunk $chunkIndex failed: ${e.message}",
                                                    e
                                                )
                                            )
                                            uploadsJob.cancel(CancellationException("Chunk I/O error"))
                                        }
                                    }
                                }
                            } catch (t: Throwable) {
                                semaphore.release()
                                throw t
                            }
                            job.invokeOnCompletion { semaphore.release() }
                            launchedJobs.add(job)
                        }

                        for (job in launchedJobs) {
                            job.join()
                        }
                        uploadsJob.complete()
                    } finally {
                        watcher.cancel()
                        uploadsJob.cancel()
                    }
                }

                if (control.isCancelled()) {
                    onProgress(
                        SendProgress(
                            transferId = transferId,
                            fileName = fileName,
                            bytesSent = bytesSent.get(),
                            totalBytes = fileSize,
                            state = TransferState.INTERRUPTED
                        )
                    )
                    throw ClientException.CancelledException()
                }

                val recordedError = firstError.get()
                if (recordedError != null) {
                    onProgress(
                        SendProgress(
                            transferId = transferId,
                            fileName = fileName,
                            bytesSent = bytesSent.get(),
                            totalBytes = fileSize,
                            state = TransferState.FAILED
                        )
                    )
                    throw recordedError
                }
            }

            if (!control.awaitIfPaused()) {
                onProgress(
                    SendProgress(
                        transferId = transferId,
                        fileName = fileName,
                        bytesSent = bytesSent.get(),
                        totalBytes = fileSize,
                        state = TransferState.INTERRUPTED
                    )
                )
                throw ClientException.CancelledException()
            }

            val fileSha256 = try {
                withContext(Dispatchers.IO) { source.sha256Hex() }
            } catch (e: IOException) {
                throw ClientException.NetworkException("Failed to hash file: ${e.message}", e)
            }

            val completeReq = TransferCompleteRequest(fileSha256 = fileSha256)
            val completeHttpReq = Request.Builder()
                .url("$base/api/v1/transfers/$transferId/complete")
                .post(ProtocolJson.encodeToString(completeReq).toRequestBody(JSON_MEDIA_TYPE))
                .build()

            val completeResp = executeCancellable(client, completeHttpReq)
            if (!completeResp.isSuccessful) {
                throw ClientException.HttpStatusException(completeResp.code, completeResp.body)
            }

            onProgress(
                SendProgress(
                    transferId = transferId,
                    fileName = fileName,
                    bytesSent = fileSize,
                    totalBytes = fileSize,
                    state = TransferState.COMPLETED
                )
            )

            return transferId
        } finally {
            closeClient(client)
        }
    }

    suspend fun sendClipboard(
        host: String,
        port: Int,
        expectedServerFp: String,
        event: ClipboardEvent
    ) {
        val client = buildClient(expectedServerFp = expectedServerFp)
        try {
            val url = "${baseUrl(host, port)}/api/v1/clipboard"
            val body = ProtocolJson.encodeToString(event).toRequestBody(JSON_MEDIA_TYPE)
            val request = Request.Builder()
                .url(url)
                .post(body)
                .build()

            val response = executeCancellable(client, request)
            if (!response.isSuccessful) {
                throw ClientException.HttpStatusException(response.code, response.body)
            }
        } finally {
            closeClient(client)
        }
    }

    private fun buildClient(expectedServerFp: String?): OkHttpClient {
        return identity.createPinnedOkHttpClient(expectedServerFp)
            .newBuilder()
            .connectTimeout(CONNECT_TIMEOUT_SECS, TimeUnit.SECONDS)
            .readTimeout(IO_TIMEOUT_SECS, TimeUnit.SECONDS)
            .writeTimeout(IO_TIMEOUT_SECS, TimeUnit.SECONDS)
            .build()
    }

    private fun closeClient(client: OkHttpClient) {
        try {
            client.connectionPool.evictAll()
        } catch (_: Exception) {
            // Best-effort cleanup
        }
        try {
            client.dispatcher.executorService.shutdown()
        } catch (_: Exception) {
            // Best-effort cleanup
        }
    }

    private suspend fun executeCancellable(client: OkHttpClient, request: Request): HttpResponse =
        suspendCancellableCoroutine { cont ->
            val call = client.newCall(request)
            cont.invokeOnCancellation {
                runCatching { call.cancel() }
            }
            if (!cont.isActive) {
                return@suspendCancellableCoroutine
            }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (cont.isActive && !call.isCanceled()) {
                        cont.resumeWithException(
                            ClientException.NetworkException("HTTP request failed: ${e.message}", e)
                        )
                    }
                }

                override fun onResponse(call: Call, response: Response) {
                    if (!cont.isActive) {
                        runCatching { response.close() }
                        return
                    }
                    try {
                        val result = response.use {
                            HttpResponse(
                                code = it.code,
                                isSuccessful = it.isSuccessful,
                                body = readBodySafely(it)
                            )
                        }
                        if (cont.isActive) {
                            cont.resume(result)
                        }
                    } catch (e: IOException) {
                        if (cont.isActive && !call.isCanceled()) {
                            cont.resumeWithException(
                                ClientException.NetworkException("HTTP request failed: ${e.message}", e)
                            )
                        }
                    } catch (t: Throwable) {
                        if (cont.isActive) {
                            cont.resumeWithException(t)
                        }
                    }
                }
            })
        }

    private fun readBodySafely(response: Response): String {
        return try {
            response.body?.string().orEmpty()
        } catch (e: IOException) {
            if (response.isSuccessful) throw e else ""
        }
    }

    companion object {
        const val DEFAULT_CHUNK_CONCURRENCY: Int = 3
        private const val CONNECT_TIMEOUT_SECS: Long = 10L
        private const val IO_TIMEOUT_SECS: Long = 60L
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        private val OCTET_STREAM_MEDIA_TYPE = "application/octet-stream".toMediaType()

        private fun baseUrl(host: String, port: Int): String {
            val trimmed = host.trim()
            val formattedHost = if (trimmed.contains(':') && !trimmed.startsWith('[')) {
                "[$trimmed]"
            } else {
                trimmed
            }
            return "https://$formattedHost:$port"
        }
    }
}

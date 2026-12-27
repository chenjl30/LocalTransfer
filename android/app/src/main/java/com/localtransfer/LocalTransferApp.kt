package com.localtransfer

import android.app.Application
import android.content.ContentResolver
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.provider.OpenableColumns
import com.localtransfer.clipboard.ClipboardHistoryItem
import com.localtransfer.clipboard.ClipboardSyncManager
import com.localtransfer.crypto.TlsIdentity
import com.localtransfer.net.ChunkDataSource
import com.localtransfer.net.ClientException
import com.localtransfer.net.DiscoveredPeer
import com.localtransfer.net.FileChunkDataSource
import com.localtransfer.net.LanDiscovery
import com.localtransfer.net.LanHttpClient
import com.localtransfer.net.LanHttpServer
import com.localtransfer.net.SendProgress
import com.localtransfer.net.ServerEvent
import com.localtransfer.net.TransferControl
import com.localtransfer.protocol.PairRequest
import com.localtransfer.protocol.ProtocolConstants
import com.localtransfer.protocol.TransferState
import com.localtransfer.service.TransferForegroundService
import com.localtransfer.storage.AppConfig
import com.localtransfer.storage.ConfigRepository
import com.localtransfer.storage.FolderPathHelper
import com.localtransfer.storage.TargetResolution
import com.localtransfer.storage.TransferStore
import com.localtransfer.storage.TrustedPeer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.net.Inet4Address
import java.net.NetworkInterface
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

enum class TransferDirection {
    SEND,
    RECEIVE
}

data class TransferUiItem(
    val id: String,
    val fileName: String,
    val direction: TransferDirection,
    val peerAlias: String,
    val bytesTransferred: Long,
    val totalBytes: Long,
    val state: TransferState,
    val errorMessage: String? = null,
    val savedPath: String? = null,
    val createdAtMs: Long = System.currentTimeMillis()
)

data class PeerEndpoint(
    val trustedPeer: TrustedPeer,
    val ip: String,
    val port: Int
)

private sealed class SendSourceSpec {
    data class UriSource(val uri: Uri, val displayName: String, val knownSize: Long?) : SendSourceSpec()
    data class FileSource(val file: File, val relativePath: String) : SendSourceSpec()
    class OpenedSource(
        val source: ChunkDataSource,
        val relativePath: String
    ) : SendSourceSpec() {
        val closed = AtomicBoolean(false)
        fun closeOnce() {
            if (closed.compareAndSet(false, true)) {
                runCatching { source.close() }
            }
        }
    }
}

private class OutgoingTransferHandle(
    val uiId: String,
    val targetDeviceId: String,
    val sourceSpec: SendSourceSpec,
    @Volatile var control: TransferControl,
    @Volatile var job: Job? = null
)

/**
 * Zero-copy random-access ChunkDataSource backed by an Android ParcelFileDescriptor FileChannel.
 * Uses FileChannel.read(ByteBuffer, position) (64-bit pread) for thread-safe concurrent chunk reads
 * up to 10+ GiB without copying the file to app cache. Falls back to a temporary cache file only
 * when the document provider returns a non-seekable pipe/stream.
 */
internal class ChannelChunkDataSource private constructor(
    override val fileName: String,
    override val fileSize: Long,
    private val pfd: ParcelFileDescriptor,
    private val fis: FileInputStream,
    private val channel: FileChannel
) : ChunkDataSource {

    override fun readAt(offset: Long, length: Int): ByteArray {
        val out = ByteArray(length)
        readFullyAt(offset, out, length)
        return out
    }

    override fun sha256Hex(): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(STREAM_HASH_BUF_SIZE)
        val byteBuf = ByteBuffer.wrap(buf)
        var pos = 0L
        while (pos < fileSize) {
            val toRead = minOf(fileSize - pos, buf.size.toLong()).toInt()
            byteBuf.clear()
            byteBuf.limit(toRead)
            val read = readSomeAt(pos, byteBuf)
            if (read <= 0) {
                throw IOException("Unexpected EOF while hashing content URI at offset $pos / $fileSize")
            }
            digest.update(buf, 0, read)
            pos += read.toLong()
        }
        return toHexLower(digest.digest())
    }

    override fun quickFingerprint(): String {
        val digest = MessageDigest.getInstance("SHA-256")
        if (fileSize <= QUICK_FP_WINDOW * 2L) {
            val all = ByteArray(fileSize.toInt())
            readFullyAt(0L, all, all.size)
            digest.update(all)
        } else {
            val first = ByteArray(QUICK_FP_WINDOW.toInt())
            readFullyAt(0L, first, first.size)
            digest.update(first)

            val last = ByteArray(QUICK_FP_WINDOW.toInt())
            readFullyAt(fileSize - QUICK_FP_WINDOW, last, last.size)
            digest.update(last)
        }

        val sizeBe = ByteBuffer.allocate(8)
            .order(ByteOrder.BIG_ENDIAN)
            .putLong(fileSize)
            .array()
        digest.update(sizeBe)
        return toHexLower(digest.digest())
    }

    override fun close() {
        runCatching { channel.close() }
        runCatching { fis.close() }
        runCatching { pfd.close() }
    }

    private fun readFullyAt(offset: Long, dest: ByteArray, length: Int) {
        var pos = offset
        var remaining = length
        var arrOffset = 0
        while (remaining > 0) {
            val slice = ByteBuffer.wrap(dest, arrOffset, remaining)
            val n = readSomeAt(pos, slice)
            if (n <= 0) {
                throw IOException("Unexpected EOF reading URI at offset $pos (remaining=$remaining)")
            }
            pos += n.toLong()
            arrOffset += n
            remaining -= n
        }
    }

    private fun readSomeAt(offset: Long, buffer: ByteBuffer): Int {
        return channel.read(buffer, offset)
    }

    private class TempFileChunkDataSource(
        override val fileName: String,
        private val tempFile: File
    ) : ChunkDataSource {
        private val delegate = FileChunkDataSource(tempFile)
        override val fileSize: Long get() = delegate.fileSize
        override fun readAt(offset: Long, length: Int): ByteArray = delegate.readAt(offset, length)
        override fun sha256Hex(): String = delegate.sha256Hex()
        override fun quickFingerprint(): String = delegate.quickFingerprint()
        override fun close() {
            runCatching { delegate.close() }
            runCatching { tempFile.delete() }
        }
    }

    companion object {
        private const val QUICK_FP_WINDOW: Long = 64L * 1024L
        private const val STREAM_HASH_BUF_SIZE: Int = 64 * 1024
        private val HEX_CHARS = "0123456789abcdef".toCharArray()

        fun open(
            contentResolver: ContentResolver,
            cacheDir: File,
            uri: Uri,
            fileName: String,
            knownSize: Long?
        ): ChunkDataSource {
            val pfd = runCatching { contentResolver.openFileDescriptor(uri, "r") }.getOrNull()
            if (pfd != null) {
                var fis: FileInputStream? = null
                try {
                    fis = FileInputStream(pfd.fileDescriptor)
                    val channel = fis.channel
                    val resolvedSize = resolveSeekableSize(pfd, channel, knownSize)
                    if (resolvedSize != null && resolvedSize >= 0L && verifyPositionalRead(channel, resolvedSize)) {
                        return ChannelChunkDataSource(
                            fileName = fileName,
                            fileSize = resolvedSize,
                            pfd = pfd,
                            fis = fis,
                            channel = channel
                        )
                    }
                } catch (_: Exception) {
                    // Fall back to temp-file copy for virtual/non-seekable streams
                }
                runCatching { fis?.close() }
                runCatching { pfd.close() }
            }

            // Fallback for non-seekable virtual documents/pipes
            val tmpDir = File(cacheDir, "send_tmp").apply { mkdirs() }
            val tmpFile = File(tmpDir, "uri_${UUID.randomUUID()}.bin")
            try {
                val input = contentResolver.openInputStream(uri)
                    ?: throw IOException("Unable to open input stream for URI: $uri")
                input.use { src ->
                    FileOutputStream(tmpFile).use { dst ->
                        val copyBuf = ByteArray(64 * 1024)
                        while (true) {
                            val n = src.read(copyBuf)
                            if (n <= 0) break
                            dst.write(copyBuf, 0, n)
                        }
                    }
                }
                return TempFileChunkDataSource(fileName = fileName, tempFile = tmpFile)
            } catch (e: Exception) {
                runCatching { tmpFile.delete() }
                throw e
            }
        }

        private fun resolveSeekableSize(
            pfd: ParcelFileDescriptor,
            channel: FileChannel,
            knownSize: Long?
        ): Long? {
            val chanSize = runCatching { channel.size() }.getOrNull()
            val statSize = pfd.statSize
            if (chanSize != null && chanSize >= 0L) {
                if (chanSize == 0L && ((knownSize != null && knownSize > 0L) || statSize > 0L)) {
                    return null
                }
                return chanSize
            }
            if (statSize >= 0L) {
                if (statSize == 0L && knownSize != null && knownSize > 0L) {
                    return null
                }
                return statSize
            }
            if (knownSize != null && knownSize >= 0L) return knownSize
            return null
        }

        private fun verifyPositionalRead(channel: FileChannel, size: Long): Boolean {
            return try {
                val probe = ByteBuffer.allocate(1)
                val n = channel.read(probe, 0L)
                if (size == 0L) n == -1 else n > 0
            } catch (_: IOException) {
                false
            }
        }

        private fun toHexLower(bytes: ByteArray): String {
            val out = CharArray(bytes.size * 2)
            for (i in bytes.indices) {
                val v = bytes[i].toInt() and 0xFF
                out[i * 2] = HEX_CHARS[v ushr 4]
                out[i * 2 + 1] = HEX_CHARS[v and 0x0F]
            }
            return String(out)
        }
    }
}

class LocalTransferApp : Application() {

    lateinit var configRepo: ConfigRepository
        private set

    lateinit var tlsIdentity: TlsIdentity
        private set

    lateinit var lanClient: LanHttpClient
        private set

    lateinit var clipboardSyncManager: ClipboardSyncManager
        private set

    val appScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private val _config = MutableStateFlow(AppConfig())
    val config: StateFlow<AppConfig> = _config.asStateFlow()

    private val _serviceRunning = MutableStateFlow(false)
    val serviceRunning: StateFlow<Boolean> = _serviceRunning.asStateFlow()

    private val _serviceError = MutableStateFlow<String?>(null)
    val serviceError: StateFlow<String?> = _serviceError.asStateFlow()

    private val _onlinePeers = MutableStateFlow<List<DiscoveredPeer>>(emptyList())
    val onlinePeers: StateFlow<List<DiscoveredPeer>> = _onlinePeers.asStateFlow()

    private val _transfers = MutableStateFlow<List<TransferUiItem>>(emptyList())
    val transfers: StateFlow<List<TransferUiItem>> = _transfers.asStateFlow()

    private val _clipboardHistory = MutableStateFlow<List<ClipboardHistoryItem>>(emptyList())
    val clipboardHistory: StateFlow<List<ClipboardHistoryItem>> = _clipboardHistory.asStateFlow()

    private val _activePin = MutableStateFlow<Pair<String, Long>?>(null)
    val activePin: StateFlow<Pair<String, Long>?> = _activePin.asStateFlow()

    private val _autoPushClipboardOnResume = MutableStateFlow(false)
    val autoPushClipboardOnResume: StateFlow<Boolean> = _autoPushClipboardOnResume.asStateFlow()

    private val outgoingHandles = ConcurrentHashMap<String, OutgoingTransferHandle>()
    private val manualPeers = ConcurrentHashMap<String, DiscoveredPeer>()

    @Volatile
    private var attachedServer: LanHttpServer? = null

    @Volatile
    private var attachedDiscovery: LanDiscovery? = null

    @Volatile
    private var explicitlyStopped: Boolean = false

    @Volatile
    private var pinTickerJob: Job? = null

    override fun onCreate() {
        super.onCreate()

        val prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
        _autoPushClipboardOnResume.value = prefs.getBoolean(KEY_AUTO_PUSH_CLIPBOARD, false)

        val defaultAlias = Build.MODEL?.trim()?.takeIf { it.isNotEmpty() } ?: "Android"
        val configDir = File(filesDir, "localtransfer")

        configRepo = ConfigRepository(
            configDir = configDir,
            defaultSaveDir = DEFAULT_SAVE_DIR,
            defaultAlias = defaultAlias
        )
        val initialCfg = configRepo.snapshot()
        _config.value = initialCfg

        tlsIdentity = TlsIdentity.loadOrGenerate(configDir, initialCfg.deviceId)
        lanClient = LanHttpClient(tlsIdentity)
        clipboardSyncManager = ClipboardSyncManager(this)

        TransferForegroundService.ensureNotificationChannels(this)
    }

    fun currentTransferStore(): TransferStore {
        return TransferStore(File(configRepo.snapshot().saveDir))
    }

    fun setAutoPushClipboardOnResume(enabled: Boolean) {
        _autoPushClipboardOnResume.value = enabled
        getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_AUTO_PUSH_CLIPBOARD, enabled)
            .apply()
    }

    fun resolvePeerEndpoint(deviceId: String): PeerEndpoint? {
        val trusted = configRepo.snapshot().trustedPeers.firstOrNull { it.deviceId == deviceId }
            ?: return null
        val online = _onlinePeers.value.firstOrNull { it.deviceId == deviceId }
        if (online != null) {
            return PeerEndpoint(trusted, online.ip, online.tcpPort)
        }
        val manual = manualPeers[deviceId]
        if (manual != null) {
            return PeerEndpoint(trusted, manual.ip, manual.tcpPort)
        }
        val lastIp = trusted.lastIp?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val lastPort = trusted.lastPort?.takeIf { it in 1..65535 } ?: ProtocolConstants.DEFAULT_PORT
        return PeerEndpoint(trusted, lastIp, lastPort)
    }

    /**
     * Opens a [ChunkDataSource] for [uri] immediately on the caller's thread (intended for
     * Dispatchers.IO inside short-lived components like ShareReceiverActivity before finish()).
     */
    fun openUriDataSource(
        uri: Uri,
        resolver: ContentResolver = contentResolver
    ): ChunkDataSource {
        val (displayName, knownSize) = queryUriMetadata(uri, resolver)
        return ChannelChunkDataSource.open(
            contentResolver = resolver,
            cacheDir = cacheDir,
            uri = uri,
            fileName = displayName,
            knownSize = knownSize
        )
    }

    /**
     * Best-effort resolution of an Android URI to a local filesystem path so transfer history
     * items can open their containing folder in the system file manager.
     */
    fun resolveLocalPathFromUri(
        uri: Uri,
        resolver: ContentResolver = contentResolver
    ): String? {
        if ("file".equals(uri.scheme, ignoreCase = true)) {
            return uri.path
        }
        val externalRoot = runCatching {
            Environment.getExternalStorageDirectory().absolutePath
        }.getOrDefault(FolderPathHelper.DEFAULT_EXTERNAL_ROOT)

        if (DocumentsContract.isDocumentUri(this, uri) &&
            uri.authority == "com.android.externalstorage.documents"
        ) {
            val docId = runCatching { DocumentsContract.getDocumentId(uri) }.getOrNull()
            if (!docId.isNullOrBlank()) {
                FolderPathHelper.extractPrimaryPathFromDocumentId(docId, externalRoot)?.let {
                    return it
                }
            }
        }

        // Best-effort MediaStore RELATIVE_PATH + DISPLAY_NAME lookup (API 29+)
        return runCatching {
            resolver.query(
                uri,
                arrayOf(MediaStore.MediaColumns.RELATIVE_PATH, MediaStore.MediaColumns.DISPLAY_NAME),
                null,
                null,
                null
            )?.use { cursor ->
                if (!cursor.moveToFirst()) return@use null
                val relIdx = cursor.getColumnIndex(MediaStore.MediaColumns.RELATIVE_PATH)
                val nameIdx = cursor.getColumnIndex(MediaStore.MediaColumns.DISPLAY_NAME)
                val rel = if (relIdx >= 0 && !cursor.isNull(relIdx)) cursor.getString(relIdx) else null
                val name = if (nameIdx >= 0 && !cursor.isNull(nameIdx)) cursor.getString(nameIdx) else null
                if (!rel.isNullOrBlank()) {
                    val cleanRel = rel.replace('\\', '/').trim('/')
                    val rootClean = externalRoot.trimEnd('/')
                    if (!name.isNullOrBlank()) "$rootClean/$cleanRel/$name" else "$rootClean/$cleanRel"
                } else {
                    null
                }
            }
        }.getOrNull()
    }

    /**
     * Enqueues a pre-opened [ChunkDataSource] for sending. Takes ownership of [source] and closes
     * it cleanly if enqueue fails or once the transfer completes/is cancelled.
     */
    fun enqueueSendDataSource(
        source: ChunkDataSource,
        targetDeviceId: String?,
        relativePath: String = source.fileName,
        localPath: String? = null
    ): String? {
        val resolvedTargetId = resolveTargetDeviceId(targetDeviceId)
        val endpoint = resolvedTargetId?.let { resolvePeerEndpoint(it) }
        if (resolvedTargetId == null || endpoint == null) {
            runCatching { source.close() }
            return null
        }

        val uiId = "send_${UUID.randomUUID().toString().substring(0, 12)}"
        val safeName = source.fileName.ifEmpty { "file" }
        val rel = relativePath.ifBlank { safeName }
        val spec = SendSourceSpec.OpenedSource(source = source, relativePath = rel)
        val handle = OutgoingTransferHandle(
            uiId = uiId,
            targetDeviceId = resolvedTargetId,
            sourceSpec = spec,
            control = TransferControl()
        )
        outgoingHandles[uiId] = handle

        upsertTransferItem(
            TransferUiItem(
                id = uiId,
                fileName = safeName,
                direction = TransferDirection.SEND,
                peerAlias = endpoint.trustedPeer.alias,
                bytesTransferred = 0L,
                totalBytes = source.fileSize.coerceAtLeast(0L),
                state = TransferState.QUEUED,
                savedPath = localPath
            )
        )

        launchOutgoingTransfer(handle, endpoint)
        return uiId
    }

    fun enqueueSendUri(uri: Uri, targetDeviceId: String?): String? {
        val resolvedTargetId = resolveTargetDeviceId(targetDeviceId) ?: return null
        val endpoint = resolvePeerEndpoint(resolvedTargetId) ?: return null

        val (displayName, knownSize) = queryUriMetadata(uri)
        val resolvedLocalPath = resolveLocalPathFromUri(uri)
        val uiId = "send_${UUID.randomUUID().toString().substring(0, 12)}"
        val spec = SendSourceSpec.UriSource(
            uri = uri,
            displayName = displayName,
            knownSize = knownSize
        )
        val handle = OutgoingTransferHandle(
            uiId = uiId,
            targetDeviceId = resolvedTargetId,
            sourceSpec = spec,
            control = TransferControl()
        )
        outgoingHandles[uiId] = handle

        upsertTransferItem(
            TransferUiItem(
                id = uiId,
                fileName = displayName,
                direction = TransferDirection.SEND,
                peerAlias = endpoint.trustedPeer.alias,
                bytesTransferred = 0L,
                totalBytes = knownSize ?: 0L,
                state = TransferState.QUEUED,
                savedPath = resolvedLocalPath
            )
        )

        launchOutgoingTransfer(handle, endpoint)
        return uiId
    }

    fun enqueueSendFile(file: File, relativePath: String, targetDeviceId: String?): String? {
        val resolvedTargetId = resolveTargetDeviceId(targetDeviceId) ?: return null
        val endpoint = resolvePeerEndpoint(resolvedTargetId) ?: return null

        val uiId = "send_${UUID.randomUUID().toString().substring(0, 12)}"
        val safeName = file.name.ifEmpty { "file" }
        val rel = relativePath.ifBlank { safeName }
        val spec = SendSourceSpec.FileSource(file = file, relativePath = rel)
        val handle = OutgoingTransferHandle(
            uiId = uiId,
            targetDeviceId = resolvedTargetId,
            sourceSpec = spec,
            control = TransferControl()
        )
        outgoingHandles[uiId] = handle

        upsertTransferItem(
            TransferUiItem(
                id = uiId,
                fileName = safeName,
                direction = TransferDirection.SEND,
                peerAlias = endpoint.trustedPeer.alias,
                bytesTransferred = 0L,
                totalBytes = if (file.isFile) file.length() else 0L,
                state = TransferState.QUEUED,
                savedPath = file.absolutePath
            )
        )

        launchOutgoingTransfer(handle, endpoint)
        return uiId
    }

    fun pauseTransfer(id: String) {
        val handle = outgoingHandles[id] ?: return
        handle.control.pause()
        updateTransferItem(id) { item ->
            if (item.state == TransferState.ACTIVE || item.state == TransferState.QUEUED) {
                item.copy(state = TransferState.PAUSED)
            } else {
                item
            }
        }
    }

    fun resumeTransfer(id: String) {
        val handle = outgoingHandles[id] ?: return
        val currentJob = handle.job
        if (handle.control.isPaused() && currentJob != null && currentJob.isActive) {
            handle.control.resume()
            updateTransferItem(id) { it.copy(state = TransferState.ACTIVE, errorMessage = null) }
            return
        }

        // Re-initiate transfer so server returns completed_chunks and skips already-uploaded chunks.
        val endpoint = resolvePeerEndpoint(handle.targetDeviceId)
        if (endpoint == null) {
            updateTransferItem(id) {
                it.copy(state = TransferState.FAILED, errorMessage = "目标设备不在线")
            }
            return
        }
        handle.control = TransferControl()
        updateTransferItem(id) { it.copy(state = TransferState.QUEUED, errorMessage = null) }
        launchOutgoingTransfer(handle, endpoint)
    }

    fun cancelTransfer(id: String) {
        val handle = outgoingHandles[id] ?: return
        handle.control.cancel()
        val job = handle.job
        job?.cancel()
        val spec = handle.sourceSpec
        if (spec is SendSourceSpec.OpenedSource) {
            if (job == null || job.isCompleted) {
                spec.closeOnce()
                outgoingHandles.remove(id, handle)
            } else {
                job.invokeOnCompletion {
                    spec.closeOnce()
                    outgoingHandles.remove(id, handle)
                }
            }
        }
        updateTransferItem(id) {
            it.copy(state = TransferState.INTERRUPTED, errorMessage = "已取消")
        }
    }

    suspend fun pairWithHost(host: String, port: Int, pin: String): TrustedPeer {
        val cleanHost = host.trim()
        val cleanPin = pin.trim()
        require(cleanHost.isNotEmpty()) { "请输入电脑 IP 地址" }
        require(port in 1..65535) { "端口必须在 1-65535 之间" }
        require(cleanPin.length == 6 && cleanPin.all { it.isDigit() }) { "请输入 6 位数字配对码" }

        val cfg = configRepo.snapshot()
        val req = PairRequest(
            deviceId = cfg.deviceId,
            alias = cfg.alias,
            platform = "android",
            certFingerprint = tlsIdentity.fingerprintSha256,
            pin = cleanPin
        )
        val resp = lanClient.pair(cleanHost, port, req)
        if (!resp.accepted) {
            throw IllegalStateException("对方拒绝了配对请求")
        }

        val trusted = TrustedPeer(
            deviceId = resp.deviceId,
            alias = resp.alias,
            platform = resp.platform,
            certFingerprint = resp.certFingerprint,
            clipboardSync = true,
            lastIp = cleanHost,
            lastPort = port
        )
        val updatedCfg = configRepo.upsertTrustedPeer(trusted)
        _config.value = updatedCfg

        val manual = DiscoveredPeer(
            deviceId = trusted.deviceId,
            alias = trusted.alias,
            platform = trusted.platform,
            ip = cleanHost,
            tcpPort = port,
            certFingerprint = trusted.certFingerprint,
            lastSeenMs = System.currentTimeMillis(),
            manual = true
        )
        registerManualPeer(manual)
        return trusted
    }

    fun addManualPeer(host: String, port: Int): Boolean {
        val cleanHost = host.trim()
        if (cleanHost.isEmpty() || port !in 1..65535) return false

        val cfg = configRepo.snapshot()
        val candidate = cfg.trustedPeers.firstOrNull { it.lastIp == cleanHost }
            ?: cfg.defaultTargetDeviceId?.let { defId ->
                cfg.trustedPeers.firstOrNull { it.deviceId == defId }
            }
            ?: cfg.trustedPeers.singleOrNull()
            ?: return false

        return addManualPeerForDevice(candidate.deviceId, cleanHost, port)
    }

    fun addManualPeerForDevice(deviceId: String, host: String, port: Int): Boolean {
        val cleanHost = host.trim()
        if (cleanHost.isEmpty() || port !in 1..65535) return false
        val trusted = configRepo.snapshot().trustedPeers.firstOrNull { it.deviceId == deviceId }
            ?: return false

        val updatedTrusted = trusted.copy(lastIp = cleanHost, lastPort = port)
        _config.value = configRepo.upsertTrustedPeer(updatedTrusted)

        val manual = DiscoveredPeer(
            deviceId = updatedTrusted.deviceId,
            alias = updatedTrusted.alias,
            platform = updatedTrusted.platform,
            ip = cleanHost,
            tcpPort = port,
            certFingerprint = updatedTrusted.certFingerprint,
            lastSeenMs = System.currentTimeMillis(),
            manual = true
        )
        registerManualPeer(manual)
        return true
    }

    fun generatePairPin(): Pair<String, Long> {
        val server = attachedServer
            ?: throw IllegalStateException("后台服务尚未启动，请先启动服务")
        val pin = server.generatePairPin()
        val info = server.activePinInfo() ?: (pin to 300L)
        _activePin.value = info
        startPinCountdownTicker()
        return info
    }

    fun updateConfig(transform: (AppConfig) -> AppConfig): AppConfig {
        val before = configRepo.snapshot()
        val after = configRepo.update(transform)
        _config.value = after

        val needsServerRestart = before.port != after.port ||
            before.saveDir != after.saveDir ||
            before.alias != after.alias
        if (needsServerRestart && _serviceRunning.value) {
            TransferForegroundService.restartServer(this)
        }
        return after
    }

    fun removeTrustedPeer(deviceId: String): AppConfig {
        val updated = configRepo.removeTrustedPeer(deviceId)
        _config.value = updated
        manualPeers.remove(deviceId)
        return updated
    }

    fun getLocalIpv4Addresses(): List<String> {
        val preferred = LinkedHashSet<String>()
        val fallback = LinkedHashSet<String>()
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return emptyList()
            while (interfaces.hasMoreElements()) {
                val iface = interfaces.nextElement()
                val active = runCatching { iface.isUp && !iface.isLoopback }.getOrDefault(false)
                if (!active) continue
                val addrs = iface.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        val hostAddr = addr.hostAddress ?: continue
                        if (addr.isLinkLocalAddress) {
                            fallback.add(hostAddr)
                        } else {
                            preferred.add(hostAddr)
                        }
                    }
                }
            }
        } catch (_: Exception) {
            return emptyList()
        }
        return if (preferred.isNotEmpty()) preferred.toList() else fallback.toList()
    }

    internal fun attachServer(server: LanHttpServer?) {
        attachedServer = server
        if (server == null) {
            pinTickerJob?.cancel()
            _activePin.value = null
        } else {
            _activePin.value = server.activePinInfo()
        }
    }

    internal fun attachDiscovery(discovery: LanDiscovery?) {
        attachedDiscovery = discovery
        if (discovery != null) {
            for (peer in manualPeers.values) {
                discovery.addManualPeer(peer)
            }
        }
    }

    internal fun manualPeersSnapshot(): List<DiscoveredPeer> = manualPeers.values.toList()

    internal fun setServiceRunning(running: Boolean, error: String? = null) {
        _serviceRunning.value = running
        _serviceError.value = error
        if (!running) {
            _onlinePeers.value = emptyList()
        }
    }

    internal fun markExplicitlyStopped(stopped: Boolean) {
        explicitlyStopped = stopped
    }

    internal fun wasExplicitlyStopped(): Boolean = explicitlyStopped

    internal fun onDiscoveryPeersChanged(peers: List<DiscoveredPeer>) {
        _onlinePeers.value = peers
    }

    internal fun refreshConfigState() {
        _config.value = configRepo.snapshot()
    }

    internal fun onIncomingTransferProgress(event: ServerEvent.TransferProgress) {
        val uiId = "recv_${event.transferId}"
        val existing = _transfers.value.firstOrNull { it.id == uiId }
        val updated = existing?.copy(
            fileName = event.fileName,
            bytesTransferred = event.bytesReceived,
            totalBytes = event.totalBytes,
            state = TransferState.ACTIVE,
            errorMessage = null
        ) ?: TransferUiItem(
            id = uiId,
            fileName = event.fileName,
            direction = TransferDirection.RECEIVE,
            peerAlias = "已配对设备",
            bytesTransferred = event.bytesReceived,
            totalBytes = event.totalBytes,
            state = TransferState.ACTIVE
        )
        upsertTransferItem(updated)
    }

    internal fun onIncomingFileReceived(event: ServerEvent.FileReceived) {
        val uiId = "recv_${event.transferId}"
        val existing = _transfers.value.firstOrNull { it.id == uiId }
        val updated = existing?.copy(
            fileName = event.fileName,
            peerAlias = event.peerAlias,
            bytesTransferred = event.fileSize,
            totalBytes = event.fileSize,
            state = TransferState.COMPLETED,
            savedPath = event.savedPath.absolutePath,
            errorMessage = null
        ) ?: TransferUiItem(
            id = uiId,
            fileName = event.fileName,
            direction = TransferDirection.RECEIVE,
            peerAlias = event.peerAlias,
            bytesTransferred = event.fileSize,
            totalBytes = event.fileSize,
            state = TransferState.COMPLETED,
            savedPath = event.savedPath.absolutePath
        )
        upsertTransferItem(updated)
    }

    internal fun recordClipboardHistory(item: ClipboardHistoryItem) {
        _clipboardHistory.update { list ->
            (listOf(item) + list.filterNot { it.id == item.id }).take(MAX_CLIPBOARD_HISTORY)
        }
    }

    private fun registerManualPeer(peer: DiscoveredPeer) {
        manualPeers[peer.deviceId] = peer
        val discovery = attachedDiscovery
        if (discovery != null) {
            discovery.addManualPeer(peer)
        } else {
            _onlinePeers.update { current ->
                val filtered = current.filterNot { it.deviceId == peer.deviceId }
                (filtered + peer).sortedBy { it.alias.lowercase() }
            }
        }
    }

    private fun resolveTargetDeviceId(explicitTargetId: String?): String? {
        if (!explicitTargetId.isNullOrBlank()) {
            return explicitTargetId
        }
        val onlineIds = _onlinePeers.value.map { it.deviceId }
        return when (val resolution = configRepo.resolveDefaultTarget(onlineIds)) {
            is TargetResolution.Target -> resolution.deviceId
            is TargetResolution.Ambiguous -> resolution.deviceIds.firstOrNull()
            TargetResolution.NoOnlinePeer -> {
                val cfg = configRepo.snapshot()
                cfg.defaultTargetDeviceId ?: cfg.trustedPeers.singleOrNull()?.deviceId
            }
        }
    }

    private fun launchOutgoingTransfer(handle: OutgoingTransferHandle, endpoint: PeerEndpoint) {
        val control = handle.control
        val job = appScope.launch(Dispatchers.IO) {
            try {
                val onProgress: (SendProgress) -> Unit = { p ->
                    updateTransferItem(handle.uiId) { item ->
                        item.copy(
                            fileName = p.fileName.ifEmpty { item.fileName },
                            bytesTransferred = p.bytesSent,
                            totalBytes = p.totalBytes,
                            state = p.state,
                            errorMessage = null
                        )
                    }
                }

                when (val spec = handle.sourceSpec) {
                    is SendSourceSpec.UriSource -> {
                        ChannelChunkDataSource.open(
                            contentResolver = contentResolver,
                            cacheDir = cacheDir,
                            uri = spec.uri,
                            fileName = spec.displayName,
                            knownSize = spec.knownSize
                        ).use { source ->
                            updateTransferItem(handle.uiId) {
                                it.copy(totalBytes = source.fileSize, state = TransferState.ACTIVE)
                            }
                            lanClient.sendDataSource(
                                host = endpoint.ip,
                                port = endpoint.port,
                                expectedServerFp = endpoint.trustedPeer.certFingerprint,
                                source = source,
                                relativePath = source.fileName,
                                control = control,
                                onProgress = onProgress
                            )
                        }
                    }

                    is SendSourceSpec.OpenedSource -> {
                        if (spec.closed.get()) {
                            updateTransferItem(handle.uiId) {
                                it.copy(
                                    state = TransferState.FAILED,
                                    errorMessage = "临时分享权限已释放，请重新分享"
                                )
                            }
                            return@launch
                        }
                        updateTransferItem(handle.uiId) {
                            it.copy(totalBytes = spec.source.fileSize, state = TransferState.ACTIVE)
                        }
                        lanClient.sendDataSource(
                            host = endpoint.ip,
                            port = endpoint.port,
                            expectedServerFp = endpoint.trustedPeer.certFingerprint,
                            source = spec.source,
                            relativePath = spec.relativePath,
                            control = control,
                            onProgress = onProgress
                        )
                        spec.closeOnce()
                        outgoingHandles.remove(handle.uiId, handle)
                    }

                    is SendSourceSpec.FileSource -> {
                        lanClient.sendFile(
                            host = endpoint.ip,
                            port = endpoint.port,
                            expectedServerFp = endpoint.trustedPeer.certFingerprint,
                            file = spec.file,
                            relativePath = spec.relativePath,
                            control = control,
                            onProgress = onProgress
                        )
                    }
                }
            } catch (_: ClientException.CancelledException) {
                (handle.sourceSpec as? SendSourceSpec.OpenedSource)?.let {
                    it.closeOnce()
                    outgoingHandles.remove(handle.uiId, handle)
                }
                updateTransferItem(handle.uiId) {
                    it.copy(state = TransferState.INTERRUPTED, errorMessage = "已取消")
                }
            } catch (_: CancellationException) {
                if (control.isCancelled()) {
                    (handle.sourceSpec as? SendSourceSpec.OpenedSource)?.let {
                        it.closeOnce()
                        outgoingHandles.remove(handle.uiId, handle)
                    }
                }
                updateTransferItem(handle.uiId) {
                    it.copy(state = TransferState.INTERRUPTED, errorMessage = "已取消")
                }
            } catch (e: Exception) {
                updateTransferItem(handle.uiId) {
                    it.copy(
                        state = TransferState.FAILED,
                        errorMessage = e.message ?: "发送失败"
                    )
                }
            }
        }
        handle.job = job
    }

    private fun queryUriMetadata(
        uri: Uri,
        resolver: ContentResolver = contentResolver
    ): Pair<String, Long?> {
        var displayName: String? = null
        var size: Long? = null
        runCatching {
            resolver.query(
                uri,
                arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
                null,
                null,
                null
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (nameIdx >= 0 && !cursor.isNull(nameIdx)) {
                        displayName = cursor.getString(nameIdx)
                    }
                    val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                    if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) {
                        val s = cursor.getLong(sizeIdx)
                        if (s >= 0L) size = s
                    }
                }
            }
        }

        val fallbackName = uri.lastPathSegment
            ?.substringAfterLast('/')
            ?.substringAfterLast(':')
            ?.takeIf { it.isNotBlank() }
            ?: "shared_${System.currentTimeMillis()}"

        val cleanName = sanitizeSingleFileName(displayName ?: fallbackName)
        return cleanName to size
    }

    private fun sanitizeSingleFileName(raw: String): String {
        val base = raw.replace('\\', '/').substringAfterLast('/').trim()
        val replaced = base.replace(Regex("[<>:\"|?*\\u0000-\\u001F]"), "_")
            .trimEnd('.', ' ')
        return replaced.ifEmpty { "file_${System.currentTimeMillis()}" }
    }

    private fun startPinCountdownTicker() {
        pinTickerJob?.cancel()
        pinTickerJob = appScope.launch {
            while (isActive) {
                val info = attachedServer?.activePinInfo()
                _activePin.value = info
                if (info == null) break
                delay(1_000L)
            }
        }
    }

    private fun upsertTransferItem(item: TransferUiItem) {
        _transfers.update { list ->
            val idx = list.indexOfFirst { it.id == item.id }
            if (idx >= 0) {
                list.toMutableList().apply { set(idx, item) }
            } else {
                (listOf(item) + list).take(MAX_TRANSFER_ITEMS)
            }
        }
    }

    private fun updateTransferItem(id: String, transform: (TransferUiItem) -> TransferUiItem) {
        _transfers.update { list ->
            val idx = list.indexOfFirst { it.id == id }
            if (idx < 0) {
                list
            } else {
                list.toMutableList().apply { set(idx, transform(this[idx])) }
            }
        }
    }

    companion object {
        const val DEFAULT_SAVE_DIR = "/storage/emulated/0/Download/LocalTransfer"
        private const val PREFS_NAME = "localtransfer_prefs"
        private const val KEY_AUTO_PUSH_CLIPBOARD = "auto_push_clipboard_on_resume"
        private const val MAX_TRANSFER_ITEMS = 50
        private const val MAX_CLIPBOARD_HISTORY = 30
    }
}

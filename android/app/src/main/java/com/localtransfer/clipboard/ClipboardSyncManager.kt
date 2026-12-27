package com.localtransfer.clipboard

import android.Manifest
import android.app.PendingIntent
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import com.localtransfer.LocalTransferApp
import com.localtransfer.app.R
import com.localtransfer.protocol.ClipboardEvent
import com.localtransfer.protocol.ProtocolConstants
import com.localtransfer.service.TransferForegroundService
import com.localtransfer.storage.TransferHashing
import com.localtransfer.ui.MainActivity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.util.Base64
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * Pure-JVM anti-loop guard that suppresses re-broadcasting a clipboard hash that was just
 * applied from a remote peer within [windowMs].
 */
class AntiLoopGuard(
    private val windowMs: Long = 2000L,
    private val clockMs: () -> Long = { System.currentTimeMillis() }
) {
    private val lock = Any()
    private var lastHash: String? = null
    private var lastAppliedAtMs: Long = 0L

    fun recordApplied(hash: String) = synchronized(lock) {
        val normalized = hash.trim().lowercase(Locale.US)
        if (normalized.isEmpty()) return@synchronized
        lastHash = normalized
        lastAppliedAtMs = clockMs()
    }

    fun shouldIgnore(hash: String): Boolean = synchronized(lock) {
        val recorded = lastHash ?: return@synchronized false
        val normalized = hash.trim().lowercase(Locale.US)
        if (normalized.isEmpty() || normalized != recorded) {
            return@synchronized false
        }
        val elapsed = clockMs() - lastAppliedAtMs
        if (elapsed in 0L until windowMs) {
            return@synchronized true
        }
        lastHash = null
        false
    }
}

data class ClipboardHistoryItem(
    val id: String,
    val direction: String,
    val peerAlias: String,
    val contentType: String,
    val preview: String,
    val timestampMs: Long,
    val textPayload: String? = null,
    val imageFilePath: String? = null
)

private sealed class PendingClipboardPayload(val hash: String) {
    class Text(val text: String, hash: String) : PendingClipboardPayload(hash)
    class Image(val filePath: String, hash: String) : PendingClipboardPayload(hash)
}

class ClipboardSyncManager(private val app: LocalTransferApp) {
    val antiLoopGuard = AntiLoopGuard()

    private val mainHandler = Handler(Looper.getMainLooper())
    private val pendingLock = Any()
    private val pendingOrder = ArrayDeque<String>()
    private val pendingPayloads = ConcurrentHashMap<String, PendingClipboardPayload>()
    private val notifCounter = AtomicInteger(2100)

    fun applyRemoteClipboard(event: ClipboardEvent, peerAlias: String) {
        val decoded = try {
            Base64.getDecoder().decode(event.payloadBase64)
        } catch (_: IllegalArgumentException) {
            return
        }

        if (decoded.isEmpty() || decoded.size > ProtocolConstants.MAX_CLIPBOARD_IMAGE_BYTES) {
            return
        }

        val actualHash = TransferHashing.sha256Hex(decoded)
        // Record BEFORE writing to system clipboard so local listeners/pushers won't echo it back.
        antiLoopGuard.recordApplied(actualHash)

        val normalizedType = event.contentType.trim().lowercase(Locale.US)
        val eventId = event.eventId.ifBlank { UUID.randomUUID().toString() }

        when {
            normalizedType == "text/plain" || normalizedType.startsWith("text/") -> {
                val text = decoded.toString(Charsets.UTF_8)
                runCatching { writeTextToClipboard(app, text) }
                storePending(eventId, PendingClipboardPayload.Text(text, actualHash))

                val preview = text.trim().replace('\n', ' ').take(80).ifEmpty { "(空白文本)" }
                app.recordClipboardHistory(
                    ClipboardHistoryItem(
                        id = eventId,
                        direction = DIRECTION_RECEIVED,
                        peerAlias = peerAlias,
                        contentType = "text/plain",
                        preview = preview,
                        timestampMs = event.timestampMs.takeIf { it > 0L } ?: System.currentTimeMillis(),
                        textPayload = text
                    )
                )
                postFallbackNotification(
                    eventId = eventId,
                    title = "来自 $peerAlias 的剪贴板文本",
                    text = preview
                )
            }

            normalizedType == "image/png" || normalizedType.startsWith("image/") -> {
                val savedFile = try {
                    saveClipboardImageToCache(eventId, decoded)
                } catch (_: Exception) {
                    return
                }
                val uri = runCatching {
                    FileProvider.getUriForFile(app, "${app.packageName}.fileprovider", savedFile)
                }.getOrNull()

                if (uri != null) {
                    runCatching { writeImageUriToClipboard(app, uri) }
                }

                storePending(eventId, PendingClipboardPayload.Image(savedFile.absolutePath, actualHash))
                val sizeKb = (decoded.size / 1024).coerceAtLeast(1)
                val preview = "[图片 ${sizeKb} KB]"
                app.recordClipboardHistory(
                    ClipboardHistoryItem(
                        id = eventId,
                        direction = DIRECTION_RECEIVED,
                        peerAlias = peerAlias,
                        contentType = "image/png",
                        preview = preview,
                        timestampMs = event.timestampMs.takeIf { it > 0L } ?: System.currentTimeMillis(),
                        imageFilePath = savedFile.absolutePath
                    )
                )
                postFallbackNotification(
                    eventId = eventId,
                    title = "来自 $peerAlias 的剪贴板图片",
                    text = "已同步图片 ($sizeKb KB)，若未自动写入请点按复制"
                )
            }
        }
    }

    fun copyPendingToClipboard(context: Context, eventId: String): Boolean {
        val payload = pendingPayloads[eventId] ?: return false
        antiLoopGuard.recordApplied(payload.hash)
        return when (payload) {
            is PendingClipboardPayload.Text -> {
                runCatching { writeTextToClipboard(context, payload.text) }.isSuccess
            }

            is PendingClipboardPayload.Image -> {
                val file = File(payload.filePath)
                if (!file.isFile) return false
                runCatching {
                    val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
                    writeImageUriToClipboard(context, uri)
                }.isSuccess
            }
        }
    }

    fun copyHistoryItemToClipboard(context: Context, item: ClipboardHistoryItem): Boolean {
        val text = item.textPayload
        if (text != null) {
            val hash = TransferHashing.sha256Hex(text.toByteArray(Charsets.UTF_8))
            antiLoopGuard.recordApplied(hash)
            return runCatching { writeTextToClipboard(context, text) }.isSuccess
        }
        val imagePath = item.imageFilePath
        if (imagePath != null) {
            val file = File(imagePath)
            if (!file.isFile) return false
            val bytes = runCatching { file.readBytes() }.getOrNull() ?: return false
            antiLoopGuard.recordApplied(TransferHashing.sha256Hex(bytes))
            return runCatching {
                val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
                writeImageUriToClipboard(context, uri)
            }.isSuccess
        }
        return false
    }

    suspend fun readAndPushClipboard(context: Context): Int {
        val extracted = readLocalClipboard(context) ?: return 0
        if (antiLoopGuard.shouldIgnore(extracted.hash)) {
            return 0
        }
        return pushPayloadToPeers(
            contentType = extracted.contentType,
            bytes = extracted.bytes,
            hash = extracted.hash,
            preview = extracted.preview,
            textPayload = extracted.textPayload
        )
    }

    suspend fun pushText(text: String): Int {
        if (text.isEmpty()) return 0
        val bytes = text.toByteArray(Charsets.UTF_8)
        if (bytes.size > ProtocolConstants.MAX_CLIPBOARD_IMAGE_BYTES) return 0
        val hash = TransferHashing.sha256Hex(bytes)
        val preview = text.trim().replace('\n', ' ').take(80).ifEmpty { "(空白文本)" }
        return pushPayloadToPeers(
            contentType = "text/plain",
            bytes = bytes,
            hash = hash,
            preview = preview,
            textPayload = text
        )
    }

    private data class ExtractedClip(
        val contentType: String,
        val bytes: ByteArray,
        val hash: String,
        val preview: String,
        val textPayload: String?
    )

    private suspend fun readLocalClipboard(context: Context): ExtractedClip? {
        val clipSnapshot = withContext(Dispatchers.Main) {
            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                ?: return@withContext null
            val clip = cm.primaryClip ?: return@withContext null
            if (clip.itemCount <= 0) return@withContext null

            val item = clip.getItemAt(0)
            val description = clip.description
            val mimeTypes = (0 until description.mimeTypeCount).map { description.getMimeType(it) }
            val uri = item.uri
            val text = if (uri == null) item.coerceToText(context)?.toString() else null
            Triple(uri, mimeTypes, text)
        } ?: return null

        val (uri, mimeTypes, text) = clipSnapshot

        if (uri != null) {
            val resolvedMime = context.contentResolver.getType(uri)
                ?: mimeTypes.firstOrNull { it.startsWith("image/") }
            if (resolvedMime != null && resolvedMime.startsWith("image/")) {
                val pngBytes = withContext(Dispatchers.IO) {
                    readImageUriAsPngCapped(context, uri, resolvedMime)
                }
                if (pngBytes != null && pngBytes.isNotEmpty()) {
                    val hash = TransferHashing.sha256Hex(pngBytes)
                    val sizeKb = (pngBytes.size / 1024).coerceAtLeast(1)
                    return ExtractedClip(
                        contentType = "image/png",
                        bytes = pngBytes,
                        hash = hash,
                        preview = "[图片 ${sizeKb} KB]",
                        textPayload = null
                    )
                }
            }
        }

        val effectiveText = text ?: withContext(Dispatchers.Main) {
            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            cm?.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(context)?.toString()
        }

        if (effectiveText.isNullOrEmpty()) return null
        val utf8 = effectiveText.toByteArray(Charsets.UTF_8)
        if (utf8.size > ProtocolConstants.MAX_CLIPBOARD_IMAGE_BYTES) return null

        return ExtractedClip(
            contentType = "text/plain",
            bytes = utf8,
            hash = TransferHashing.sha256Hex(utf8),
            preview = effectiveText.trim().replace('\n', ' ').take(80).ifEmpty { "(空白文本)" },
            textPayload = effectiveText
        )
    }

    private fun readImageUriAsPngCapped(context: Context, uri: Uri, mimeType: String): ByteArray? {
        val rawBytes = context.contentResolver.openInputStream(uri)?.use { input ->
            readStreamCapped(input, ProtocolConstants.MAX_CLIPBOARD_IMAGE_BYTES)
        } ?: return null

        if (mimeType.equals("image/png", ignoreCase = true) && rawBytes.size <= ProtocolConstants.MAX_CLIPBOARD_IMAGE_BYTES) {
            return rawBytes
        }

        val bitmap = BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size) ?: return null
        return try {
            val out = ByteArrayOutputStream()
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
            val png = out.toByteArray()
            if (png.size <= ProtocolConstants.MAX_CLIPBOARD_IMAGE_BYTES) png else null
        } finally {
            bitmap.recycle()
        }
    }

    private fun readStreamCapped(input: java.io.InputStream, maxBytes: Int): ByteArray? {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(16 * 1024)
        var total = 0
        while (true) {
            val n = input.read(buf)
            if (n <= 0) break
            total += n
            if (total > maxBytes) {
                return null
            }
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    private suspend fun pushPayloadToPeers(
        contentType: String,
        bytes: ByteArray,
        hash: String,
        preview: String,
        textPayload: String?
    ): Int {
        val cfg = app.configRepo.snapshot()
        val trustedById = cfg.trustedPeers.associateBy { it.deviceId }
        val online = app.onlinePeers.value

        val targets = online.mapNotNull { peer ->
            val trusted = trustedById[peer.deviceId] ?: return@mapNotNull null
            if (!trusted.clipboardSync) return@mapNotNull null
            peer to trusted
        }

        if (targets.isEmpty()) {
            return 0
        }

        val event = ClipboardEvent(
            eventId = UUID.randomUUID().toString(),
            originDeviceId = cfg.deviceId,
            contentType = contentType,
            contentHash = hash,
            timestampMs = System.currentTimeMillis(),
            payloadBase64 = Base64.getEncoder().encodeToString(bytes)
        )

        val results = coroutineScope {
            targets.map { (peer, trusted) ->
                async(Dispatchers.IO) {
                    val ok = runCatching {
                        app.lanClient.sendClipboard(
                            host = peer.ip,
                            port = peer.tcpPort,
                            expectedServerFp = trusted.certFingerprint,
                            event = event
                        )
                    }.isSuccess
                    if (ok) trusted.alias else null
                }
            }.awaitAll()
        }

        val deliveredAliases = results.filterNotNull()
        if (deliveredAliases.isNotEmpty()) {
            app.recordClipboardHistory(
                ClipboardHistoryItem(
                    id = event.eventId,
                    direction = DIRECTION_SENT,
                    peerAlias = deliveredAliases.joinToString(", "),
                    contentType = contentType,
                    preview = preview,
                    timestampMs = event.timestampMs,
                    textPayload = textPayload
                )
            )
        }

        return deliveredAliases.size
    }

    private fun saveClipboardImageToCache(eventId: String, bytes: ByteArray): File {
        val dir = File(app.cacheDir, CLIPBOARD_CACHE_DIR)
        if (!dir.exists()) {
            dir.mkdirs()
        }
        pruneCacheDir(dir)

        val safeId = eventId.replace(Regex("[^a-zA-Z0-9_-]"), "_").take(48).ifEmpty { "clip" }
        val target = File(dir, "clip_${safeId}.png")
        FileOutputStream(target).use { fos ->
            fos.write(bytes)
            fos.fd.sync()
        }
        return target
    }

    private fun pruneCacheDir(dir: File) {
        val files = dir.listFiles()?.filter { it.isFile } ?: return
        if (files.size <= MAX_CACHED_IMAGES) return
        files.sortedBy { it.lastModified() }
            .take(files.size - MAX_CACHED_IMAGES)
            .forEach { runCatching { it.delete() } }
    }

    private fun storePending(eventId: String, payload: PendingClipboardPayload) {
        synchronized(pendingLock) {
            pendingPayloads[eventId] = payload
            pendingOrder.addLast(eventId)
            while (pendingOrder.size > MAX_PENDING_ENTRIES) {
                val oldest = pendingOrder.removeFirst()
                pendingPayloads.remove(oldest)
            }
        }
    }

    private fun writeTextToClipboard(context: Context, text: String) {
        val action = {
            runCatching {
                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                cm?.setPrimaryClip(ClipData.newPlainText("LocalTransfer", text))
            }
            Unit
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            action()
        } else {
            mainHandler.post(action)
        }
    }

    private fun writeImageUriToClipboard(context: Context, uri: Uri) {
        val action = {
            runCatching {
                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                cm?.setPrimaryClip(ClipData.newUri(context.contentResolver, "LocalTransfer Image", uri))
            }
            Unit
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            action()
        } else {
            mainHandler.post(action)
        }
    }

    private fun postFallbackNotification(eventId: String, title: String, text: String) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(app, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return
        }

        TransferForegroundService.ensureNotificationChannels(app)

        val openAppIntent = Intent(app, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        val openPending = PendingIntent.getActivity(
            app,
            eventId.hashCode(),
            openAppIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val copyPending = TransferForegroundService.createCopyClipboardIntent(app, eventId)

        val notif = NotificationCompat.Builder(app, TransferForegroundService.CHANNEL_EVENTS)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setAutoCancel(true)
            .setContentIntent(openPending)
            .addAction(
                R.drawable.ic_notification,
                app.getString(R.string.notif_action_copy),
                copyPending
            )
            .build()

        val id = notifCounter.updateAndGet { current ->
            if (current >= 2999) 2100 else current + 1
        }
        runCatching {
            NotificationManagerCompat.from(app).notify(id, notif)
        }
    }

    companion object {
        const val DIRECTION_RECEIVED = "received"
        const val DIRECTION_SENT = "sent"
        private const val CLIPBOARD_CACHE_DIR = "clipboard"
        private const val MAX_CACHED_IMAGES = 20
        private const val MAX_PENDING_ENTRIES = 24
    }
}

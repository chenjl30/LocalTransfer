package com.localtransfer.storage

import com.localtransfer.protocol.ProtocolConstants
import com.localtransfer.protocol.ProtocolJson
import com.localtransfer.protocol.TransferInitRequest
import com.localtransfer.protocol.TransferInitResponse
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

sealed class StoreException(message: String, cause: Throwable? = null) : Exception(message, cause)

class InvalidPathException(message: String) : StoreException(message)

class InsufficientSpaceException(val required: Long, val available: Long) :
    StoreException("Insufficient disk space: required $required bytes, available $available bytes")

class ChunkHashMismatchException(val expected: String, val actual: String) :
    StoreException("Chunk hash mismatch: expected $expected, actual $actual")

class FileHashMismatchException(val expected: String, val actual: String) :
    StoreException("File hash mismatch: expected $expected, actual $actual")

class TransferNotFoundException(transferId: String) :
    StoreException("Transfer not found: $transferId")

class IncompleteTransferException(val missing: Long) :
    StoreException("Incomplete transfer: $missing chunk(s) missing")

class InvalidChunkIndexException(val index: Long, val total: Long) :
    StoreException("Invalid chunk index $index for total $total")

class MetadataMismatchException(message: String) : StoreException(message)

object TransferHashing {
    private const val QUICK_FP_WINDOW: Long = 64L * 1024L
    private const val STREAM_HASH_BUF_SIZE: Int = 64 * 1024
    private val HEX_CHARS = "0123456789abcdef".toCharArray()

    fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        return toHexLower(digest)
    }

    fun sha256FileHex(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(STREAM_HASH_BUF_SIZE)
        FileInputStream(file).use { fis ->
            while (true) {
                val n = fis.read(buffer)
                if (n <= 0) break
                digest.update(buffer, 0, n)
            }
        }
        return toHexLower(digest.digest())
    }

    fun computeQuickFingerprint(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        RandomAccessFile(file, "r").use { raf ->
            val fileSize = raf.length()
            if (fileSize <= QUICK_FP_WINDOW * 2L) {
                val buf = ByteArray(fileSize.toInt())
                raf.readFully(buf)
                digest.update(buf)
            } else {
                val first = ByteArray(QUICK_FP_WINDOW.toInt())
                raf.readFully(first)
                digest.update(first)

                raf.seek(fileSize - QUICK_FP_WINDOW)
                val last = ByteArray(QUICK_FP_WINDOW.toInt())
                raf.readFully(last)
                digest.update(last)
            }

            val sizeBe = ByteBuffer.allocate(8)
                .order(ByteOrder.BIG_ENDIAN)
                .putLong(fileSize)
                .array()
            digest.update(sizeBe)
        }
        return toHexLower(digest.digest())
    }

    fun computeTransferId(fileName: String, fileSize: Long, quickFp: String): String {
        val input = "$fileName:$fileSize:$quickFp"
        return sha256Hex(input.toByteArray(Charsets.UTF_8)).substring(0, 32)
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

@Serializable
internal data class TransferMeta(
    @SerialName("transfer_id") val transferId: String,
    @SerialName("file_name") val fileName: String,
    @SerialName("relative_path") val relativePath: String,
    @SerialName("file_size") val fileSize: Long,
    @SerialName("chunk_size") val chunkSize: Long,
    @SerialName("total_chunks") val totalChunks: Long,
    @SerialName("file_sha256") val fileSha256: String? = null,
    @SerialName("completed_chunks") val completedChunks: Set<Long> = emptySet(),
    @SerialName("updated_at_secs") val updatedAtSecs: Long = 0L
) {
    fun remainingBytes(): Long {
        var completedBytes = 0L
        for (index in completedChunks) {
            if (index in 0L until totalChunks) {
                val offset = try {
                    Math.multiplyExact(index, chunkSize)
                } catch (_: ArithmeticException) {
                    continue
                }
                if (offset < fileSize) {
                    val chunkLen = minOf(fileSize - offset, chunkSize)
                    completedBytes = (completedBytes + chunkLen).coerceAtMost(fileSize)
                }
            }
        }
        return (fileSize - completedBytes).coerceAtLeast(0L)
    }

    fun missingChunkCount(): Long {
        var validCompleted = 0L
        for (index in completedChunks) {
            if (index in 0L until totalChunks) {
                validCompleted++
            }
        }
        return (totalChunks - validCompleted).coerceAtLeast(0L)
    }

    fun requiredAdditionalSpace(existingPartLen: Long): Long {
        val remainingChunksBytes = remainingBytes()
        val unallocatedBytes = (fileSize - existingPartLen).coerceAtLeast(0L)
        return minOf(remainingChunksBytes, unallocatedBytes)
    }
}

class TransferStore(val saveDir: File) {
    private val locks = ConcurrentHashMap<String, Any>()
    private val renameLock = Any()

    private fun tmpDir(): File = File(saveDir, ProtocolConstants.TMP_DIR_NAME)
    private fun partFile(transferId: String): File = File(tmpDir(), "$transferId.part")
    private fun metaFile(transferId: String): File = File(tmpDir(), "$transferId.meta.json")
    private fun lockFor(transferId: String): Any = locks.computeIfAbsent(transferId) { Any() }

    fun initTransfer(req: TransferInitRequest): TransferInitResponse {
        validateTransferId(req.transferId)

        val cleanFileName = sanitizeRelativePath(req.fileName)
        if (cleanFileName.contains('/')) {
            throw InvalidPathException("file_name must be a single path component: ${req.fileName}")
        }

        val normalizedRel = sanitizeRelativePath(req.relativePath)

        if (req.chunkSize <= 0L) {
            throw MetadataMismatchException("chunk_size must be greater than 0")
        }
        if (req.fileSize < 0L) {
            throw MetadataMismatchException("file_size must be non-negative")
        }

        val expectedTotalChunks = if (req.fileSize == 0L) {
            0L
        } else {
            (req.fileSize - 1L) / req.chunkSize + 1L
        }
        if (req.totalChunks != expectedTotalChunks) {
            throw MetadataMismatchException(
                "total_chunks ${req.totalChunks} does not match expected $expectedTotalChunks " +
                    "for file_size ${req.fileSize} and chunk_size ${req.chunkSize}"
            )
        }

        ensureDir(saveDir)
        ensureDir(tmpDir())

        synchronized(lockFor(req.transferId)) {
            val part = partFile(req.transferId)
            val metaPath = metaFile(req.transferId)

            if (metaPath.isFile && part.isFile) {
                val existing = readMeta(metaPath)
                if (existing.fileSize != req.fileSize ||
                    existing.chunkSize != req.chunkSize ||
                    existing.totalChunks != req.totalChunks ||
                    existing.relativePath != normalizedRel
                ) {
                    throw MetadataMismatchException(
                        "Existing transfer ${req.transferId} has incompatible metadata"
                    )
                }

                val existingPartLen = part.length()
                val requiredSpace = existing.requiredAdditionalSpace(existingPartLen)
                checkAvailableSpace(saveDir, requiredSpace)

                val updated = existing.copy(updatedAtSecs = unixNowSecs())
                writeMetaAtomic(metaPath, updated)

                return TransferInitResponse(
                    transferId = req.transferId,
                    completedChunks = updated.completedChunks.sorted(),
                    accepted = true
                )
            }

            checkAvailableSpace(saveDir, req.fileSize)

            // Create or reset the temporary .part file cleanly and close handle immediately
            RandomAccessFile(part, "rw").use { raf ->
                raf.setLength(0L)
            }

            val meta = TransferMeta(
                transferId = req.transferId,
                fileName = cleanFileName,
                relativePath = normalizedRel,
                fileSize = req.fileSize,
                chunkSize = req.chunkSize,
                totalChunks = req.totalChunks,
                fileSha256 = req.fileSha256?.lowercase(Locale.US),
                completedChunks = emptySet(),
                updatedAtSecs = unixNowSecs()
            )
            writeMetaAtomic(metaPath, meta)

            return TransferInitResponse(
                transferId = req.transferId,
                completedChunks = emptyList(),
                accepted = true
            )
        }
    }

    fun writeChunk(transferId: String, index: Long, data: ByteArray, expectedSha256: String) {
        validateTransferId(transferId)

        // Compute SHA-256 outside the per-transfer lock so concurrent uploads hash in parallel
        val actualSha256 = TransferHashing.sha256Hex(data)
        if (actualSha256 != expectedSha256.lowercase(Locale.US)) {
            throw ChunkHashMismatchException(expected = expectedSha256, actual = actualSha256)
        }

        synchronized(lockFor(transferId)) {
            val metaPath = metaFile(transferId)
            val part = partFile(transferId)
            if (!metaPath.isFile || !part.isFile) {
                throw TransferNotFoundException(transferId)
            }

            val meta = readMeta(metaPath)
            if (index < 0L || index >= meta.totalChunks) {
                throw InvalidChunkIndexException(index = index, total = meta.totalChunks)
            }

            val offset = try {
                offsetForChunk(index, meta.chunkSize)
            } catch (_: InvalidChunkIndexException) {
                throw InvalidChunkIndexException(index = index, total = meta.totalChunks)
            }

            val expectedLen = minOf((meta.fileSize - offset).coerceAtLeast(0L), meta.chunkSize)
            if (data.size.toLong() != expectedLen) {
                throw MetadataMismatchException(
                    "Chunk $index length mismatch: expected $expectedLen, got ${data.size}"
                )
            }

            RandomAccessFile(part, "rw").use { raf ->
                raf.seek(offset)
                raf.write(data)
            }

            val updatedCompleted = (meta.completedChunks + index).toSortedSet()
            val updated = meta.copy(
                completedChunks = updatedCompleted,
                updatedAtSecs = unixNowSecs()
            )
            writeMetaAtomic(metaPath, updated)
        }
    }

    fun completeTransfer(transferId: String, expectedFileSha256: String? = null): File {
        validateTransferId(transferId)

        synchronized(lockFor(transferId)) {
            val metaPath = metaFile(transferId)
            val part = partFile(transferId)
            if (!metaPath.isFile || !part.isFile) {
                throw TransferNotFoundException(transferId)
            }

            val meta = readMeta(metaPath)
            val missing = meta.missingChunkCount()
            if (missing > 0L) {
                throw IncompleteTransferException(missing)
            }

            val partLen = part.length()
            if (partLen != meta.fileSize) {
                throw MetadataMismatchException(
                    "Part file size $partLen does not match expected ${meta.fileSize}"
                )
            }

            val effectiveHash = expectedFileSha256 ?: meta.fileSha256
            if (effectiveHash != null) {
                val actualHash = TransferHashing.sha256FileHex(part)
                if (actualHash != effectiveHash.lowercase(Locale.US)) {
                    throw FileHashMismatchException(expected = effectiveHash, actual = actualHash)
                }
            }

            val cleanRel = sanitizeRelativePath(meta.relativePath)
            var rawTarget = saveDir
            for (segment in cleanRel.split('/')) {
                rawTarget = File(rawTarget, segment)
            }
            rawTarget.parentFile?.let { ensureDir(it) }

            val finalFile = synchronized(renameLock) {
                val candidate = resolveNonCollidingFile(rawTarget)
                moveFile(part, candidate, replaceExisting = false)
                candidate
            }

            metaPath.delete()
            return finalFile
        }
    }

    fun cleanupStale(maxAgeMillis: Long = ProtocolConstants.STALE_PART_MAX_AGE_MILLIS): Int {
        val dir = tmpDir()
        if (!dir.isDirectory) return 0

        val entries = dir.listFiles() ?: return 0
        val transferIds = sortedSetOf<String>()
        val orphanTmps = mutableListOf<File>()

        for (entry in entries) {
            if (!entry.isFile) continue
            val name = entry.name
            when {
                name.endsWith(".meta.json") -> {
                    val id = name.removeSuffix(".meta.json")
                    if (isValidTransferId(id)) {
                        transferIds.add(id)
                    }
                }
                name.endsWith(".part") -> {
                    val id = name.removeSuffix(".part")
                    if (isValidTransferId(id)) {
                        transferIds.add(id)
                    }
                }
                name.endsWith(".tmp") -> {
                    orphanTmps.add(entry)
                }
            }
        }

        val nowMillis = System.currentTimeMillis()
        var removed = 0

        for (id in transferIds) {
            synchronized(lockFor(id)) {
                val part = partFile(id)
                val meta = metaFile(id)

                var newestMtime: Long? = null
                for (file in listOf(part, meta)) {
                    if (file.isFile) {
                        val mtime = file.lastModified()
                        if (mtime > 0L) {
                            newestMtime = if (newestMtime == null || mtime > newestMtime) mtime else newestMtime
                        }
                    }
                }

                val mtime = newestMtime
                if (mtime != null) {
                    val ageMillis = (nowMillis - mtime).coerceAtLeast(0L)
                    if (ageMillis > maxAgeMillis) {
                        var removedAny = false
                        if (part.exists() && part.delete()) {
                            removedAny = true
                        }
                        if (meta.exists() && meta.delete()) {
                            removedAny = true
                        }
                        if (removedAny) {
                            removed++
                        }
                    }
                }
            }
        }

        for (tmp in orphanTmps) {
            if (tmp.isFile) {
                val mtime = tmp.lastModified()
                if (mtime > 0L && (nowMillis - mtime).coerceAtLeast(0L) > maxAgeMillis) {
                    if (tmp.delete()) {
                        removed++
                    }
                }
            }
        }

        return removed
    }

    private fun readMeta(path: File): TransferMeta {
        val raw = path.readText(Charsets.UTF_8)
        return ProtocolJson.decodeFromString<TransferMeta>(raw)
    }

    private fun writeMetaAtomic(dest: File, meta: TransferMeta) {
        val bytes = ProtocolJson.encodeToString(meta).toByteArray(Charsets.UTF_8)
        val parent = dest.parentFile
            ?: throw InvalidPathException("Metadata destination has no parent directory: ${dest.absolutePath}")
        ensureDir(parent)

        val tmp = File(parent, ".${dest.name}.${UUID.randomUUID()}.tmp")
        try {
            FileOutputStream(tmp).use { fos ->
                fos.write(bytes)
                fos.fd.sync()
            }
            moveFile(tmp, dest, replaceExisting = true)
        } catch (e: Exception) {
            tmp.delete()
            throw e
        }
    }

    companion object {
        private val WINDOWS_RESERVED_NAMES = setOf(
            "CON", "PRN", "AUX", "NUL",
            "COM1", "COM2", "COM3", "COM4", "COM5", "COM6", "COM7", "COM8", "COM9",
            "LPT1", "LPT2", "LPT3", "LPT4", "LPT5", "LPT6", "LPT7", "LPT8", "LPT9"
        )
        private val INVALID_FILENAME_CHARS = setOf('<', '>', ':', '"', '|', '?', '*')

        fun sanitizeRelativePath(raw: String): String {
            if (raw.isEmpty()) {
                throw InvalidPathException("Path cannot be empty")
            }
            if (raw.any { it == '\u0000' || it.code < 0x20 }) {
                throw InvalidPathException("Path contains NUL or control characters")
            }
            if (raw.startsWith('/') || raw.startsWith('\\')) {
                throw InvalidPathException("Absolute or leading-slash path rejected: $raw")
            }
            if (raw.contains(':')) {
                throw InvalidPathException("Drive prefix or colon rejected: $raw")
            }

            val segments = raw.split('/', '\\')
            val cleanSegments = ArrayList<String>(segments.size)
            for (segment in segments) {
                if (segment.isEmpty() || segment == "." || segment == "..") {
                    throw InvalidPathException("Invalid path segment in: $raw")
                }
                if (segment.endsWith('.') || segment.endsWith(' ')) {
                    throw InvalidPathException("Trailing dot or space rejected in segment: $segment")
                }
                if (segment.any { it in INVALID_FILENAME_CHARS }) {
                    throw InvalidPathException("Invalid filename character in segment: $segment")
                }
                if (isWindowsReservedName(segment)) {
                    throw InvalidPathException("Reserved Windows device name rejected: $segment")
                }
                if (segment.equals(ProtocolConstants.TMP_DIR_NAME, ignoreCase = true)) {
                    throw InvalidPathException("Internal staging directory segment rejected: $segment")
                }
                cleanSegments.add(segment)
            }

            if (cleanSegments.isEmpty()) {
                throw InvalidPathException("Path resolved to empty")
            }
            return cleanSegments.joinToString("/")
        }

        fun offsetForChunk(index: Long, chunkSize: Long): Long {
            if (index < 0L || chunkSize <= 0L) {
                throw InvalidChunkIndexException(index = index, total = 0L)
            }
            return try {
                Math.multiplyExact(index, chunkSize)
            } catch (_: ArithmeticException) {
                throw InvalidChunkIndexException(index = index, total = 0L)
            }
        }

        fun resolveNonCollidingFile(target: File): File {
            if (!target.exists()) {
                return target
            }

            val parent = target.parentFile
            val name = target.name
            val lastDot = name.lastIndexOf('.')
            val stem: String
            val ext: String?
            if (lastDot > 0 && lastDot < name.length - 1) {
                stem = name.substring(0, lastDot)
                ext = name.substring(lastDot + 1)
            } else {
                stem = name
                ext = null
            }

            var counter = 1L
            while (counter > 0L) {
                val candidateName = if (ext != null) {
                    "$stem ($counter).$ext"
                } else {
                    "$stem ($counter)"
                }
                val candidate = if (parent != null) File(parent, candidateName) else File(candidateName)
                if (!candidate.exists()) {
                    return candidate
                }
                counter++
            }

            throw IllegalStateException("Counter exhausted while resolving non-colliding file for $target")
        }

        private fun isWindowsReservedName(segment: String): Boolean {
            val dotIdx = segment.indexOf('.')
            val stem = if (dotIdx >= 0) segment.substring(0, dotIdx) else segment
            return stem.uppercase(Locale.US) in WINDOWS_RESERVED_NAMES
        }

        private fun isValidTransferId(transferId: String): Boolean {
            if (transferId.isEmpty() || transferId.length > 128) return false
            return transferId.all { c ->
                c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' || c == '_' || c == '-'
            }
        }

        private fun validateTransferId(transferId: String) {
            if (!isValidTransferId(transferId)) {
                throw InvalidPathException("Invalid transfer_id: $transferId")
            }
        }

        private fun checkAvailableSpace(dir: File, required: Long) {
            if (required <= 0L) return
            val available = dir.usableSpace
            if (available < required) {
                throw InsufficientSpaceException(required = required, available = available)
            }
        }

        private fun ensureDir(dir: File) {
            if (!dir.exists() && !dir.mkdirs() && !dir.isDirectory) {
                throw IllegalStateException("Failed to create directory: ${dir.absolutePath}")
            }
        }

        private fun unixNowSecs(): Long = System.currentTimeMillis() / 1000L

        private fun moveFile(src: File, dest: File, replaceExisting: Boolean) {
            val srcPath = src.toPath()
            val destPath = dest.toPath()
            val atomicOptions = if (replaceExisting) {
                arrayOf(StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            } else {
                arrayOf(StandardCopyOption.ATOMIC_MOVE)
            }
            val fallbackOptions = if (replaceExisting) {
                arrayOf(StandardCopyOption.REPLACE_EXISTING)
            } else {
                emptyArray()
            }
            try {
                Files.move(srcPath, destPath, *atomicOptions)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(srcPath, destPath, *fallbackOptions)
            }
        }
    }
}

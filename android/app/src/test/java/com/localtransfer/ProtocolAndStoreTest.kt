package com.localtransfer

import com.localtransfer.crypto.TlsIdentity
import com.localtransfer.protocol.ClipboardEvent
import com.localtransfer.protocol.DiscoveryBeacon
import com.localtransfer.protocol.PairRequest
import com.localtransfer.protocol.PairResponse
import com.localtransfer.protocol.ProtocolConstants
import com.localtransfer.protocol.ProtocolJson
import com.localtransfer.protocol.TransferCompleteRequest
import com.localtransfer.protocol.TransferCompleteResponse
import com.localtransfer.protocol.TransferInitRequest
import com.localtransfer.protocol.TransferInitResponse
import com.localtransfer.protocol.TransferState
import com.localtransfer.storage.ChunkHashMismatchException
import com.localtransfer.storage.IncompleteTransferException
import com.localtransfer.storage.InvalidChunkIndexException
import com.localtransfer.storage.InvalidPathException
import com.localtransfer.storage.TransferHashing
import com.localtransfer.storage.TransferMeta
import com.localtransfer.storage.TransferStore
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.net.InetAddress
import java.net.Proxy
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.cert.X509Certificate
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket

class ProtocolAndStoreTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Serializable
    private data class GoldenFixtures(
        @SerialName("discovery_beacon") val discoveryBeacon: DiscoveryBeacon,
        @SerialName("pair_request") val pairRequest: PairRequest,
        @SerialName("pair_response") val pairResponse: PairResponse,
        @SerialName("transfer_init_request") val transferInitRequest: TransferInitRequest,
        @SerialName("transfer_init_response") val transferInitResponse: TransferInitResponse,
        @SerialName("transfer_complete_request") val transferCompleteRequest: TransferCompleteRequest,
        @SerialName("clipboard_event") val clipboardEvent: ClipboardEvent
    )

    private fun locateGoldenFixture(): File {
        val candidates = listOf(
            File("../../protocol-fixtures/v1-golden.json"),
            File("../protocol-fixtures/v1-golden.json"),
            File("protocol-fixtures/v1-golden.json")
        )
        return candidates.firstOrNull { it.isFile }
            ?: error(
                "Could not locate protocol-fixtures/v1-golden.json from CWD=${File(".").absolutePath}"
            )
    }

    @Test
    fun testGoldenFixturesRoundtrip() {
        val raw = locateGoldenFixture().readText(Charsets.UTF_8)
        val originalElement = ProtocolJson.parseToJsonElement(raw)
        val parsed = ProtocolJson.decodeFromString<GoldenFixtures>(raw)

        assertEquals("dev-win-001", parsed.discoveryBeacon.deviceId)
        assertEquals("Chen30", parsed.discoveryBeacon.alias)
        assertEquals("windows", parsed.discoveryBeacon.platform)
        assertEquals(ProtocolConstants.DEFAULT_PORT, parsed.discoveryBeacon.tcpPort)
        assertEquals(ProtocolConstants.PROTOCOL_VERSION, parsed.discoveryBeacon.protocolVersion)
        assertEquals(
            "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef",
            parsed.discoveryBeacon.certFingerprint
        )

        assertEquals("dev-and-001", parsed.pairRequest.deviceId)
        assertEquals("x300", parsed.pairRequest.alias)
        assertEquals("android", parsed.pairRequest.platform)
        assertEquals("482910", parsed.pairRequest.pin)

        assertTrue(parsed.pairResponse.accepted)
        assertEquals("dev-win-001", parsed.pairResponse.deviceId)

        assertEquals("abcdef0123456789abcdef0123456789", parsed.transferInitRequest.transferId)
        assertEquals("movie.mkv", parsed.transferInitRequest.fileName)
        assertEquals("videos/movie.mkv", parsed.transferInitRequest.relativePath)
        assertEquals(8_589_934_592L, parsed.transferInitRequest.fileSize)
        assertEquals(ProtocolConstants.CHUNK_SIZE, parsed.transferInitRequest.chunkSize)
        assertEquals(2048L, parsed.transferInitRequest.totalChunks)
        assertNull(parsed.transferInitRequest.fileSha256)

        assertEquals("abcdef0123456789abcdef0123456789", parsed.transferInitResponse.transferId)
        assertEquals(listOf(0L, 1L), parsed.transferInitResponse.completedChunks)
        assertTrue(parsed.transferInitResponse.accepted)

        assertEquals(
            "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
            parsed.transferCompleteRequest.fileSha256
        )

        assertEquals("evt-001", parsed.clipboardEvent.eventId)
        assertEquals("dev-win-001", parsed.clipboardEvent.originDeviceId)
        assertEquals("text/plain", parsed.clipboardEvent.contentType)
        assertEquals(1_766_820_000_000L, parsed.clipboardEvent.timestampMs)
        assertEquals("SGVsbG8gTG9jYWxUcmFuc2Zlcg==", parsed.clipboardEvent.payloadBase64)

        val reencoded = ProtocolJson.encodeToString(parsed)
        assertEquals(originalElement, ProtocolJson.parseToJsonElement(reencoded))

        // Verify TransferCompleteResponse and TransferState wire serialization
        val completeResp = TransferCompleteResponse(savedPath = "videos/movie.mkv")
        assertEquals(
            completeResp,
            ProtocolJson.decodeFromString<TransferCompleteResponse>(
                ProtocolJson.encodeToString(completeResp)
            )
        )
        assertEquals("\"queued\"", ProtocolJson.encodeToString(TransferState.QUEUED))
        assertEquals("\"active\"", ProtocolJson.encodeToString(TransferState.ACTIVE))
        assertEquals("\"paused\"", ProtocolJson.encodeToString(TransferState.PAUSED))
        assertEquals("\"interrupted\"", ProtocolJson.encodeToString(TransferState.INTERRUPTED))
        assertEquals("\"completed\"", ProtocolJson.encodeToString(TransferState.COMPLETED))
        assertEquals("\"failed\"", ProtocolJson.encodeToString(TransferState.FAILED))
    }

    @Test
    fun testQuickFingerprintAndTransferIdDeterministic() {
        val dir = tempFolder.newFolder("fp")

        // Small file (<= 128 KiB): exact SHA-256(all_bytes || bigEndianU64(len))
        val small = File(dir, "small.bin")
        val smallBytes = "localtransfer-small-content".toByteArray(Charsets.UTF_8)
        small.writeBytes(smallBytes)

        val fp1 = TransferHashing.computeQuickFingerprint(small)
        val fp2 = TransferHashing.computeQuickFingerprint(small)
        assertEquals(fp1, fp2)
        assertEquals(64, fp1.length)

        val expectedSmallInput = ByteArray(smallBytes.size + 8)
        System.arraycopy(smallBytes, 0, expectedSmallInput, 0, smallBytes.size)
        ByteBuffer.wrap(expectedSmallInput, smallBytes.size, 8)
            .order(ByteOrder.BIG_ENDIAN)
            .putLong(smallBytes.size.toLong())
        assertEquals(TransferHashing.sha256Hex(expectedSmallInput), fp1)

        val tid = TransferHashing.computeTransferId("small.bin", smallBytes.size.toLong(), fp1)
        assertEquals(32, tid.length)
        assertTrue(tid.all { it in '0'..'9' || it in 'a'..'f' })
        assertEquals(
            TransferHashing.sha256Hex("small.bin:${smallBytes.size}:$fp1".toByteArray(Charsets.UTF_8))
                .substring(0, 32),
            tid
        )

        // Large file (> 128 KiB): middle byte change does not alter quick fingerprint;
        // first or last 64 KiB change does.
        val large = File(dir, "large.bin")
        val bytes = ByteArray(200 * 1024) { 0x42 }
        large.writeBytes(bytes)
        val largeFp1 = TransferHashing.computeQuickFingerprint(large)

        bytes[100 * 1024] = 0x99.toByte()
        large.writeBytes(bytes)
        val largeFpMid = TransferHashing.computeQuickFingerprint(large)
        assertEquals(largeFp1, largeFpMid)

        bytes[200 * 1024 - 1] = 0x11
        large.writeBytes(bytes)
        val largeFpTail = TransferHashing.computeQuickFingerprint(large)
        assertNotEquals(largeFp1, largeFpTail)
    }

    @Test
    fun testTlsIdentityPersistsSameFingerprintAndPerformsMtlsHandshake() {
        val serverDir = tempFolder.newFolder("tls-server")
        val clientDir = tempFolder.newFolder("tls-client")

        val serverIdentity = TlsIdentity.loadOrGenerate(serverDir, "dev-server-001")
        val reloadedServer = TlsIdentity.loadOrGenerate(serverDir, "dev-server-001")
        assertEquals(64, serverIdentity.fingerprintSha256.length)
        assertTrue(serverIdentity.fingerprintSha256.all { it in '0'..'9' || it in 'a'..'f' })
        assertEquals(serverIdentity.fingerprintSha256, reloadedServer.fingerprintSha256)

        val clientIdentity = TlsIdentity.loadOrGenerate(clientDir, "dev-client-001")
        assertNotEquals(serverIdentity.fingerprintSha256, clientIdentity.fingerprintSha256)

        // Verify pinned OkHttpClient builder sets Proxy.NO_PROXY
        val okHttpClient = clientIdentity.createPinnedOkHttpClient(serverIdentity.fingerprintSha256)
        assertEquals(Proxy.NO_PROXY, okHttpClient.proxy)

        val serverSslContext = serverIdentity.createServerSslContext()
        val serverSocket = (serverSslContext.serverSocketFactory
            .createServerSocket(0, 8, InetAddress.getByName("127.0.0.1")) as SSLServerSocket).apply {
            wantClientAuth = true
            soTimeout = 5_000
        }

        val observedClientFp = AtomicReference<String?>()
        val serverError = AtomicReference<Throwable?>()

        val serverThread = Thread {
            try {
                // Connection 1: valid pinned mTLS client
                (serverSocket.accept() as SSLSocket).use { conn ->
                    conn.soTimeout = 5_000
                    conn.startHandshake()
                    val ping = conn.inputStream.read()
                    assertEquals('P'.code, ping)
                    val peerCert = conn.session.peerCertificates.firstOrNull() as? X509Certificate
                    observedClientFp.set(peerCert?.let { TlsIdentity.certFingerprintSha256(it) })
                    conn.outputStream.write('K'.code)
                    conn.outputStream.flush()
                }

                // Connection 2: mismatched server pin (client aborts handshake)
                try {
                    (serverSocket.accept() as SSLSocket).use { conn ->
                        conn.soTimeout = 5_000
                        conn.startHandshake()
                        conn.inputStream.read()
                    }
                } catch (_: Exception) {
                    // Expected: client rejected server certificate and closed connection
                }
            } catch (t: Throwable) {
                serverError.set(t)
            }
        }
        serverThread.start()

        try {
            // 1. Pinned fingerprint match succeeds and server verifies client cert
            val (matchingCtx, _) = clientIdentity.createClientSslContext(serverIdentity.fingerprintSha256)
            (matchingCtx.socketFactory.createSocket("127.0.0.1", serverSocket.localPort) as SSLSocket).use { client ->
                client.soTimeout = 5_000
                client.startHandshake()
                client.outputStream.write('P'.code)
                client.outputStream.flush()
                assertEquals('K'.code, client.inputStream.read())
                val peerServerCert = client.session.peerCertificates.first() as X509Certificate
                assertEquals(
                    serverIdentity.fingerprintSha256,
                    TlsIdentity.certFingerprintSha256(peerServerCert)
                )
            }

            // 2. Mismatched fingerprint fails with SSLHandshakeException
            val wrongFingerprint = "0".repeat(64)
            val (mismatchCtx, _) = clientIdentity.createClientSslContext(wrongFingerprint)
            try {
                (mismatchCtx.socketFactory.createSocket("127.0.0.1", serverSocket.localPort) as SSLSocket).use { client ->
                    client.soTimeout = 5_000
                    client.startHandshake()
                }
                fail("Expected SSLHandshakeException for mismatched server certificate fingerprint")
            } catch (_: SSLHandshakeException) {
                // Expected
            }
        } finally {
            serverSocket.close()
            serverThread.join(5_000)
        }

        assertNull("Unexpected server thread error: ${serverError.get()}", serverError.get())
        assertEquals(clientIdentity.fingerprintSha256, observedClientFp.get())
    }

    @Test
    fun testSanitizeRejectsPathTraversalAndTmpDir() {
        val badPaths = listOf(
            "../evil.txt",
            "a/../../b",
            "/etc/passwd",
            "C:\\Windows\\a.dll",
            "foo\u0000bar",
            "",
            "\\leading\\path.txt",
            "dir/CON.txt",
            "dir/file?.txt",
            "dir/trailing.",
            "dir/trailing ",
            ".localtransfer-tmp/foo.meta.json",
            ".localtransfer-tmp/foo.part",
            ".LOCALTRANSFER-TMP/evil.bin",
            "nested/.localtransfer-tmp/foo.part",
            ".",
            "a//b"
        )
        for (bad in badPaths) {
            try {
                TransferStore.sanitizeRelativePath(bad)
                fail("Expected InvalidPathException for path: $bad")
            } catch (_: InvalidPathException) {
                // Expected
            }
        }

        assertEquals(
            "videos/2026/movie.mkv",
            TransferStore.sanitizeRelativePath("videos/2026/movie.mkv")
        )
    }

    @Test
    fun testCorruptedChunkRejectedAndRetrySucceeds() {
        val dir = tempFolder.newFolder("corrupt")
        val store = TransferStore(dir)

        val chunk0 = "hello localtransfer chunk zero!".toByteArray(Charsets.UTF_8)
        val expectedHash = TransferHashing.sha256Hex(chunk0)
        val req = TransferInitRequest(
            transferId = "tx_corrupt_001",
            fileName = "note.txt",
            relativePath = "note.txt",
            fileSize = chunk0.size.toLong(),
            chunkSize = 1024L,
            totalChunks = 1L,
            fileSha256 = expectedHash
        )

        val init = store.initTransfer(req)
        assertTrue(init.completedChunks.isEmpty())

        val corrupted = chunk0.copyOf()
        corrupted[0] = (corrupted[0].toInt() xor 0xFF).toByte()

        try {
            store.writeChunk(req.transferId, 0L, corrupted, expectedHash)
            fail("Corrupted chunk must throw ChunkHashMismatchException")
        } catch (_: ChunkHashMismatchException) {
            // Expected
        }

        // Chunk 0 must remain uncompleted
        val reInit = store.initTransfer(req)
        assertTrue(reInit.completedChunks.isEmpty())

        // Valid retry succeeds and completes cleanly
        store.writeChunk(req.transferId, 0L, chunk0, expectedHash)
        val finalFile = store.completeTransfer(req.transferId, expectedHash)
        assertArrayEquals(chunk0, finalFile.readBytes())
    }

    @Test
    fun testChunkOffset64BitOver4GiB() {
        assertEquals(
            6_291_456_000L,
            TransferStore.offsetForChunk(1500L, ProtocolConstants.CHUNK_SIZE)
        )

        try {
            TransferStore.offsetForChunk(Long.MAX_VALUE, 2L)
            fail("Overflowing offset must throw InvalidChunkIndexException")
        } catch (_: InvalidChunkIndexException) {
            // Expected
        }

        try {
            TransferStore.offsetForChunk(-1L, ProtocolConstants.CHUNK_SIZE)
            fail("Negative index must throw InvalidChunkIndexException")
        } catch (_: InvalidChunkIndexException) {
            // Expected
        }
    }

    @Test
    fun testResumeSkipsCompletedChunksAndCompletesAtomically() {
        val dir = tempFolder.newFolder("resume")
        val store = TransferStore(dir)

        val chunkSize = 16L
        val payload = ByteArray(40) { it.toByte() }
        val wholeHash = TransferHashing.sha256Hex(payload)
        val req = TransferInitRequest(
            transferId = "tx_resume_001",
            fileName = "data.bin",
            relativePath = "nested/data.bin",
            fileSize = payload.size.toLong(),
            chunkSize = chunkSize,
            totalChunks = 3L,
            fileSha256 = wholeHash
        )

        val init1 = store.initTransfer(req)
        assertTrue(init1.completedChunks.isEmpty())

        val c0 = payload.copyOfRange(0, 16)
        val c1 = payload.copyOfRange(16, 32)
        val c2 = payload.copyOfRange(32, 40)

        // Write chunks 0 and 2 out of order
        store.writeChunk(req.transferId, 0L, c0, TransferHashing.sha256Hex(c0))
        store.writeChunk(req.transferId, 2L, c2, TransferHashing.sha256Hex(c2))

        // Completing while chunk 1 is missing must fail
        try {
            store.completeTransfer(req.transferId, wholeHash)
            fail("Expected IncompleteTransferException when chunk 1 is missing")
        } catch (e: IncompleteTransferException) {
            assertEquals(1L, e.missing)
        }

        // Resume init returns sorted completed chunks [0, 2]
        val init2 = store.initTransfer(req)
        assertEquals(listOf(0L, 2L), init2.completedChunks)

        // Write missing chunk 1 and complete
        store.writeChunk(req.transferId, 1L, c1, TransferHashing.sha256Hex(c1))
        val saved = store.completeTransfer(req.transferId, wholeHash)

        assertEquals(File(File(dir, "nested"), "data.bin"), saved)
        assertArrayEquals(payload, saved.readBytes())
        assertFalse(File(File(dir, ProtocolConstants.TMP_DIR_NAME), "tx_resume_001.part").exists())
        assertFalse(File(File(dir, ProtocolConstants.TMP_DIR_NAME), "tx_resume_001.meta.json").exists())
    }

    @Test
    fun testCollisionRenamingAppendsNumberedSuffix() {
        val dir = tempFolder.newFolder("collision")

        val baseTxt = File(dir, "foo.txt")
        assertEquals(baseTxt, TransferStore.resolveNonCollidingFile(baseTxt))

        baseTxt.writeText("v0")
        val first = TransferStore.resolveNonCollidingFile(baseTxt)
        assertEquals(File(dir, "foo (1).txt"), first)

        first.writeText("v1")
        val second = TransferStore.resolveNonCollidingFile(baseTxt)
        assertEquals(File(dir, "foo (2).txt"), second)

        val readme = File(dir, "README")
        readme.writeText("doc")
        assertEquals(File(dir, "README (1)"), TransferStore.resolveNonCollidingFile(readme))
    }

    @Test
    fun testCleanupStaleDeletesOnlyExpiredParts() {
        val dir = tempFolder.newFolder("cleanup")
        val store = TransferStore(dir)

        val staleReq = TransferInitRequest(
            transferId = "tx_stale_001",
            fileName = "old.bin",
            relativePath = "old.bin",
            fileSize = 100L,
            chunkSize = 100L,
            totalChunks = 1L,
            fileSha256 = null
        )
        val freshReq = TransferInitRequest(
            transferId = "tx_fresh_001",
            fileName = "new.bin",
            relativePath = "new.bin",
            fileSize = 100L,
            chunkSize = 100L,
            totalChunks = 1L,
            fileSha256 = null
        )

        store.initTransfer(staleReq)
        store.initTransfer(freshReq)

        val tmpDir = File(dir, ProtocolConstants.TMP_DIR_NAME)
        val oldTime = System.currentTimeMillis() - ProtocolConstants.STALE_PART_MAX_AGE_MILLIS - 120_000L
        val stalePart = File(tmpDir, "tx_stale_001.part")
        val staleMeta = File(tmpDir, "tx_stale_001.meta.json")
        assertTrue(stalePart.setLastModified(oldTime))
        assertTrue(staleMeta.setLastModified(oldTime))

        val orphanTmp = File(tmpDir, ".orphan.tmp")
        orphanTmp.writeText("orphan")
        assertTrue(orphanTmp.setLastModified(oldTime))

        val removed = store.cleanupStale(ProtocolConstants.STALE_PART_MAX_AGE_MILLIS)
        assertEquals(2, removed)

        assertFalse(stalePart.exists())
        assertFalse(staleMeta.exists())
        assertFalse(orphanTmp.exists())
        assertTrue(File(tmpDir, "tx_fresh_001.part").exists())
        assertTrue(File(tmpDir, "tx_fresh_001.meta.json").exists())
    }

    @Test
    fun testZeroByteFileTransferCompletes() {
        val dir = tempFolder.newFolder("empty")
        val store = TransferStore(dir)

        val emptyHash = TransferHashing.sha256Hex(ByteArray(0))
        val req = TransferInitRequest(
            transferId = "tx_empty_001",
            fileName = "empty.txt",
            relativePath = "empty.txt",
            fileSize = 0L,
            chunkSize = ProtocolConstants.CHUNK_SIZE,
            totalChunks = 0L,
            fileSha256 = emptyHash
        )

        val init = store.initTransfer(req)
        assertTrue(init.accepted)
        assertTrue(init.completedChunks.isEmpty())

        val saved = store.completeTransfer(req.transferId, emptyHash)
        assertArrayEquals(ByteArray(0), saved.readBytes())
    }

    @Test
    fun testRemainingBytesAndMissingCountAreOCompletedForHugeTotalChunks() {
        val meta = TransferMeta(
            transferId = "tx_huge_chunks",
            fileName = "huge.bin",
            relativePath = "huge.bin",
            fileSize = 10_000_000_000L,
            chunkSize = 1L,
            totalChunks = 10_000_000_000L,
            fileSha256 = null,
            completedChunks = setOf(0L, 9_999_999_999L, 10_000_000_000L),
            updatedAtSecs = 0L
        )

        assertEquals(9_999_999_998L, meta.remainingBytes())
        assertEquals(9_999_999_998L, meta.missingChunkCount())

        // Also verify resume space calculation bounds by existing .part file length
        val resumeMeta = TransferMeta(
            transferId = "tx_space_001",
            fileName = "big.bin",
            relativePath = "big.bin",
            fileSize = 40L,
            chunkSize = 16L,
            totalChunks = 3L,
            fileSha256 = null,
            completedChunks = setOf(2L),
            updatedAtSecs = 0L
        )
        assertEquals(32L, resumeMeta.remainingBytes())
        assertEquals(32L, resumeMeta.requiredAdditionalSpace(0L))
        assertEquals(0L, resumeMeta.requiredAdditionalSpace(40L))
        assertEquals(16L, resumeMeta.requiredAdditionalSpace(24L))
    }
}

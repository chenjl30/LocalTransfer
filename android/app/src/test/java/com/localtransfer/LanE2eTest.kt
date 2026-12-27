package com.localtransfer

import com.localtransfer.crypto.TlsIdentity
import com.localtransfer.net.ClientException
import com.localtransfer.net.DiscoveredPeer
import com.localtransfer.net.LanHttpClient
import com.localtransfer.net.LanHttpServer
import com.localtransfer.net.PeerRegistry
import com.localtransfer.net.SendProgress
import com.localtransfer.net.ServerEvent
import com.localtransfer.net.TransferControl
import com.localtransfer.protocol.ClipboardEvent
import com.localtransfer.protocol.DiscoveryBeacon
import com.localtransfer.protocol.PairRequest
import com.localtransfer.protocol.ProtocolConstants
import com.localtransfer.protocol.ProtocolJson
import com.localtransfer.protocol.TransferCompleteRequest
import com.localtransfer.protocol.TransferInitRequest
import com.localtransfer.protocol.TransferInitResponse
import com.localtransfer.protocol.TransferState
import com.localtransfer.storage.ConfigRepository
import com.localtransfer.storage.TargetResolution
import com.localtransfer.storage.TransferHashing
import com.localtransfer.storage.TransferStore
import com.localtransfer.storage.TrustedPeer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import javax.net.ssl.SSLSocket

class LanE2eTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private class TestHarness(
        val serverSaveDir: File,
        val configRepo: ConfigRepository,
        val serverIdentity: TlsIdentity,
        val clientIdentity: TlsIdentity,
        val server: LanHttpServer,
        val client: LanHttpClient,
        val events: CopyOnWriteArrayList<ServerEvent>,
        private val serverScope: CoroutineScope
    ) : AutoCloseable {
        val port: Int
            get() = server.boundPort

        val serverFp: String
            get() = serverIdentity.fingerprintSha256

        suspend fun pairClient() {
            val pin = server.generatePairPin()
            val req = PairRequest(
                deviceId = CLIENT_DEVICE_ID,
                alias = CLIENT_ALIAS,
                platform = "android",
                certFingerprint = clientIdentity.fingerprintSha256,
                pin = pin
            )
            val resp = client.pair("127.0.0.1", port, req)
            assertTrue(resp.accepted)
            assertEquals(serverFp, resp.certFingerprint)
        }

        override fun close() {
            server.stop()
            serverScope.cancel()
        }
    }

    private fun startHarness(): TestHarness {
        val serverCfgDir = tempFolder.newFolder("server-cfg-${System.nanoTime()}")
        val serverSaveDir = tempFolder.newFolder("server-save-${System.nanoTime()}")
        val clientCfgDir = tempFolder.newFolder("client-cfg-${System.nanoTime()}")

        val configRepo = ConfigRepository(
            configDir = serverCfgDir,
            defaultSaveDir = serverSaveDir.absolutePath,
            defaultAlias = "Test-Server-Android"
        )
        configRepo.update {
            it.copy(
                autoAccept = true,
                clipboardSyncEnabled = true
            )
        }

        val serverDeviceId = configRepo.snapshot().deviceId
        val serverIdentity = TlsIdentity.loadOrGenerate(serverCfgDir, serverDeviceId)
        val clientIdentity = TlsIdentity.loadOrGenerate(clientCfgDir, CLIENT_DEVICE_ID)
        val store = TransferStore(serverSaveDir)
        val events = CopyOnWriteArrayList<ServerEvent>()

        val server = LanHttpServer(
            configRepo = configRepo,
            transferStore = store,
            tlsIdentity = serverIdentity,
            onEvent = { evt -> events.add(evt) }
        )

        val serverScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val boundPort = server.start(0, serverScope)
        assertTrue("Server must bind an ephemeral port > 0", boundPort > 0)

        return TestHarness(
            serverSaveDir = serverSaveDir,
            configRepo = configRepo,
            serverIdentity = serverIdentity,
            clientIdentity = clientIdentity,
            server = server,
            client = LanHttpClient(clientIdentity),
            events = events,
            serverScope = serverScope
        )
    }

    @Test
    fun testDiscoveryPeerExpirySelfFilterAndManualProtection() {
        val registry = PeerRegistry(selfDeviceId = "self-and-001", expiryMs = 12_000L)

        // 1. Self beacon is ignored
        val selfBeacon = DiscoveryBeacon(
            deviceId = "self-and-001",
            alias = "MyPhone",
            platform = "android",
            tcpPort = ProtocolConstants.DEFAULT_PORT,
            protocolVersion = ProtocolConstants.PROTOCOL_VERSION,
            certFingerprint = "a".repeat(64)
        )
        assertFalse(registry.upsertFromBeacon(selfBeacon, "192.168.1.10", nowMs = 1_000L))
        assertTrue(registry.onlinePeers(nowMs = 1_000L).isEmpty())

        // 2. Incompatible protocol version is ignored
        val badVerBeacon = DiscoveryBeacon(
            deviceId = "peer-bad-ver",
            alias = "OldDevice",
            platform = "windows",
            tcpPort = ProtocolConstants.DEFAULT_PORT,
            protocolVersion = 999,
            certFingerprint = "d".repeat(64)
        )
        assertFalse(registry.upsertFromBeacon(badVerBeacon, "192.168.1.11", nowMs = 1_000L))

        // 3. Valid remote beacon is added with lowercase fingerprint
        val remoteBeacon = DiscoveryBeacon(
            deviceId = "peer-win-001",
            alias = "Chen30",
            platform = "windows",
            tcpPort = ProtocolConstants.DEFAULT_PORT,
            protocolVersion = ProtocolConstants.PROTOCOL_VERSION,
            certFingerprint = "B".repeat(64)
        )
        assertTrue(registry.upsertFromBeacon(remoteBeacon, "192.168.1.42", nowMs = 1_000L))
        val initialPeers = registry.onlinePeers(nowMs = 1_000L)
        assertEquals(1, initialPeers.size)
        assertEquals("peer-win-001", initialPeers[0].deviceId)
        assertEquals("b".repeat(64), initialPeers[0].certFingerprint)
        assertFalse(initialPeers[0].manual)

        // 4. Manual peer is added and protected from spoofed UDP beacons
        val manualPeer = DiscoveredPeer(
            deviceId = "manual-win-002",
            alias = "ManualPC",
            platform = "windows",
            ip = "192.168.1.99",
            tcpPort = ProtocolConstants.DEFAULT_PORT,
            certFingerprint = "C".repeat(64),
            lastSeenMs = 1_000L,
            manual = false
        )
        registry.addManualPeer(manualPeer)
        assertEquals(2, registry.onlinePeers(nowMs = 1_000L).size)

        val spoofedBeacon = DiscoveryBeacon(
            deviceId = "manual-win-002",
            alias = "EvilSpoofer",
            platform = "linux",
            tcpPort = 9999,
            protocolVersion = ProtocolConstants.PROTOCOL_VERSION,
            certFingerprint = "e".repeat(64)
        )
        assertFalse(registry.upsertFromBeacon(spoofedBeacon, "10.0.0.66", nowMs = 2_000L))
        val storedManual = registry.onlinePeers(nowMs = 2_000L)
            .first { it.deviceId == "manual-win-002" }
        assertTrue(storedManual.manual)
        assertEquals("192.168.1.99", storedManual.ip)
        assertEquals(ProtocolConstants.DEFAULT_PORT, storedManual.tcpPort)
        assertEquals("c".repeat(64), storedManual.certFingerprint)
        assertEquals("ManualPC", storedManual.alias)

        // 5. At exactly 12_000 ms elapsed, non-manual peer is still alive
        assertFalse(registry.expireStale(nowMs = 13_000L))
        assertEquals(2, registry.onlinePeers(nowMs = 13_000L).size)

        // 6. At 12_001 ms elapsed, non-manual peer expires while manual peer survives
        assertTrue(registry.expireStale(nowMs = 13_001L))
        val remaining = registry.onlinePeers(nowMs = 13_001L)
        assertEquals(1, remaining.size)
        assertEquals("manual-win-002", remaining[0].deviceId)
        assertTrue(remaining[0].manual)
    }

    @Test
    fun testConfigRepositoryPersistenceAndTargetResolution() {
        val cfgDir = tempFolder.newFolder("config-repo")
        val repo = ConfigRepository(cfgDir, defaultSaveDir = "/tmp/lt", defaultAlias = "MyAndroid")
        val initialId = repo.snapshot().deviceId
        assertTrue(initialId.isNotBlank())

        val p1 = TrustedPeer("peer-1", "PC-1", "windows", "A".repeat(64))
        val p2 = TrustedPeer("peer-2", "PC-2", "windows", "B".repeat(64))
        val p3 = TrustedPeer("peer-3", "PC-3", "windows", "C".repeat(64))

        repo.upsertTrustedPeer(p1)
        assertTrue(repo.isTrustedFingerprint("a".repeat(64)))
        assertEquals("peer-1", repo.snapshot().defaultTargetDeviceId)

        repo.upsertTrustedPeer(p2)
        repo.upsertTrustedPeer(p3)

        assertEquals(TargetResolution.NoOnlinePeer, repo.resolveDefaultTarget(emptyList()))
        assertEquals(TargetResolution.NoOnlinePeer, repo.resolveDefaultTarget(listOf("untrusted")))
        assertEquals(
            TargetResolution.Target("peer-1"),
            repo.resolveDefaultTarget(listOf("peer-2", "peer-1"))
        )
        assertEquals(
            TargetResolution.Target("peer-2"),
            repo.resolveDefaultTarget(listOf("peer-2", "untrusted"))
        )
        assertEquals(
            TargetResolution.Ambiguous(listOf("peer-2", "peer-3")),
            repo.resolveDefaultTarget(listOf("peer-2", "peer-3"))
        )

        repo.update { it.copy(defaultTargetDeviceId = "peer-3") }
        assertEquals(
            TargetResolution.Target("peer-3"),
            repo.resolveDefaultTarget(listOf("peer-2", "peer-3"))
        )

        // Reload from disk and verify persistence
        val reloaded = ConfigRepository(cfgDir, defaultSaveDir = "/tmp/lt", defaultAlias = "Other")
        assertEquals(initialId, reloaded.snapshot().deviceId)
        assertEquals("peer-3", reloaded.snapshot().defaultTargetDeviceId)
        assertEquals(3, reloaded.snapshot().trustedPeers.size)
        assertEquals("a".repeat(64), reloaded.findTrustedByFingerprint("A".repeat(64))?.certFingerprint)

        reloaded.removeTrustedPeer("peer-3")
        assertEquals(2, reloaded.snapshot().trustedPeers.size)
        assertEquals(null, reloaded.snapshot().defaultTargetDeviceId)
    }

    @Test
    fun testUntrustedPeerRejectedWith403() = runBlocking {
        startHarness().use { harness ->
            val srcDir = tempFolder.newFolder("untrusted-src")
            val secretFile = File(srcDir, "secret.txt").apply {
                writeBytes("untrusted payload".toByteArray(Charsets.UTF_8))
            }

            try {
                harness.client.sendFile(
                    host = "127.0.0.1",
                    port = harness.port,
                    expectedServerFp = harness.serverFp,
                    file = secretFile,
                    relativePath = "secret.txt"
                )
                fail("Untrusted peer must be rejected on file transfer")
            } catch (e: ClientException.HttpStatusException) {
                assertEquals(403, e.code)
            }

            val payload = "hi".toByteArray(Charsets.UTF_8)
            val clip = ClipboardEvent(
                eventId = "evt-untrusted-1",
                originDeviceId = CLIENT_DEVICE_ID,
                contentType = "text/plain",
                contentHash = TransferHashing.sha256Hex(payload),
                timestampMs = 1_766_820_000_000L,
                payloadBase64 = Base64.getEncoder().encodeToString(payload)
            )
            try {
                harness.client.sendClipboard(
                    host = "127.0.0.1",
                    port = harness.port,
                    expectedServerFp = harness.serverFp,
                    event = clip
                )
                fail("Untrusted peer must be rejected on clipboard")
            } catch (e: ClientException.HttpStatusException) {
                assertEquals(403, e.code)
            }
        }
    }

    @Test
    fun testPairingThenResumableTransferAfterMidwayCancel() = runBlocking {
        startHarness().use { harness ->
            // 1. Generate 6-digit PIN and verify wrong PIN fails with 401
            val pin = harness.server.generatePairPin()
            assertEquals(6, pin.length)
            assertTrue(pin.all { it.isDigit() })
            val pinInfo = harness.server.activePinInfo()
            assertNotNull(pinInfo)
            assertEquals(pin, pinInfo?.first)

            val wrongPin = if (pin == "000000") "111111" else "000000"
            try {
                harness.client.pair(
                    "127.0.0.1",
                    harness.port,
                    PairRequest(
                        deviceId = CLIENT_DEVICE_ID,
                        alias = CLIENT_ALIAS,
                        platform = "android",
                        certFingerprint = harness.clientIdentity.fingerprintSha256,
                        pin = wrongPin
                    )
                )
                fail("Wrong PIN must fail with HTTP 401")
            } catch (e: ClientException.HttpStatusException) {
                assertEquals(401, e.code)
            }

            // 2. Valid PIN pairing succeeds
            val pairReq = PairRequest(
                deviceId = CLIENT_DEVICE_ID,
                alias = CLIENT_ALIAS,
                platform = "android",
                certFingerprint = harness.clientIdentity.fingerprintSha256,
                pin = pin
            )
            val pairResp = harness.client.pair("127.0.0.1", harness.port, pairReq)
            assertTrue(pairResp.accepted)
            assertEquals(harness.serverFp, pairResp.certFingerprint)
            assertTrue(harness.events.any { it is ServerEvent.PeerPaired })

            // PIN is single-use: reusing must fail with 401
            try {
                harness.client.pair("127.0.0.1", harness.port, pairReq)
                fail("Reused PIN must fail with HTTP 401")
            } catch (e: ClientException.HttpStatusException) {
                assertEquals(401, e.code)
            }

            // 3. Create 10 MiB file (3 chunks: 4 MiB + 4 MiB + 2 MiB)
            val srcDir = tempFolder.newFolder("resumable-src")
            val fileSize = 10 * 1024 * 1024
            val payload = ByteArray(fileSize) { i ->
                ((i * 31 + 17) and 0xFF).toByte()
            }
            val originalSha = TransferHashing.sha256Hex(payload)
            val srcFile = File(srcDir, "big_video.bin").apply { writeBytes(payload) }

            // 4. Attempt 1: cancel after first 4 MiB chunk finishes
            val control1 = TransferControl()
            val cancelledOnce = AtomicBoolean(false)
            try {
                harness.client.sendFile(
                    host = "127.0.0.1",
                    port = harness.port,
                    expectedServerFp = harness.serverFp,
                    file = srcFile,
                    relativePath = "big_video.bin",
                    control = control1
                ) { p: SendProgress ->
                    if (p.bytesSent >= ProtocolConstants.CHUNK_SIZE &&
                        p.state == TransferState.ACTIVE &&
                        cancelledOnce.compareAndSet(false, true)
                    ) {
                        control1.cancel()
                    }
                }
                fail("First transfer attempt should have been cancelled midway")
            } catch (_: ClientException.CancelledException) {
                // Expected
            }

            val finalFile = File(harness.serverSaveDir, "big_video.bin")
            assertFalse("Incomplete transfer must not exist at final path", finalFile.exists())
            val tmpDir = File(harness.serverSaveDir, ProtocolConstants.TMP_DIR_NAME)
            assertTrue("Staging directory must exist after cancel", tmpDir.isDirectory)

            // 5. Attempt 2: resume transfer and assert completed chunk(s) skipped and SHA-256 matches
            val firstReportedBytes = AtomicLong(-1L)
            val transferId = harness.client.sendFile(
                host = "127.0.0.1",
                port = harness.port,
                expectedServerFp = harness.serverFp,
                file = srcFile,
                relativePath = "big_video.bin",
                control = TransferControl()
            ) { p: SendProgress ->
                firstReportedBytes.compareAndSet(-1L, p.bytesSent)
            }

            assertTrue(transferId.isNotEmpty())
            assertTrue(
                "Resume should start with >= 4 MiB already completed, got ${firstReportedBytes.get()}",
                firstReportedBytes.get() >= ProtocolConstants.CHUNK_SIZE
            )
            assertTrue("Final file must exist after resume completes", finalFile.exists())
            assertEquals(fileSize.toLong(), finalFile.length())
            assertEquals(originalSha, TransferHashing.sha256FileHex(finalFile))

            val fileReceived = harness.events
                .filterIsInstance<ServerEvent.FileReceived>()
                .firstOrNull { it.fileName == "big_video.bin" }
            assertNotNull("Expected ServerEvent.FileReceived", fileReceived)
            assertEquals(fileSize.toLong(), fileReceived?.fileSize)
            assertEquals(CLIENT_ALIAS, fileReceived?.peerAlias)
        }
    }

    @Test
    fun testCorruptedChunkHttp400AndRetrySucceeds() = runBlocking {
        startHarness().use { harness ->
            harness.pairClient()

            val okHttp = harness.clientIdentity.createPinnedOkHttpClient(harness.serverFp)
            val base = "https://127.0.0.1:${harness.port}"
            val jsonType = "application/json; charset=utf-8".toMediaType()
            val binType = "application/octet-stream".toMediaType()

            try {
                val payload = "LocalTransfer integrity verified chunk payload!".toByteArray(Charsets.UTF_8)
                val expectedHash = TransferHashing.sha256Hex(payload)
                val transferId = "tx_http_corrupt_001"

                val initReq = TransferInitRequest(
                    transferId = transferId,
                    fileName = "verified.txt",
                    relativePath = "verified.txt",
                    fileSize = payload.size.toLong(),
                    chunkSize = 1024L,
                    totalChunks = 1L,
                    fileSha256 = expectedHash
                )

                // Init transfer -> 200
                okHttp.newCall(
                    Request.Builder()
                        .url("$base/api/v1/transfers/init")
                        .post(ProtocolJson.encodeToString(initReq).toRequestBody(jsonType))
                        .build()
                ).execute().use { resp ->
                    assertEquals(200, resp.code)
                    val initData = ProtocolJson.decodeFromString<TransferInitResponse>(resp.body!!.string())
                    assertTrue(initData.completedChunks.isEmpty())
                }

                // Missing X-Chunk-Sha256 header -> 400
                okHttp.newCall(
                    Request.Builder()
                        .url("$base/api/v1/transfers/$transferId/chunks/0")
                        .put(payload.toRequestBody(binType))
                        .build()
                ).execute().use { resp ->
                    assertEquals(400, resp.code)
                }

                // Corrupted chunk with original hash -> 400
                val corrupted = payload.copyOf()
                corrupted[0] = (corrupted[0].toInt() xor 0xFF).toByte()
                okHttp.newCall(
                    Request.Builder()
                        .url("$base/api/v1/transfers/$transferId/chunks/0")
                        .header("X-Chunk-Sha256", expectedHash)
                        .put(corrupted.toRequestBody(binType))
                        .build()
                ).execute().use { resp ->
                    assertEquals(400, resp.code)
                }

                // Re-init confirms chunk 0 was NOT recorded as completed
                okHttp.newCall(
                    Request.Builder()
                        .url("$base/api/v1/transfers/init")
                        .post(ProtocolJson.encodeToString(initReq).toRequestBody(jsonType))
                        .build()
                ).execute().use { resp ->
                    assertEquals(200, resp.code)
                    val reInit = ProtocolJson.decodeFromString<TransferInitResponse>(resp.body!!.string())
                    assertTrue(reInit.completedChunks.isEmpty())
                }

                // Retry with valid chunk -> 200
                okHttp.newCall(
                    Request.Builder()
                        .url("$base/api/v1/transfers/$transferId/chunks/0")
                        .header("X-Chunk-Sha256", expectedHash)
                        .put(payload.toRequestBody(binType))
                        .build()
                ).execute().use { resp ->
                    assertEquals(200, resp.code)
                }

                // Complete transfer -> 200 and verify file bytes
                val completeReq = TransferCompleteRequest(fileSha256 = expectedHash)
                okHttp.newCall(
                    Request.Builder()
                        .url("$base/api/v1/transfers/$transferId/complete")
                        .post(ProtocolJson.encodeToString(completeReq).toRequestBody(jsonType))
                        .build()
                ).execute().use { resp ->
                    assertEquals(200, resp.code)
                }

                val savedFile = File(harness.serverSaveDir, "verified.txt")
                assertTrue(savedFile.isFile)
                assertArrayEquals(payload, savedFile.readBytes())
            } finally {
                okHttp.connectionPool.evictAll()
                okHttp.dispatcher.executorService.shutdown()
            }
        }
    }

    @Test
    fun testClipboardOver20MiBRejectedWith413() = runBlocking {
        startHarness().use { harness ->
            harness.pairClient()

            val oversized = ByteArray(ProtocolConstants.MAX_CLIPBOARD_IMAGE_BYTES + 1) { 0xAB.toByte() }
            val event = ClipboardEvent(
                eventId = "evt-oversized-1",
                originDeviceId = CLIENT_DEVICE_ID,
                contentType = "image/png",
                contentHash = TransferHashing.sha256Hex(oversized),
                timestampMs = 1_766_820_001_000L,
                payloadBase64 = Base64.getEncoder().encodeToString(oversized)
            )

            try {
                harness.client.sendClipboard(
                    host = "127.0.0.1",
                    port = harness.port,
                    expectedServerFp = harness.serverFp,
                    event = event
                )
                fail("Clipboard payload > 20 MiB must be rejected with HTTP 413")
            } catch (e: ClientException.HttpStatusException) {
                assertEquals(413, e.code)
            }

            assertTrue(
                "Oversized clipboard must not emit ClipboardReceived event",
                harness.events.none { it is ServerEvent.ClipboardReceived }
            )
        }
    }

    @Test
    fun testClipboardTextDeliveredToTrustedPeer() = runBlocking {
        startHarness().use { harness ->
            harness.pairClient()

            val textBytes = "Hello LocalTransfer Clipboard!".toByteArray(Charsets.UTF_8)
            val event = ClipboardEvent(
                eventId = "evt-text-001",
                originDeviceId = CLIENT_DEVICE_ID,
                contentType = "text/plain",
                contentHash = TransferHashing.sha256Hex(textBytes),
                timestampMs = 1_766_820_002_000L,
                payloadBase64 = Base64.getEncoder().encodeToString(textBytes)
            )

            harness.client.sendClipboard(
                host = "127.0.0.1",
                port = harness.port,
                expectedServerFp = harness.serverFp,
                event = event
            )

            val received = harness.events
                .filterIsInstance<ServerEvent.ClipboardReceived>()
                .firstOrNull()
            assertNotNull("Expected ServerEvent.ClipboardReceived", received)
            assertEquals(event, received?.event)
            assertEquals(CLIENT_ALIAS, received?.peerAlias)
        }
    }

    @Test
    fun testChunkedBodyOverflowRejectedWith413() = runBlocking {
        startHarness().use { harness ->
            harness.pairClient()

            val (sslContext, _) = harness.clientIdentity.createClientSslContext(harness.serverFp)
            (sslContext.socketFactory.createSocket("127.0.0.1", harness.port) as SSLSocket).use { socket ->
                socket.soTimeout = 5_000
                socket.startHandshake()

                val craftedRequest = buildString {
                    append("POST /api/v1/transfers/init HTTP/1.1\r\n")
                    append("Host: 127.0.0.1:${harness.port}\r\n")
                    append("Transfer-Encoding: chunked\r\n")
                    append("Content-Type: application/json\r\n")
                    append("\r\n")
                    append("1\r\n")
                    append("a\r\n")
                    append("7fffffffffffffff\r\n")
                }
                socket.outputStream.write(craftedRequest.toByteArray(Charsets.ISO_8859_1))
                socket.outputStream.flush()

                val statusLine = BufferedReader(InputStreamReader(socket.inputStream, Charsets.ISO_8859_1))
                    .readLine()
                assertNotNull("Expected HTTP status line from server", statusLine)
                assertTrue(
                    "Expected HTTP 413 Payload Too Large for overflowing chunk size, got: $statusLine",
                    statusLine?.startsWith("HTTP/1.1 413 ") == true
                )
            }
        }
    }

    companion object {
        private const val CLIENT_DEVICE_ID = "dev-and-test-001"
        private const val CLIENT_ALIAS = "Test-Android"
    }
}

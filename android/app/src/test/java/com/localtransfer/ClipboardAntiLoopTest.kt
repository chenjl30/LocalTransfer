package com.localtransfer

import com.localtransfer.clipboard.AntiLoopGuard
import com.localtransfer.crypto.TlsIdentity
import com.localtransfer.net.ChunkDataSource
import com.localtransfer.net.LanHttpClient
import com.localtransfer.net.LanHttpServer
import com.localtransfer.protocol.PairRequest
import com.localtransfer.storage.ConfigRepository
import com.localtransfer.storage.TransferHashing
import com.localtransfer.storage.TransferStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicLong

class ClipboardAntiLoopTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun testAntiLoopSuppressesIdenticalHashWithinWindow() {
        val clock = AtomicLong(10_000L)
        val guard = AntiLoopGuard(windowMs = 2_000L, clockMs = { clock.get() })

        val hash = "a".repeat(64)
        assertFalse(guard.shouldIgnore(hash))

        guard.recordApplied(hash)
        assertTrue("Identical hash at 0ms elapsed must be suppressed", guard.shouldIgnore(hash))

        clock.set(11_000L)
        assertTrue("Identical hash at 1000ms elapsed must be suppressed", guard.shouldIgnore(hash))

        clock.set(11_999L)
        assertTrue("Identical hash at 1999ms elapsed must be suppressed", guard.shouldIgnore(hash))
    }

    @Test
    fun testAntiLoopAllowsDifferentHashImmediately() {
        val clock = AtomicLong(20_000L)
        val guard = AntiLoopGuard(windowMs = 2_000L, clockMs = { clock.get() })

        val hashA = "a".repeat(64)
        val hashB = "b".repeat(64)

        guard.recordApplied(hashA)
        assertTrue(guard.shouldIgnore(hashA))
        assertFalse("Different hash must be allowed immediately", guard.shouldIgnore(hashB))
        assertTrue("Checking a different hash must not clear the active suppression", guard.shouldIgnore(hashA))
    }

    @Test
    fun testAntiLoopExpiresAfterWindow() {
        val clock = AtomicLong(30_000L)
        val guard = AntiLoopGuard(windowMs = 2_000L, clockMs = { clock.get() })

        val hash = "c".repeat(64)
        guard.recordApplied(hash)
        assertTrue(guard.shouldIgnore(hash))

        clock.set(32_000L)
        assertFalse("Hash must expire once elapsed reaches windowMs", guard.shouldIgnore(hash))

        clock.set(35_000L)
        assertFalse("Hash must stay expired after window", guard.shouldIgnore(hash))
    }

    @Test
    fun testAntiLoopIsCaseInsensitive() {
        val clock = AtomicLong(40_000L)
        val guard = AntiLoopGuard(windowMs = 2_000L, clockMs = { clock.get() })

        val upper = "ABCDEF0123456789".repeat(4)
        val lower = upper.lowercase()
        val mixed = "AbCdEf0123456789".repeat(4)

        guard.recordApplied(upper)
        assertTrue("Lowercase hash must match uppercase recorded hash", guard.shouldIgnore(lower))
        assertTrue("Mixed-case hash must match uppercase recorded hash", guard.shouldIgnore("  $mixed  "))

        clock.set(42_001L)
        assertFalse(guard.shouldIgnore(lower))
    }

    @Test
    fun testSendDataSourceTransfersCustomChunkSourceEndToEnd() = runBlocking {
        val serverCfgDir = tempFolder.newFolder("ds-server-cfg")
        val serverSaveDir = tempFolder.newFolder("ds-server-save")
        val clientCfgDir = tempFolder.newFolder("ds-client-cfg")

        val configRepo = ConfigRepository(
            configDir = serverCfgDir,
            defaultSaveDir = serverSaveDir.absolutePath,
            defaultAlias = "DS-Server"
        )
        val serverIdentity = TlsIdentity.loadOrGenerate(serverCfgDir, configRepo.snapshot().deviceId)
        val clientIdentity = TlsIdentity.loadOrGenerate(clientCfgDir, "ds-client-01")
        val server = LanHttpServer(
            configRepo = configRepo,
            transferStore = TransferStore(serverSaveDir),
            tlsIdentity = serverIdentity,
            onEvent = {}
        )
        val serverScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        try {
            val port = server.start(0, serverScope)
            val client = LanHttpClient(clientIdentity)

            val pin = server.generatePairPin()
            val pairResp = client.pair(
                host = "127.0.0.1",
                port = port,
                req = PairRequest(
                    deviceId = "ds-client-01",
                    alias = "DS-Client",
                    platform = "android",
                    certFingerprint = clientIdentity.fingerprintSha256,
                    pin = pin
                )
            )
            assertTrue(pairResp.accepted)

            val payload = ByteArray(5 * 1024 * 1024 + 123) { i -> ((i * 13 + 7) and 0xFF).toByte() }
            val inMemorySource = object : ChunkDataSource {
                override val fileName: String = "streamed_uri.bin"
                override val fileSize: Long = payload.size.toLong()

                override fun readAt(offset: Long, length: Int): ByteArray {
                    return payload.copyOfRange(offset.toInt(), offset.toInt() + length)
                }

                override fun sha256Hex(): String = TransferHashing.sha256Hex(payload)

                override fun quickFingerprint(): String {
                    val window = 64 * 1024
                    val digest = MessageDigest.getInstance("SHA-256")
                    digest.update(payload, 0, window)
                    digest.update(payload, payload.size - window, window)
                    val sizeBe = ByteBuffer.allocate(8)
                        .order(ByteOrder.BIG_ENDIAN)
                        .putLong(payload.size.toLong())
                        .array()
                    digest.update(sizeBe)
                    return digest.digest().joinToString("") { "%02x".format(it) }
                }
            }

            val transferId = client.sendDataSource(
                host = "127.0.0.1",
                port = port,
                expectedServerFp = serverIdentity.fingerprintSha256,
                source = inMemorySource,
                relativePath = "streamed_uri.bin"
            )
            assertTrue(transferId.isNotEmpty())

            val saved = File(serverSaveDir, "streamed_uri.bin")
            assertTrue("Saved file must exist", saved.isFile)
            assertEquals(payload.size.toLong(), saved.length())
            assertArrayEquals(payload, saved.readBytes())
        } finally {
            server.stop()
            serverScope.cancel()
        }
    }
}

package com.localtransfer.net

import com.localtransfer.protocol.DiscoveryBeacon
import com.localtransfer.protocol.ProtocolConstants
import com.localtransfer.protocol.ProtocolJson
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.SocketException
import java.util.Locale

data class DiscoveredPeer(
    val deviceId: String,
    val alias: String,
    val platform: String,
    val ip: String,
    val tcpPort: Int,
    val certFingerprint: String,
    val lastSeenMs: Long,
    val manual: Boolean = false
)

class PeerRegistry(
    private val selfDeviceId: String,
    private val expiryMs: Long = DEFAULT_EXPIRY_MS
) {
    private val lock = Any()
    private val peers = LinkedHashMap<String, DiscoveredPeer>()

    fun upsertFromBeacon(
        beacon: DiscoveryBeacon,
        ip: String,
        nowMs: Long = System.currentTimeMillis()
    ): Boolean = synchronized(lock) {
        if (beacon.deviceId.isBlank() ||
            beacon.deviceId == selfDeviceId ||
            beacon.tcpPort !in 1..65535 ||
            beacon.protocolVersion != ProtocolConstants.PROTOCOL_VERSION ||
            ip.isBlank()
        ) {
            return@synchronized false
        }

        val normalizedFp = beacon.certFingerprint.trim().lowercase(Locale.US)
        val existing = peers[beacon.deviceId]

        // Protect manually added peers from spoofed LAN beacons overwriting endpoint or certificate.
        if (existing != null && existing.manual) {
            if (existing.ip == ip &&
                existing.tcpPort == beacon.tcpPort &&
                existing.certFingerprint == normalizedFp
            ) {
                peers[beacon.deviceId] = existing.copy(lastSeenMs = nowMs)
            }
            return@synchronized false
        }

        val updated = DiscoveredPeer(
            deviceId = beacon.deviceId,
            alias = beacon.alias,
            platform = beacon.platform,
            ip = ip,
            tcpPort = beacon.tcpPort,
            certFingerprint = normalizedFp,
            lastSeenMs = nowMs,
            manual = false
        )

        val changed = existing == null ||
            existing.alias != updated.alias ||
            existing.platform != updated.platform ||
            existing.ip != updated.ip ||
            existing.tcpPort != updated.tcpPort ||
            existing.certFingerprint != updated.certFingerprint ||
            existing.manual != updated.manual

        peers[beacon.deviceId] = updated
        changed
    }

    fun addManualPeer(peer: DiscoveredPeer) = synchronized(lock) {
        if (peer.deviceId.isBlank() || peer.deviceId == selfDeviceId) {
            return@synchronized
        }
        val normalized = peer.copy(
            certFingerprint = peer.certFingerprint.trim().lowercase(Locale.US),
            manual = true
        )
        peers[normalized.deviceId] = normalized
    }

    fun removeManualPeer(deviceId: String): Boolean = synchronized(lock) {
        val existing = peers[deviceId]
        if (existing != null && existing.manual) {
            peers.remove(deviceId)
            true
        } else {
            false
        }
    }

    fun expireStale(nowMs: Long = System.currentTimeMillis()): Boolean = synchronized(lock) {
        val before = peers.size
        val iterator = peers.entries.iterator()
        while (iterator.hasNext()) {
            val peer = iterator.next().value
            if (!peer.manual && (nowMs - peer.lastSeenMs) > expiryMs) {
                iterator.remove()
            }
        }
        peers.size != before
    }

    fun onlinePeers(nowMs: Long = System.currentTimeMillis()): List<DiscoveredPeer> = synchronized(lock) {
        peers.values
            .filter { peer -> peer.manual || (nowMs - peer.lastSeenMs) <= expiryMs }
            .sortedWith(
                compareBy<DiscoveredPeer> { it.alias.lowercase(Locale.US) }
                    .thenBy { it.deviceId }
            )
    }

    companion object {
        const val DEFAULT_EXPIRY_MS: Long = 12_000L
    }
}

class LanDiscovery(
    private val selfBeacon: DiscoveryBeacon,
    private val listenPort: Int,
    private val onPeersChanged: (List<DiscoveredPeer>) -> Unit
) {
    private val registry = PeerRegistry(selfBeacon.deviceId)
    private val lifecycleLock = Any()

    @Volatile
    private var socket: DatagramSocket? = null
    private var discoveryJob: Job? = null

    fun start(scope: CoroutineScope) = synchronized(lifecycleLock) {
        stopLocked()

        val sock = DatagramSocket(null).apply {
            reuseAddress = true
            broadcast = true
            bind(InetSocketAddress(listenPort))
        }
        socket = sock

        val supervisor = SupervisorJob(scope.coroutineContext[Job])
        val discoveryScope = CoroutineScope(scope.coroutineContext + supervisor + Dispatchers.IO)
        discoveryJob = supervisor

        discoveryScope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                awaitCancellation()
            } finally {
                runCatching { sock.close() }
            }
        }

        val beaconBytes = ProtocolJson.encodeToString(selfBeacon).toByteArray(Charsets.UTF_8)

        discoveryScope.launch {
            val buf = ByteArray(MAX_UDP_PACKET_BYTES)
            while (isActive && !sock.isClosed) {
                val packet = DatagramPacket(buf, buf.size)
                try {
                    sock.receive(packet)
                } catch (_: SocketException) {
                    if (sock.isClosed || !isActive) break else continue
                } catch (_: IOException) {
                    if (sock.isClosed || !isActive) break else continue
                }

                val ip = packet.address?.hostAddress ?: continue
                val raw = String(packet.data, packet.offset, packet.length, Charsets.UTF_8)
                val beacon = try {
                    ProtocolJson.decodeFromString<DiscoveryBeacon>(raw)
                } catch (_: Exception) {
                    continue
                }

                if (registry.upsertFromBeacon(beacon, ip)) {
                    onPeersChanged(registry.onlinePeers())
                }
            }
        }

        val targetPort = if (listenPort == 0) sock.localPort else listenPort
        discoveryScope.launch {
            while (isActive && !sock.isClosed) {
                val targets = collectBroadcastTargets()
                for (target in targets) {
                    if (!isActive || sock.isClosed) break
                    try {
                        val packet = DatagramPacket(beaconBytes, beaconBytes.size, target, targetPort)
                        sock.send(packet)
                    } catch (_: IOException) {
                        // Ignore per-interface send errors (e.g., interface went down or lacks route)
                    }
                }
                delay(BEACON_INTERVAL_MS)
            }
        }

        discoveryScope.launch {
            while (isActive && !sock.isClosed) {
                delay(EXPIRY_TICK_MS)
                if (registry.expireStale()) {
                    onPeersChanged(registry.onlinePeers())
                }
            }
        }
    }

    fun onlinePeers(): List<DiscoveredPeer> = registry.onlinePeers()

    fun addManualPeer(peer: DiscoveredPeer) {
        registry.addManualPeer(peer)
        onPeersChanged(registry.onlinePeers())
    }

    fun stop() = synchronized(lifecycleLock) {
        stopLocked()
    }

    private fun stopLocked() {
        val job = discoveryJob
        discoveryJob = null
        job?.cancel()

        val currentSocket = socket
        socket = null
        runCatching { currentSocket?.close() }
    }

    private fun collectBroadcastTargets(): List<InetAddress> {
        val targets = LinkedHashSet<InetAddress>()
        try {
            targets.add(InetAddress.getByName("255.255.255.255"))
        } catch (_: Exception) {
            // Unreachable fallback
        }
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces()
            if (interfaces != null) {
                while (interfaces.hasMoreElements()) {
                    val iface = interfaces.nextElement()
                    val active = try {
                        iface.isUp && !iface.isLoopback
                    } catch (_: SocketException) {
                        false
                    }
                    if (!active) continue
                    for (ifaceAddr in iface.interfaceAddresses) {
                        val addr = ifaceAddr.address
                        val bcast = ifaceAddr.broadcast
                        if (addr is Inet4Address && bcast != null) {
                            targets.add(bcast)
                        }
                    }
                }
            }
        } catch (_: Exception) {
            // Fall back to global 255.255.255.255 broadcast
        }
        return targets.toList()
    }

    companion object {
        const val BEACON_INTERVAL_MS: Long = 3_000L
        private const val EXPIRY_TICK_MS: Long = 2_000L
        private const val MAX_UDP_PACKET_BYTES: Int = 4096
    }
}

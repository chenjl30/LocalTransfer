package com.localtransfer.storage

import com.localtransfer.protocol.ProtocolConstants
import com.localtransfer.protocol.ProtocolJson
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.io.FileOutputStream
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Locale
import java.util.UUID
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.write

@Serializable
data class TrustedPeer(
    @SerialName("device_id") val deviceId: String,
    @SerialName("alias") val alias: String,
    @SerialName("platform") val platform: String,
    @SerialName("cert_fingerprint") val certFingerprint: String,
    @SerialName("clipboard_sync") val clipboardSync: Boolean = true,
    @SerialName("last_ip") val lastIp: String? = null,
    @SerialName("last_port") val lastPort: Int? = null
)

@Serializable
data class AppConfig(
    @SerialName("device_id") val deviceId: String = "",
    @SerialName("alias") val alias: String = "",
    @SerialName("port") val port: Int = ProtocolConstants.DEFAULT_PORT,
    @SerialName("save_dir") val saveDir: String = "/storage/emulated/0/Download/LocalTransfer",
    @SerialName("auto_accept") val autoAccept: Boolean = true,
    @SerialName("clipboard_sync_enabled") val clipboardSyncEnabled: Boolean = true,
    @SerialName("default_target_device_id") val defaultTargetDeviceId: String? = null,
    @SerialName("trusted_peers") val trustedPeers: List<TrustedPeer> = emptyList()
)

sealed class TargetResolution {
    data class Target(val deviceId: String) : TargetResolution()
    data class Ambiguous(val deviceIds: List<String>) : TargetResolution()
    data object NoOnlinePeer : TargetResolution()
}

class ConfigRepository(
    private val configDir: File,
    private val defaultSaveDir: String = "/storage/emulated/0/Download/LocalTransfer",
    private val defaultAlias: String = "Android"
) {
    private val lock = ReentrantReadWriteLock()
    private val configFile = File(configDir, CONFIG_FILE_NAME)
    private var currentConfig: AppConfig

    init {
        ensureDir(configDir)
        val (loaded, needsSave) = loadInitialConfig()
        val normalized = normalizeConfig(loaded)
        currentConfig = normalized
        if (needsSave || normalized != loaded) {
            saveAtomic(normalized)
        }
    }

    fun snapshot(): AppConfig = lock.read { currentConfig }

    fun update(transform: (AppConfig) -> AppConfig): AppConfig = lock.write {
        val updated = normalizeConfig(transform(currentConfig))
        saveAtomic(updated)
        currentConfig = updated
        updated
    }

    fun isTrustedFingerprint(fp: String): Boolean = lock.read {
        findTrustedLocked(fp) != null
    }

    fun findTrustedByFingerprint(fp: String): TrustedPeer? = lock.read {
        findTrustedLocked(fp)
    }

    fun upsertTrustedPeer(peer: TrustedPeer): AppConfig = lock.write {
        val normalizedPeer = peer.copy(
            certFingerprint = peer.certFingerprint.trim().lowercase(Locale.US)
        )
        val existingList = currentConfig.trustedPeers
        val existingIdx = existingList.indexOfFirst { it.deviceId == normalizedPeer.deviceId }
        val updatedPeers = if (existingIdx >= 0) {
            existingList.toMutableList().apply { set(existingIdx, normalizedPeer) }
        } else {
            existingList + normalizedPeer
        }
        val nextDefaultTarget = if (updatedPeers.size == 1 && currentConfig.defaultTargetDeviceId == null) {
            updatedPeers[0].deviceId
        } else {
            currentConfig.defaultTargetDeviceId
        }
        val updated = currentConfig.copy(
            trustedPeers = updatedPeers,
            defaultTargetDeviceId = nextDefaultTarget
        )
        saveAtomic(updated)
        currentConfig = updated
        updated
    }

    fun removeTrustedPeer(deviceId: String): AppConfig = lock.write {
        val updatedPeers = currentConfig.trustedPeers.filterNot { it.deviceId == deviceId }
        val nextDefaultTarget = if (currentConfig.defaultTargetDeviceId == deviceId) {
            if (updatedPeers.size == 1) updatedPeers[0].deviceId else null
        } else {
            currentConfig.defaultTargetDeviceId
        }
        val updated = currentConfig.copy(
            trustedPeers = updatedPeers,
            defaultTargetDeviceId = nextDefaultTarget
        )
        saveAtomic(updated)
        currentConfig = updated
        updated
    }

    fun resolveDefaultTarget(onlineDeviceIds: List<String>): TargetResolution = lock.read {
        val trustedIds = currentConfig.trustedPeers.mapTo(HashSet()) { it.deviceId }
        val onlineTrusted = onlineDeviceIds
            .asSequence()
            .filter { it in trustedIds }
            .distinct()
            .toList()

        if (onlineTrusted.isEmpty()) {
            return@read TargetResolution.NoOnlinePeer
        }

        val defaultId = currentConfig.defaultTargetDeviceId
        if (defaultId != null && defaultId in onlineTrusted) {
            return@read TargetResolution.Target(defaultId)
        }

        if (onlineTrusted.size == 1) {
            return@read TargetResolution.Target(onlineTrusted[0])
        }

        TargetResolution.Ambiguous(onlineTrusted)
    }

    private fun findTrustedLocked(fp: String): TrustedPeer? {
        val needle = fp.trim()
        if (needle.isEmpty()) return null
        return currentConfig.trustedPeers.firstOrNull {
            it.certFingerprint.equals(needle, ignoreCase = true)
        }
    }

    private fun loadInitialConfig(): Pair<AppConfig, Boolean> {
        if (!configFile.isFile) {
            return defaultAppConfig() to true
        }
        val raw = configFile.readText(Charsets.UTF_8).trim()
        if (raw.isEmpty()) {
            return defaultAppConfig() to true
        }
        val parsed = ConfigJson.decodeFromString<AppConfig>(raw)
        return parsed to false
    }

    private fun defaultAppConfig(): AppConfig = AppConfig(
        deviceId = UUID.randomUUID().toString(),
        alias = defaultAlias,
        port = ProtocolConstants.DEFAULT_PORT,
        saveDir = defaultSaveDir,
        autoAccept = true,
        clipboardSyncEnabled = true,
        defaultTargetDeviceId = null,
        trustedPeers = emptyList()
    )

    private fun normalizeConfig(cfg: AppConfig): AppConfig {
        val cleanDeviceId = cfg.deviceId.trim().ifEmpty { UUID.randomUUID().toString() }
        val cleanAlias = cfg.alias.trim().ifEmpty { defaultAlias }
        val cleanPort = if (cfg.port in 1..65535) cfg.port else ProtocolConstants.DEFAULT_PORT
        val cleanSaveDir = cfg.saveDir.trim().ifEmpty { defaultSaveDir }
        val cleanPeers = cfg.trustedPeers.map { peer ->
            val lower = peer.certFingerprint.trim().lowercase(Locale.US)
            if (peer.certFingerprint == lower) peer else peer.copy(certFingerprint = lower)
        }
        return cfg.copy(
            deviceId = cleanDeviceId,
            alias = cleanAlias,
            port = cleanPort,
            saveDir = cleanSaveDir,
            trustedPeers = cleanPeers
        )
    }

    private fun saveAtomic(cfg: AppConfig) {
        ensureDir(configDir)
        val bytes = ConfigJson.encodeToString(cfg).toByteArray(Charsets.UTF_8)
        val tmp = File(configDir, ".$CONFIG_FILE_NAME.${UUID.randomUUID()}.tmp")
        try {
            FileOutputStream(tmp).use { fos ->
                fos.write(bytes)
                fos.fd.sync()
            }
            try {
                Files.move(
                    tmp.toPath(),
                    configFile.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE
                )
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(
                    tmp.toPath(),
                    configFile.toPath(),
                    StandardCopyOption.REPLACE_EXISTING
                )
            }
        } catch (e: Exception) {
            tmp.delete()
            throw e
        }
    }

    companion object {
        private const val CONFIG_FILE_NAME = "config.json"

        private val ConfigJson: Json = Json(from = ProtocolJson) {
            prettyPrint = true
        }

        private fun ensureDir(dir: File) {
            if (!dir.exists() && !dir.mkdirs() && !dir.isDirectory) {
                throw IllegalStateException("Failed to create config directory: ${dir.absolutePath}")
            }
        }
    }
}

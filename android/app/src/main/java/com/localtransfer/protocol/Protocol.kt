package com.localtransfer.protocol

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

object ProtocolConstants {
    const val CHUNK_SIZE: Long = 4L * 1024L * 1024L
    const val DEFAULT_PORT: Int = 53327
    const val MAX_CLIPBOARD_IMAGE_BYTES: Int = 20 * 1024 * 1024
    const val PROTOCOL_VERSION: Int = 1
    const val STALE_PART_MAX_AGE_MILLIS: Long = 7L * 24L * 3600L * 1000L
    const val TMP_DIR_NAME: String = ".localtransfer-tmp"
}

@OptIn(ExperimentalSerializationApi::class)
val ProtocolJson: Json = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
    explicitNulls = true
}

@Serializable
data class DiscoveryBeacon(
    @SerialName("device_id") val deviceId: String,
    @SerialName("alias") val alias: String,
    @SerialName("platform") val platform: String,
    @SerialName("tcp_port") val tcpPort: Int,
    @SerialName("protocol_version") val protocolVersion: Int,
    @SerialName("cert_fingerprint") val certFingerprint: String
)

@Serializable
data class PairRequest(
    @SerialName("device_id") val deviceId: String,
    @SerialName("alias") val alias: String,
    @SerialName("platform") val platform: String,
    @SerialName("cert_fingerprint") val certFingerprint: String,
    @SerialName("pin") val pin: String
)

@Serializable
data class PairResponse(
    @SerialName("accepted") val accepted: Boolean,
    @SerialName("device_id") val deviceId: String,
    @SerialName("alias") val alias: String,
    @SerialName("platform") val platform: String,
    @SerialName("cert_fingerprint") val certFingerprint: String
)

@Serializable
data class TransferInitRequest(
    @SerialName("transfer_id") val transferId: String,
    @SerialName("file_name") val fileName: String,
    @SerialName("relative_path") val relativePath: String,
    @SerialName("file_size") val fileSize: Long,
    @SerialName("chunk_size") val chunkSize: Long,
    @SerialName("total_chunks") val totalChunks: Long,
    @SerialName("file_sha256") val fileSha256: String? = null
)

@Serializable
data class TransferInitResponse(
    @SerialName("transfer_id") val transferId: String,
    @SerialName("completed_chunks") val completedChunks: List<Long>,
    @SerialName("accepted") val accepted: Boolean
)

@Serializable
data class TransferCompleteRequest(
    @SerialName("file_sha256") val fileSha256: String? = null
)

@Serializable
data class TransferCompleteResponse(
    @SerialName("saved_path") val savedPath: String
)

@Serializable
data class ClipboardEvent(
    @SerialName("event_id") val eventId: String,
    @SerialName("origin_device_id") val originDeviceId: String,
    @SerialName("content_type") val contentType: String,
    @SerialName("content_hash") val contentHash: String,
    @SerialName("timestamp_ms") val timestampMs: Long,
    @SerialName("payload_base64") val payloadBase64: String
)

@Serializable
enum class TransferState {
    @SerialName("queued")
    QUEUED,

    @SerialName("active")
    ACTIVE,

    @SerialName("paused")
    PAUSED,

    @SerialName("interrupted")
    INTERRUPTED,

    @SerialName("completed")
    COMPLETED,

    @SerialName("failed")
    FAILED
}

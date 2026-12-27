package com.localtransfer.ui

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Phonelink
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.IntentCompat
import androidx.lifecycle.lifecycleScope
import com.localtransfer.LocalTransferApp
import com.localtransfer.service.TransferForegroundService
import com.localtransfer.storage.TargetResolution
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class ShareReceiverActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val app = application as LocalTransferApp
        if (!app.serviceRunning.value) {
            TransferForegroundService.start(this)
        }

        val action = intent?.action
        val sharedUris = extractSharedUris(intent)
        val sharedText = intent?.getStringExtra(Intent.EXTRA_TEXT)

        if (action == Intent.ACTION_SEND && sharedUris.isEmpty() && !sharedText.isNullOrBlank()) {
            lifecycleScope.launch {
                val count = runCatching { app.clipboardSyncManager.pushText(sharedText) }.getOrDefault(0)
                val msg = if (count > 0) {
                    "已发送文本到 $count 台设备"
                } else {
                    "未发现已配对在线设备"
                }
                Toast.makeText(applicationContext, msg, Toast.LENGTH_SHORT).show()
                finish()
            }
            return
        }

        if (sharedUris.isEmpty()) {
            Toast.makeText(applicationContext, "未识别到可发送的文件或文本", Toast.LENGTH_SHORT).show()
            finish()
            return
        }

        val onlineIds = app.onlinePeers.value.map { it.deviceId }
        when (val resolution = app.configRepo.resolveDefaultTarget(onlineIds)) {
            is TargetResolution.Target -> {
                openAndEnqueueUrisThenFinish(app, sharedUris, resolution.deviceId)
            }

            is TargetResolution.Ambiguous,
            TargetResolution.NoOnlinePeer -> {
                setContent {
                    MaterialTheme {
                        var isPreparing by remember { mutableStateOf(false) }
                        SharePeerPickerDialog(
                            app = app,
                            fileCount = sharedUris.size,
                            isPreparing = isPreparing,
                            onSelectPeer = { deviceId ->
                                if (isPreparing) return@SharePeerPickerDialog
                                isPreparing = true
                                openAndEnqueueUrisThenFinish(app, sharedUris, deviceId)
                            },
                            onOpenMain = {
                                startActivity(
                                    Intent(this@ShareReceiverActivity, MainActivity::class.java).apply {
                                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                                    }
                                )
                                finish()
                            },
                            onDismiss = {
                                if (!isPreparing) finish()
                            }
                        )
                    }
                }
            }
        }
    }

    /**
     * Opens ParcelFileDescriptor-backed ChunkDataSources BEFORE finish() so Android does not
     * revoke temporary FLAG_GRANT_READ_URI_PERMISSION grants while opening on Dispatchers.IO.
     */
    private fun openAndEnqueueUrisThenFinish(
        app: LocalTransferApp,
        uris: List<Uri>,
        targetDeviceId: String
    ) {
        lifecycleScope.launch {
            val queued = withContext(Dispatchers.IO) {
                if (app.resolvePeerEndpoint(targetDeviceId) == null) {
                    return@withContext 0
                }
                var count = 0
                for (uri in uris) {
                    val localPath = app.resolveLocalPathFromUri(uri, contentResolver)
                    val source = runCatching {
                        app.openUriDataSource(uri, contentResolver)
                    }.getOrNull() ?: continue
                    if (app.enqueueSendDataSource(source, targetDeviceId, localPath = localPath) != null) {
                        count++
                    }
                }
                count
            }
            val msg = if (queued > 0) {
                "正在发送 $queued 个文件"
            } else {
                "目标设备不可达或无法读取文件"
            }
            Toast.makeText(applicationContext, msg, Toast.LENGTH_SHORT).show()
            finish()
        }
    }

    private fun extractSharedUris(incoming: Intent?): List<Uri> {
        if (incoming == null) return emptyList()
        val result = LinkedHashSet<Uri>()

        when (incoming.action) {
            Intent.ACTION_SEND -> {
                IntentCompat.getParcelableExtra(incoming, Intent.EXTRA_STREAM, Uri::class.java)
                    ?.let { result.add(it) }
            }

            Intent.ACTION_SEND_MULTIPLE -> {
                IntentCompat.getParcelableArrayListExtra(incoming, Intent.EXTRA_STREAM, Uri::class.java)
                    ?.forEach { result.add(it) }
            }
        }

        if (result.isEmpty()) {
            val clip = incoming.clipData
            if (clip != null) {
                for (i in 0 until clip.itemCount) {
                    clip.getItemAt(i)?.uri?.let { result.add(it) }
                }
            }
        }

        return result.toList()
    }
}

@Composable
private fun SharePeerPickerDialog(
    app: LocalTransferApp,
    fileCount: Int,
    isPreparing: Boolean,
    onSelectPeer: (String) -> Unit,
    onOpenMain: () -> Unit,
    onDismiss: () -> Unit
) {
    val cfg by app.config.collectAsState()
    val onlinePeers by app.onlinePeers.collectAsState()
    val onlineMap = onlinePeers.associateBy { it.deviceId }
    val trustedPeers = cfg.trustedPeers

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(text = "发送到 LocalTransfer ($fileCount 个文件)")
        },
        text = {
            Column(modifier = Modifier.fillMaxWidth()) {
                if (trustedPeers.isEmpty()) {
                    Text(
                        text = "尚未配对任何电脑设备，请先打开 LocalTransfer 完成配对。",
                        style = MaterialTheme.typography.bodyMedium
                    )
                } else {
                    val anyOnline = trustedPeers.any { it.deviceId in onlineMap }
                    if (!anyOnline) {
                        Text(
                            text = "暂未发现局域网在线设备（仍在自动发现中）。也可点击已保存 IP 的设备尝试直连：",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Spacer(modifier = Modifier.height(8.dp))
                    }

                    trustedPeers.forEachIndexed { idx, peer ->
                        val live = onlineMap[peer.deviceId]
                        val reachable = live != null || !peer.lastIp.isNullOrBlank()
                        Surface(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable(enabled = reachable && !isPreparing) {
                                    onSelectPeer(peer.deviceId)
                                }
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 10.dp, horizontal = 4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Icon(
                                        imageVector = if (live != null) Icons.Default.CheckCircle else Icons.Default.Phonelink,
                                        contentDescription = null,
                                        tint = if (live != null) Color(0xFF2E7D32) else MaterialTheme.colorScheme.outline,
                                        modifier = Modifier.size(20.dp)
                                    )
                                    Spacer(modifier = Modifier.width(10.dp))
                                    Column {
                                        Text(
                                            text = peer.alias,
                                            style = MaterialTheme.typography.bodyLarge,
                                            fontWeight = FontWeight.Medium
                                        )
                                        val endpointLabel = when {
                                            live != null -> "在线 · ${live.ip}:${live.tcpPort}"
                                            !peer.lastIp.isNullOrBlank() -> "上次地址 · ${peer.lastIp}:${peer.lastPort ?: 53327}"
                                            else -> "离线"
                                        }
                                        Text(
                                            text = endpointLabel,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                }
                            }
                        }
                        if (idx < trustedPeers.lastIndex) {
                            HorizontalDivider()
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onOpenMain) {
                Text("打开应用")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("取消")
            }
        }
    )
}

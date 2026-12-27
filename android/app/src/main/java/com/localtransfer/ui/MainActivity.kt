package com.localtransfer.ui

import android.Manifest
import android.app.DownloadManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.PowerManager
import android.provider.DocumentsContract
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.ContentPaste
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.Phonelink
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Send
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.UploadFile
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.lifecycleScope
import com.localtransfer.LocalTransferApp
import com.localtransfer.TransferDirection
import com.localtransfer.TransferUiItem
import com.localtransfer.clipboard.ClipboardHistoryItem
import com.localtransfer.clipboard.ClipboardSyncManager
import com.localtransfer.net.DiscoveredPeer
import com.localtransfer.protocol.ProtocolConstants
import com.localtransfer.protocol.TransferState
import com.localtransfer.service.TransferForegroundService
import com.localtransfer.storage.AppConfig
import com.localtransfer.storage.FolderPathHelper
import com.localtransfer.storage.TargetResolution
import com.localtransfer.storage.TrustedPeer
import kotlinx.coroutines.launch
import java.io.File
import java.util.Locale

class MainActivity : ComponentActivity() {

    private var hasAutoPushedThisFocus = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val app = application as LocalTransferApp
        if (!app.wasExplicitlyStopped() && !app.serviceRunning.value) {
            TransferForegroundService.start(this)
        }

        setContent {
            LocalTransferTheme {
                LocalTransferMainScreen(app = app, lifecycle = lifecycle)
            }
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus) {
            hasAutoPushedThisFocus = false
            return
        }
        val app = application as LocalTransferApp
        if (!hasAutoPushedThisFocus && app.autoPushClipboardOnResume.value) {
            hasAutoPushedThisFocus = true
            lifecycleScope.launch {
                val count = runCatching {
                    app.clipboardSyncManager.readAndPushClipboard(this@MainActivity)
                }.getOrDefault(0)
                if (count > 0) {
                    Toast.makeText(
                        applicationContext,
                        "已自动同步剪贴板到 $count 台设备",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
        }
    }
}

@Composable
private fun LocalTransferTheme(content: @Composable () -> Unit) {
    val colorScheme = lightColorScheme(
        primary = Color(0xFF1B6EF3),
        secondary = Color(0xFF2E7D32),
        surface = Color(0xFFFAFAFC),
        background = Color(0xFFF3F5F9)
    )
    MaterialTheme(colorScheme = colorScheme, content = content)
}

private data class PermissionState(
    val hasAllFilesAccess: Boolean,
    val hasNotificationPermission: Boolean,
    val isIgnoringBatteryOpt: Boolean
)

private fun queryPermissionState(context: Context): PermissionState {
    val allFiles = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        Environment.isExternalStorageManager()
    } else {
        ContextCompat.checkSelfPermission(context, Manifest.permission.WRITE_EXTERNAL_STORAGE) ==
            PackageManager.PERMISSION_GRANTED
    }

    val notifications = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED
    } else {
        true
    }

    val powerManager = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
    val batteryIgnored = powerManager?.isIgnoringBatteryOptimizations(context.packageName) ?: true

    return PermissionState(
        hasAllFilesAccess = allFiles,
        hasNotificationPermission = notifications,
        isIgnoringBatteryOpt = batteryIgnored
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun LocalTransferMainScreen(app: LocalTransferApp, lifecycle: Lifecycle) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    val config by app.config.collectAsState()
    val serviceRunning by app.serviceRunning.collectAsState()
    val serviceError by app.serviceError.collectAsState()
    val onlinePeers by app.onlinePeers.collectAsState()
    val transfers by app.transfers.collectAsState()
    val clipboardHistory by app.clipboardHistory.collectAsState()
    val activePin by app.activePin.collectAsState()
    val autoPushOnResume by app.autoPushClipboardOnResume.collectAsState()

    var permissions by remember { mutableStateOf(queryPermissionState(context)) }
    var showPairDialog by remember { mutableStateOf(false) }
    var showSettingsDialog by remember { mutableStateOf(false) }
    var pendingSendUris by remember { mutableStateOf<List<Uri>?>(null) }

    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                permissions = queryPermissionState(context)
            }
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }

    val notifPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) {
        permissions = queryPermissionState(context)
    }

    val legacyStoragePermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions()
    ) {
        permissions = queryPermissionState(context)
    }

    val filePickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenMultipleDocuments()
    ) { uris ->
        if (uris.isEmpty()) return@rememberLauncherForActivityResult
        uris.forEach { uri ->
            runCatching {
                context.contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            }
        }
        val onlineIds = app.onlinePeers.value.map { it.deviceId }
        when (val resolution = app.configRepo.resolveDefaultTarget(onlineIds)) {
            is TargetResolution.Target -> {
                var queued = 0
                uris.forEach { uri ->
                    if (app.enqueueSendUri(uri, resolution.deviceId) != null) queued++
                }
                Toast.makeText(context, "开始发送 $queued 个文件", Toast.LENGTH_SHORT).show()
            }

            is TargetResolution.Ambiguous -> {
                pendingSendUris = uris
            }

            TargetResolution.NoOnlinePeer -> {
                if (config.trustedPeers.isNotEmpty()) {
                    pendingSendUris = uris
                } else {
                    Toast.makeText(context, "请先配对至少一台电脑", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = "LocalTransfer",
                            fontWeight = FontWeight.SemiBold
                        )
                        Spacer(modifier = Modifier.width(10.dp))
                        ServiceStatusPill(running = serviceRunning)
                    }
                },
                actions = {
                    IconButton(onClick = { showSettingsDialog = true }) {
                        Icon(
                            imageVector = Icons.Default.Settings,
                            contentDescription = "设置"
                        )
                    }
                }
            )
        }
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            if (!serviceError.isNullOrBlank()) {
                item(key = "service_error") {
                    PermissionBannerCard(
                        title = "服务状态提醒",
                        description = serviceError ?: "",
                        actionLabel = "重试启动",
                        onAction = { TransferForegroundService.start(context) }
                    )
                }
            }

            if (!permissions.hasAllFilesAccess) {
                item(key = "perm_storage") {
                    PermissionBannerCard(
                        title = "需要文件读写权限",
                        description = "授权「所有文件访问」后，接收的文件将直接保存到 Download/LocalTransfer。",
                        actionLabel = "去授权",
                        onAction = {
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                                val pkgIntent = Intent(
                                    Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                                    Uri.parse("package:${context.packageName}")
                                )
                                runCatching { context.startActivity(pkgIntent) }.onFailure {
                                    runCatching {
                                        context.startActivity(
                                            Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)
                                        )
                                    }
                                }
                            } else {
                                legacyStoragePermissionLauncher.launch(
                                    arrayOf(
                                        Manifest.permission.READ_EXTERNAL_STORAGE,
                                        Manifest.permission.WRITE_EXTERNAL_STORAGE
                                    )
                                )
                            }
                        }
                    )
                }
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                !permissions.hasNotificationPermission
            ) {
                item(key = "perm_notif") {
                    PermissionBannerCard(
                        title = "开启通知权限",
                        description = "用于显示后台接收常驻状态栏、文件接收提醒和剪贴板一键复制。",
                        actionLabel = "允许通知",
                        onAction = {
                            notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                        }
                    )
                }
            }

            if (!permissions.isIgnoringBatteryOpt) {
                item(key = "perm_battery") {
                    PermissionBannerCard(
                        title = "忽略电池优化",
                        description = "防止系统在锁屏后中断局域网后台接收服务。",
                        actionLabel = "去设置",
                        onAction = {
                            val reqIntent = Intent(
                                Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                                Uri.parse("package:${context.packageName}")
                            )
                            runCatching { context.startActivity(reqIntent) }.onFailure {
                                runCatching {
                                    context.startActivity(
                                        Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
                                    )
                                }
                            }
                        }
                    )
                }
            }

            item(key = "peers_and_actions") {
                PairedDevicesCard(
                    config = config,
                    onlinePeers = onlinePeers,
                    onSendFiles = { filePickerLauncher.launch(arrayOf("*/*")) },
                    onSendClipboard = {
                        scope.launch {
                            val sent = runCatching {
                                app.clipboardSyncManager.readAndPushClipboard(context)
                            }.getOrDefault(0)
                            val msg = when {
                                sent > 0 -> "已同步剪贴板到 $sent 台设备"
                                onlinePeers.isEmpty() -> "未发现已配对在线设备"
                                else -> "剪贴板为空或无需重复同步"
                            }
                            Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                        }
                    },
                    onOpenPair = { showPairDialog = true }
                )
            }

            item(key = "transfers_header") {
                Text(
                    text = "传输记录 (${transfers.size})",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold
                )
            }

            if (transfers.isEmpty()) {
                item(key = "transfers_empty") {
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        colors = CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.surface
                        )
                    ) {
                        Text(
                            text = "暂无传输任务。点击上方「发送文件」，或在系统相册/文件管理器中使用「分享 → LocalTransfer」。",
                            modifier = Modifier.padding(16.dp),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            } else {
                items(transfers, key = { it.id }) { item ->
                    val folderTarget = item.savedPath ?: if (
                        item.direction == TransferDirection.RECEIVE &&
                        item.state == TransferState.COMPLETED
                    ) {
                        config.saveDir
                    } else {
                        null
                    }
                    TransferItemCard(
                        item = item,
                        onOpenFolder = folderTarget?.let { path ->
                            { openContainingFolder(context, path) }
                        },
                        onPause = { app.pauseTransfer(item.id) },
                        onResume = { app.resumeTransfer(item.id) },
                        onCancel = { app.cancelTransfer(item.id) }
                    )
                }
            }

            if (clipboardHistory.isNotEmpty()) {
                item(key = "clipboard_header") {
                    Text(
                        text = "最近剪贴板同步",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold
                    )
                }
                items(clipboardHistory.take(5), key = { it.id }) { clipItem ->
                    ClipboardHistoryCard(
                        item = clipItem,
                        onCopy = {
                            val ok = app.clipboardSyncManager.copyHistoryItemToClipboard(context, clipItem)
                            Toast.makeText(
                                context,
                                if (ok) "已复制到剪贴板" else "内容已过期",
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                    )
                }
            }

            item(key = "bottom_spacer") {
                Spacer(modifier = Modifier.height(16.dp))
            }
        }
    }

    if (showPairDialog) {
        PairingDialog(
            app = app,
            config = config,
            activePin = activePin,
            onDismiss = { showPairDialog = false }
        )
    }

    if (showSettingsDialog) {
        SettingsDialog(
            app = app,
            config = config,
            onlinePeers = onlinePeers,
            serviceRunning = serviceRunning,
            autoPushOnResume = autoPushOnResume,
            onDismiss = { showSettingsDialog = false }
        )
    }

    val urisToPick = pendingSendUris
    if (urisToPick != null) {
        TargetPickerDialog(
            trustedPeers = config.trustedPeers,
            onlinePeers = onlinePeers,
            fileCount = urisToPick.size,
            onSelect = { deviceId ->
                var queued = 0
                urisToPick.forEach { uri ->
                    if (app.enqueueSendUri(uri, deviceId) != null) queued++
                }
                Toast.makeText(context, "开始发送 $queued 个文件", Toast.LENGTH_SHORT).show()
                pendingSendUris = null
            },
            onDismiss = { pendingSendUris = null }
        )
    }
}

@Composable
private fun ServiceStatusPill(running: Boolean) {
    val dotColor = if (running) Color(0xFF2E7D32) else Color(0xFF9E9E9E)
    val label = if (running) "运行中" else "已停止"
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .clip(CircleShape)
            .background(dotColor.copy(alpha = 0.12f))
            .padding(horizontal = 8.dp, vertical = 3.dp)
    ) {
        Box(
            modifier = Modifier
                .size(8.dp)
                .clip(CircleShape)
                .background(dotColor)
        )
        Spacer(modifier = Modifier.width(5.dp))
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = dotColor,
            fontWeight = FontWeight.Medium
        )
    }
}

@Composable
private fun PermissionBannerCard(
    title: String,
    description: String,
    actionLabel: String,
    onAction: () -> Unit
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = Color(0xFFFFF8E1))
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(
                modifier = Modifier.weight(1f),
                verticalAlignment = Alignment.Top
            ) {
                Icon(
                    imageVector = Icons.Default.Warning,
                    contentDescription = null,
                    tint = Color(0xFFEF6C00),
                    modifier = Modifier.size(20.dp)
                )
                Spacer(modifier = Modifier.width(10.dp))
                Column {
                    Text(
                        text = title,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold
                    )
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = description,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
            Spacer(modifier = Modifier.width(8.dp))
            TextButton(onClick = onAction) {
                Text(actionLabel)
            }
        }
    }
}

@Composable
private fun PairedDevicesCard(
    config: AppConfig,
    onlinePeers: List<DiscoveredPeer>,
    onSendFiles: () -> Unit,
    onSendClipboard: () -> Unit,
    onOpenPair: () -> Unit
) {
    val onlineMap = onlinePeers.associateBy { it.deviceId }

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .then(if (onOpenFolder != null) Modifier.clickable(onClick = onOpenFolder) else Modifier),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "已配对电脑",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold
                )
                TextButton(onClick = onOpenPair) {
                    Icon(
                        imageVector = Icons.Default.Add,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    Text("配对电脑")
                }
            }

            if (config.trustedPeers.isEmpty()) {
                Text(
                    text = "尚未配对电脑。点击右上角「配对电脑」输入 6 位配对码即可建立局域网加密连接。",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            } else {
                config.trustedPeers.forEachIndexed { index, peer ->
                    val live = onlineMap[peer.deviceId]
                    val isDefault = config.defaultTargetDeviceId == peer.deviceId
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.weight(1f)
                        ) {
                            Icon(
                                imageVector = if (live != null) Icons.Default.CheckCircle else Icons.Default.Phonelink,
                                contentDescription = null,
                                tint = if (live != null) Color(0xFF2E7D32) else Color(0xFF9E9E9E),
                                modifier = Modifier.size(22.dp)
                            )
                            Spacer(modifier = Modifier.width(10.dp))
                            Column {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text(
                                        text = peer.alias,
                                        style = MaterialTheme.typography.bodyLarge,
                                        fontWeight = FontWeight.Medium,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    if (isDefault) {
                                        Spacer(modifier = Modifier.width(6.dp))
                                        Text(
                                            text = "默认",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.primary
                                        )
                                    }
                                }
                                val subtitle = when {
                                    live != null -> "在线 · ${live.ip}:${live.tcpPort}"
                                    !peer.lastIp.isNullOrBlank() -> "离线 · 上次 ${peer.lastIp}:${peer.lastPort ?: ProtocolConstants.DEFAULT_PORT}"
                                    else -> "离线 · 等待局域网发现"
                                }
                                Text(
                                    text = subtitle,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                    if (index < config.trustedPeers.lastIndex) {
                        HorizontalDivider()
                    }
                }
            }

            Spacer(modifier = Modifier.height(12.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Button(
                    onClick = onSendFiles,
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(
                        imageVector = Icons.Default.UploadFile,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("发送文件")
                }

                FilledTonalButton(
                    onClick = onSendClipboard,
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(
                        imageVector = Icons.Default.ContentPaste,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("发送剪贴板")
                }
            }
        }
    }
}

@Composable
private fun TransferItemCard(
    item: TransferUiItem,
    onOpenFolder: (() -> Unit)?,
    onPause: () -> Unit,
    onResume: () -> Unit,
    onCancel: () -> Unit
) {
    val progress = if (item.totalBytes > 0L) {
        (item.bytesTransferred.toFloat() / item.totalBytes.toFloat()).coerceIn(0f, 1f)
    } else if (item.state == TransferState.COMPLETED) {
        1f
    } else {
        0f
    }
    val percent = (progress * 100f).toInt().coerceIn(0, 100)
    val dirLabel = if (item.direction == TransferDirection.SEND) "发送至" else "接收自"
    val stateLabel = when (item.state) {
        TransferState.QUEUED -> "排队中"
        TransferState.ACTIVE -> "传输中"
        TransferState.PAUSED -> "已暂停"
        TransferState.INTERRUPTED -> "已中断"
        TransferState.COMPLETED -> "已完成"
        TransferState.FAILED -> "失败"
    }

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .then(if (onOpenFolder != null) Modifier.clickable(onClick = onOpenFolder) else Modifier),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
    ) {
        Column(modifier = Modifier.padding(14.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = item.fileName,
                        style = MaterialTheme.typography.bodyLarge,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = "$dirLabel ${item.peerAlias} · $stateLabel",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Text(
                    text = "$percent%",
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.primary
                )
            }

            Spacer(modifier = Modifier.height(8.dp))
            LinearProgressIndicator(
                progress = { progress },
                modifier = Modifier.fillMaxWidth()
            )
            Spacer(modifier = Modifier.height(6.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "${formatBytesUi(item.bytesTransferred)} / ${formatBytesUi(item.totalBytes)}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                if (item.direction == TransferDirection.SEND &&
                    item.state != TransferState.COMPLETED
                ) {
                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        if (item.state == TransferState.ACTIVE || item.state == TransferState.QUEUED) {
                            TextButton(onClick = onPause) {
                                Icon(
                                    imageVector = Icons.Default.Pause,
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp)
                                )
                                Spacer(modifier = Modifier.width(3.dp))
                                Text("暂停")
                            }
                        } else {
                            TextButton(onClick = onResume) {
                                Icon(
                                    imageVector = Icons.Default.PlayArrow,
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp)
                                )
                                Spacer(modifier = Modifier.width(3.dp))
                                Text("续传")
                            }
                        }

                        TextButton(onClick = onCancel) {
                            Icon(
                                imageVector = Icons.Default.Close,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp)
                            )
                            Spacer(modifier = Modifier.width(3.dp))
                            Text("取消")
                        }
                    }
                } else if (onOpenFolder != null) {
                    TextButton(onClick = onOpenFolder) {
                        Icon(
                            imageVector = Icons.Default.FolderOpen,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                        Text("打开目录")
                    }
                }
            }

            if (!item.savedPath.isNullOrBlank()) {
                val displayDir = remember(item.savedPath) {
                    val file = File(item.savedPath)
                    FolderPathHelper.resolveContainingDirPath(item.savedPath, isKnownDirectory = file.isDirectory)
                }
                Text(
                    text = "目录：$displayDir",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }

            if (!item.errorMessage.isNullOrBlank()) {
                Text(
                    text = item.errorMessage,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error
                )
            }
        }
    }
}

@Composable
private fun ClipboardHistoryCard(
    item: ClipboardHistoryItem,
    onCopy: () -> Unit
) {
    val label = if (item.direction == ClipboardSyncManager.DIRECTION_RECEIVED) {
        "来自 ${item.peerAlias}"
    } else {
        "已发送到 ${item.peerAlias}"
    }
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .then(if (onOpenFolder != null) Modifier.clickable(onClick = onOpenFolder) else Modifier),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = label,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = item.preview,
                    style = MaterialTheme.typography.bodyMedium,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }
            if (item.textPayload != null || item.imageFilePath != null) {
                IconButton(onClick = onCopy) {
                    Icon(
                        imageVector = Icons.Default.ContentCopy,
                        contentDescription = "复制"
                    )
                }
            }
        }
    }
}

@Composable
private fun PairingDialog(
    app: LocalTransferApp,
    config: AppConfig,
    activePin: Pair<String, Long>?,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val localIps = remember { app.getLocalIpv4Addresses() }

    var hostInput by remember { mutableStateOf("") }
    var portInput by remember { mutableStateOf(ProtocolConstants.DEFAULT_PORT.toString()) }
    var pinInput by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var statusError by remember { mutableStateOf<String?>(null) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("配对电脑") },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text(
                    text = "方式一：在电脑端输入本机地址与配对码",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold
                )
                val ipSummary = if (localIps.isEmpty()) {
                    "未检测到局域网 IP (请连接 Wi-Fi)"
                } else {
                    localIps.joinToString(" / ") { "$it:${config.port}" }
                }
                Text(
                    text = "本机地址：$ipSummary",
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace
                )

                if (activePin != null) {
                    Text(
                        text = "配对码：${activePin.first}  (剩余 ${activePin.second}s)",
                        style = MaterialTheme.typography.titleMedium,
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.primary
                    )
                }

                OutlinedButton(
                    onClick = {
                        statusError = null
                        try {
                            app.generatePairPin()
                        } catch (e: Exception) {
                            statusError = e.message ?: "请先启动后台服务"
                        }
                    },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Icon(
                        imageVector = Icons.Default.Refresh,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(if (activePin == null) "生成 6 位配对码" else "重新生成配对码")
                }

                HorizontalDivider()

                Text(
                    text = "方式二：输入电脑端显示的 IP 与配对码",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold
                )

                OutlinedTextField(
                    value = hostInput,
                    onValueChange = { hostInput = it },
                    label = { Text("电脑 IP 地址 (如 192.168.1.100)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = portInput,
                        onValueChange = { portInput = it.filter { ch -> ch.isDigit() } },
                        label = { Text("端口") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.weight(1f)
                    )
                    OutlinedTextField(
                        value = pinInput,
                        onValueChange = { pinInput = it.filter { ch -> ch.isDigit() }.take(6) },
                        label = { Text("6 位配对码") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.weight(1.4f)
                    )
                }

                if (!statusError.isNullOrBlank()) {
                    Text(
                        text = statusError ?: "",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error
                    )
                }

                Button(
                    onClick = {
                        val port = portInput.toIntOrNull() ?: ProtocolConstants.DEFAULT_PORT
                        busy = true
                        statusError = null
                        scope.launch {
                            try {
                                val paired = app.pairWithHost(hostInput, port, pinInput)
                                Toast.makeText(
                                    context,
                                    "已成功配对 ${paired.alias}",
                                    Toast.LENGTH_SHORT
                                ).show()
                                onDismiss()
                            } catch (e: Exception) {
                                statusError = e.message ?: "配对失败"
                            } finally {
                                busy = false
                            }
                        }
                    },
                    enabled = !busy && hostInput.isNotBlank() && pinInput.length == 6,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Icon(
                        imageVector = Icons.Default.Send,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(if (busy) "正在配对..." else "连接并配对")
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text("关闭")
            }
        }
    )
}

@Composable
private fun SettingsDialog(
    app: LocalTransferApp,
    config: AppConfig,
    onlinePeers: List<DiscoveredPeer>,
    serviceRunning: Boolean,
    autoPushOnResume: Boolean,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val onlineMap = onlinePeers.associateBy { it.deviceId }

    var aliasInput by remember(config.alias) { mutableStateOf(config.alias) }
    var saveDirInput by remember(config.saveDir) { mutableStateOf(config.saveDir) }
    var portInput by remember(config.port) { mutableStateOf(config.port.toString()) }
    var manualIpInput by remember { mutableStateOf("") }
    var manualPortInput by remember { mutableStateOf(ProtocolConstants.DEFAULT_PORT.toString()) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("设置") },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                SettingSwitchRow(
                    title = "后台接收服务",
                    subtitle = if (serviceRunning) "正在监听端口 ${config.port}" else "已停止监听",
                    checked = serviceRunning,
                    onCheckedChange = { enabled ->
                        if (enabled) {
                            TransferForegroundService.start(context)
                        } else {
                            TransferForegroundService.stop(context)
                        }
                    }
                )

                HorizontalDivider()

                OutlinedTextField(
                    value = aliasInput,
                    onValueChange = { aliasInput = it },
                    label = { Text("设备名称") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )

                OutlinedTextField(
                    value = saveDirInput,
                    onValueChange = { saveDirInput = it },
                    label = { Text("保存目录") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )

                OutlinedTextField(
                    value = portInput,
                    onValueChange = { portInput = it.filter { ch -> ch.isDigit() } },
                    label = { Text("监听端口") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.fillMaxWidth()
                )

                Button(
                    onClick = {
                        val parsedPort = portInput.toIntOrNull()?.takeIf { it in 1..65535 }
                            ?: ProtocolConstants.DEFAULT_PORT
                        app.updateConfig {
                            it.copy(
                                alias = aliasInput.trim().ifEmpty { it.alias },
                                saveDir = saveDirInput.trim().ifEmpty { LocalTransferApp.DEFAULT_SAVE_DIR },
                                port = parsedPort
                            )
                        }
                        Toast.makeText(context, "配置已保存", Toast.LENGTH_SHORT).show()
                    },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("保存基本设置")
                }

                HorizontalDivider()

                SettingSwitchRow(
                    title = "自动接收已配对设备文件",
                    subtitle = "无需每次手动确认",
                    checked = config.autoAccept,
                    onCheckedChange = { enabled ->
                        app.updateConfig { it.copy(autoAccept = enabled) }
                    }
                )

                SettingSwitchRow(
                    title = "启用剪贴板同步",
                    subtitle = "允许接收来自已配对设备的剪贴板",
                    checked = config.clipboardSyncEnabled,
                    onCheckedChange = { enabled ->
                        app.updateConfig { it.copy(clipboardSyncEnabled = enabled) }
                    }
                )

                SettingSwitchRow(
                    title = "回到应用时自动推送剪贴板",
                    subtitle = "默认关闭，避免误传敏感内容",
                    checked = autoPushOnResume,
                    onCheckedChange = { enabled ->
                        app.setAutoPushClipboardOnResume(enabled)
                    }
                )

                if (config.trustedPeers.isNotEmpty()) {
                    HorizontalDivider()
                    Text(
                        text = "手动指定电脑 IP (UDP 被路由器隔离时使用)",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(
                            value = manualIpInput,
                            onValueChange = { manualIpInput = it },
                            label = { Text("电脑 IP") },
                            singleLine = true,
                            modifier = Modifier.weight(1.5f)
                        )
                        OutlinedTextField(
                            value = manualPortInput,
                            onValueChange = { manualPortInput = it.filter { ch -> ch.isDigit() } },
                            label = { Text("端口") },
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            modifier = Modifier.weight(1f)
                        )
                    }
                    OutlinedButton(
                        onClick = {
                            val p = manualPortInput.toIntOrNull() ?: ProtocolConstants.DEFAULT_PORT
                            val ok = app.addManualPeer(manualIpInput, p)
                            Toast.makeText(
                                context,
                                if (ok) "已添加手动节点" else "请检查 IP 与端口，并确保已设置默认电脑",
                                Toast.LENGTH_SHORT
                            ).show()
                        },
                        enabled = manualIpInput.isNotBlank(),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("绑定手动地址")
                    }

                    HorizontalDivider()
                    Text(
                        text = "已配对设备管理 (${config.trustedPeers.size})",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold
                    )

                    config.trustedPeers.forEach { peer ->
                        val isDefault = config.defaultTargetDeviceId == peer.deviceId
                        val isOnline = peer.deviceId in onlineMap
                        Card(
                            modifier = Modifier.fillMaxWidth(),
                            colors = CardDefaults.cardColors(
                                containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f)
                            )
                        ) {
                            Column(modifier = Modifier.padding(10.dp)) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = "${peer.alias} (${if (isOnline) "在线" else "离线"})",
                                            style = MaterialTheme.typography.bodyMedium,
                                            fontWeight = FontWeight.SemiBold
                                        )
                                        Text(
                                            text = "指纹: ${peer.certFingerprint.take(12)}...",
                                            style = MaterialTheme.typography.labelSmall,
                                            fontFamily = FontFamily.Monospace
                                        )
                                    }
                                    IconButton(onClick = { app.removeTrustedPeer(peer.deviceId) }) {
                                        Icon(
                                            imageVector = Icons.Default.Delete,
                                            contentDescription = "删除设备",
                                            tint = MaterialTheme.colorScheme.error
                                        )
                                    }
                                }

                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    TextButton(
                                        onClick = {
                                            app.updateConfig { it.copy(defaultTargetDeviceId = peer.deviceId) }
                                        },
                                        enabled = !isDefault
                                    ) {
                                        Text(if (isDefault) "当前默认目标" else "设为默认目标")
                                    }

                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Text(
                                            text = "剪贴板",
                                            style = MaterialTheme.typography.labelMedium
                                        )
                                        Spacer(modifier = Modifier.width(6.dp))
                                        Switch(
                                            checked = peer.clipboardSync,
                                            onCheckedChange = { syncEnabled ->
                                                app.updateConfig { current ->
                                                    val updatedList = current.trustedPeers.map { item ->
                                                        if (item.deviceId == peer.deviceId) {
                                                            item.copy(clipboardSync = syncEnabled)
                                                        } else {
                                                            item
                                                        }
                                                    }
                                                    current.copy(trustedPeers = updatedList)
                                                }
                                            }
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text("完成")
            }
        }
    )
}

@Composable
private fun SettingSwitchRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Spacer(modifier = Modifier.width(8.dp))
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}

@Composable
private fun TargetPickerDialog(
    trustedPeers: List<TrustedPeer>,
    onlinePeers: List<DiscoveredPeer>,
    fileCount: Int,
    onSelect: (String) -> Unit,
    onDismiss: () -> Unit
) {
    val onlineMap = onlinePeers.associateBy { it.deviceId }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("选择接收设备 ($fileCount 个文件)") },
        text = {
            Column(modifier = Modifier.fillMaxWidth()) {
                trustedPeers.forEachIndexed { idx, peer ->
                    val live = onlineMap[peer.deviceId]
                    val reachable = live != null || !peer.lastIp.isNullOrBlank()
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable(enabled = reachable) { onSelect(peer.deviceId) }
                            .padding(vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            imageVector = if (live != null) Icons.Default.CheckCircle else Icons.Default.Phonelink,
                            contentDescription = null,
                            tint = if (live != null) Color(0xFF2E7D32) else Color(0xFF9E9E9E),
                            modifier = Modifier.size(20.dp)
                        )
                        Spacer(modifier = Modifier.width(10.dp))
                        Column {
                            Text(text = peer.alias, fontWeight = FontWeight.Medium)
                            Text(
                                text = live?.let { "在线 · ${it.ip}:${it.tcpPort}" }
                                    ?: peer.lastIp?.let { "上次地址 · $it:${peer.lastPort ?: ProtocolConstants.DEFAULT_PORT}" }
                                    ?: "离线",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                    if (idx < trustedPeers.lastIndex) {
                        HorizontalDivider()
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text("取消")
            }
        }
    )
}

private fun openContainingFolder(context: Context, fileOrDirPath: String) {
    val targetFile = File(fileOrDirPath)
    val dirPath = FolderPathHelper.resolveContainingDirPath(
        fileOrDirPath = fileOrDirPath,
        isKnownDirectory = targetFile.isDirectory
    )
    val externalRoot = runCatching {
        Environment.getExternalStorageDirectory().absolutePath
    }.getOrDefault(FolderPathHelper.DEFAULT_EXTERNAL_ROOT)

    val relDir = FolderPathHelper.toExternalStorageRelativeDir(dirPath, externalRoot)
    val candidates = mutableListOf<Intent>()

    if (relDir != null) {
        val docId = "primary:$relDir"
        val docUri = DocumentsContract.buildDocumentUri(
            "com.android.externalstorage.documents",
            docId
        )
        // 1. Standard Android DocumentsUI / system file manager directory intent
        candidates += Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(docUri, DocumentsContract.Document.MIME_TYPE_DIR)
            putExtra(DocumentsContract.EXTRA_INITIAL_URI, docUri)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        // 2. Common OEM file managers (OriginOS / MIUI / ColorOS / third-party)
        candidates += Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(docUri, "resource/folder")
            putExtra(DocumentsContract.EXTRA_INITIAL_URI, docUri)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        if (relDir.startsWith("Download", ignoreCase = true)) {
            // 3. System Downloads app fallback
            candidates += Intent(DownloadManager.ACTION_VIEW_DOWNLOADS).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        }
    }

    for (intent in candidates) {
        val launched = runCatching {
            context.startActivity(intent)
            true
        }.getOrDefault(false)
        if (launched) return
    }

    Toast.makeText(context, "文件所在目录：$dirPath", Toast.LENGTH_LONG).show()
}

private fun formatBytesUi(bytes: Long): String {
    if (bytes < 1024L) return "$bytes B"
    val kb = bytes / 1024.0
    if (kb < 1024.0) return String.format(Locale.US, "%.1f KB", kb)
    val mb = kb / 1024.0
    if (mb < 1024.0) return String.format(Locale.US, "%.1f MB", mb)
    val gb = mb / 1024.0
    return String.format(Locale.US, "%.2f GB", gb)
}

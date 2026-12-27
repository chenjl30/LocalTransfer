package com.localtransfer.service

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.MediaScannerConnection
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.localtransfer.LocalTransferApp
import com.localtransfer.app.R
import com.localtransfer.net.LanDiscovery
import com.localtransfer.net.LanHttpServer
import com.localtransfer.net.ServerEvent
import com.localtransfer.protocol.DiscoveryBeacon
import com.localtransfer.protocol.ProtocolConstants
import com.localtransfer.ui.ClipboardPushActivity
import com.localtransfer.ui.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger

class TransferForegroundService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val eventNotifCounter = AtomicInteger(3100)
    private val stackLock = Any()

    private var multicastLock: WifiManager.MulticastLock? = null
    private var httpServer: LanHttpServer? = null
    private var lanDiscovery: LanDiscovery? = null

    @Volatile
    private var startedForeground: Boolean = false

    @Volatile
    private var destroyedOrStopped: Boolean = false

    override fun onCreate() {
        super.onCreate()
        ensureNotificationChannels(this)
        acquireMulticastLock()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val app = application as LocalTransferApp
        when (intent?.action) {
            ACTION_STOP -> {
                destroyedOrStopped = true
                app.markExplicitlyStopped(true)
                stopNetworkStack(app)
                ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
                startedForeground = false
                stopSelf()
                return START_NOT_STICKY
            }

            ACTION_COPY_CLIPBOARD -> {
                val eventId = intent.getStringExtra(EXTRA_CLIPBOARD_EVENT_ID)
                if (!eventId.isNullOrBlank()) {
                    val copied = app.clipboardSyncManager.copyPendingToClipboard(this, eventId)
                    val msg = if (copied) "已复制到剪贴板" else "该剪贴板内容已过期"
                    mainHandler.post {
                        Toast.makeText(applicationContext, msg, Toast.LENGTH_SHORT).show()
                    }
                }
                if (!startedForeground) {
                    stopSelf()
                    return START_NOT_STICKY
                }
                return START_STICKY
            }

            ACTION_RESTART_SERVER -> {
                destroyedOrStopped = false
                app.markExplicitlyStopped(false)
                promoteToForeground()
                serviceScope.launch { startNetworkStack(app) }
                return START_STICKY
            }

            else -> {
                destroyedOrStopped = false
                app.markExplicitlyStopped(false)
                promoteToForeground()
                serviceScope.launch {
                    synchronized(stackLock) {
                        if (httpServer == null && !destroyedOrStopped) {
                            startNetworkStackLocked(app)
                        }
                    }
                }
                return START_STICKY
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        destroyedOrStopped = true
        val app = application as LocalTransferApp
        stopNetworkStack(app)
        releaseMulticastLock()
        serviceScope.cancel()
        startedForeground = false
        super.onDestroy()
    }

    private fun promoteToForeground() {
        val notification = buildServiceNotification()
        ServiceCompat.startForeground(
            this,
            NOTIF_ID_SERVICE,
            notification,
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        )
        startedForeground = true
    }

    private fun startNetworkStack(app: LocalTransferApp) = synchronized(stackLock) {
        if (destroyedOrStopped) return@synchronized
        startNetworkStackLocked(app)
    }

    private fun startNetworkStackLocked(app: LocalTransferApp) {
        stopNetworkStackLocked(app)

        val cfg = app.configRepo.snapshot()
        val store = app.currentTransferStore()

        serviceScope.launch {
            runCatching { store.cleanupStale() }
        }

        val server = LanHttpServer(
            configRepo = app.configRepo,
            transferStore = store,
            tlsIdentity = app.tlsIdentity,
            onEvent = { event -> handleServerEvent(app, event) }
        )

        val boundPort = try {
            server.start(cfg.port, serviceScope)
        } catch (e: Exception) {
            app.setServiceRunning(false, "无法启动端口 ${cfg.port}: ${e.message ?: "端口占用"}")
            return
        }

        httpServer = server
        app.attachServer(server)

        val beacon = DiscoveryBeacon(
            deviceId = cfg.deviceId,
            alias = cfg.alias,
            platform = "android",
            tcpPort = boundPort,
            protocolVersion = ProtocolConstants.PROTOCOL_VERSION,
            certFingerprint = app.tlsIdentity.fingerprintSha256
        )

        val discovery = LanDiscovery(
            selfBeacon = beacon,
            listenPort = boundPort,
            onPeersChanged = { peers -> app.onDiscoveryPeersChanged(peers) }
        )

        try {
            discovery.start(serviceScope)
            lanDiscovery = discovery
            app.attachDiscovery(discovery)
            app.setServiceRunning(true, null)
        } catch (e: Exception) {
            // Keep HTTPS server running even if UDP discovery socket fails to bind
            app.setServiceRunning(true, "UDP 发现受限: ${e.message ?: "请使用手动 IP"}")
        }
    }

    private fun stopNetworkStack(app: LocalTransferApp) = synchronized(stackLock) {
        stopNetworkStackLocked(app)
    }

    private fun stopNetworkStackLocked(app: LocalTransferApp) {
        app.attachDiscovery(null)
        app.attachServer(null)

        runCatching { lanDiscovery?.stop() }
        lanDiscovery = null

        runCatching { httpServer?.stop() }
        httpServer = null

        app.setServiceRunning(false, null)
    }

    private fun handleServerEvent(app: LocalTransferApp, event: ServerEvent) {
        when (event) {
            is ServerEvent.PeerPaired -> {
                app.refreshConfigState()
                postEventNotification(
                    title = "已配对新设备",
                    text = "${event.peer.alias} (${event.peer.platform})"
                )
            }

            is ServerEvent.TransferProgress -> {
                app.onIncomingTransferProgress(event)
            }

            is ServerEvent.FileReceived -> {
                app.onIncomingFileReceived(event)
                runCatching {
                    MediaScannerConnection.scanFile(
                        this,
                        arrayOf(event.savedPath.absolutePath),
                        null,
                        null
                    )
                }
                postEventNotification(
                    title = "已接收 ${event.fileName}",
                    text = "来自 ${event.peerAlias} · ${formatSize(event.fileSize)}"
                )
            }

            is ServerEvent.ClipboardReceived -> {
                app.clipboardSyncManager.applyRemoteClipboard(event.event, event.peerAlias)
            }
        }
    }

    private fun buildServiceNotification(): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        val openPending = PendingIntent.getActivity(
            this,
            REQ_OPEN_APP,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val clipIntent = Intent(this, ClipboardPushActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
        val clipPending = PendingIntent.getActivity(
            this,
            REQ_SEND_CLIPBOARD,
            clipIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = Intent(this, TransferForegroundService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPending = PendingIntent.getService(
            this,
            REQ_STOP_SERVICE,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_SERVICE)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(getString(R.string.notif_service_title))
            .setContentText(getString(R.string.notif_service_text))
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setContentIntent(openPending)
            .addAction(
                R.drawable.ic_notification,
                getString(R.string.notif_action_send_clipboard),
                clipPending
            )
            .addAction(
                R.drawable.ic_notification,
                getString(R.string.notif_action_stop),
                stopPending
            )
            .build()
    }

    private fun postEventNotification(title: String, text: String) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return
        }

        val openIntent = Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        val openPending = PendingIntent.getActivity(
            this,
            REQ_OPEN_APP,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notification = NotificationCompat.Builder(this, CHANNEL_EVENTS)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(title)
            .setContentText(text)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setAutoCancel(true)
            .setContentIntent(openPending)
            .build()

        val id = eventNotifCounter.updateAndGet { current ->
            if (current >= 3999) 3100 else current + 1
        }
        runCatching {
            NotificationManagerCompat.from(this).notify(id, notification)
        }
    }

    private fun acquireMulticastLock() {
        runCatching {
            val wifiManager = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            val lock = wifiManager?.createMulticastLock("localtransfer_udp_multicast")?.apply {
                setReferenceCounted(false)
                acquire()
            }
            multicastLock = lock
        }
    }

    private fun releaseMulticastLock() {
        runCatching {
            val lock = multicastLock
            multicastLock = null
            if (lock != null && lock.isHeld) {
                lock.release()
            }
        }
    }

    private fun formatSize(bytes: Long): String {
        if (bytes < 1024L) return "$bytes B"
        val kb = bytes / 1024.0
        if (kb < 1024.0) return String.format(Locale.US, "%.1f KB", kb)
        val mb = kb / 1024.0
        if (mb < 1024.0) return String.format(Locale.US, "%.1f MB", mb)
        val gb = mb / 1024.0
        return String.format(Locale.US, "%.2f GB", gb)
    }

    companion object {
        const val CHANNEL_SERVICE = "localtransfer_service"
        const val CHANNEL_EVENTS = "localtransfer_events"
        const val NOTIF_ID_SERVICE = 1001

        const val ACTION_START = "com.localtransfer.action.START"
        const val ACTION_STOP = "com.localtransfer.action.STOP"
        const val ACTION_RESTART_SERVER = "com.localtransfer.action.RESTART_SERVER"
        const val ACTION_COPY_CLIPBOARD = "com.localtransfer.action.COPY_CLIPBOARD"
        const val EXTRA_CLIPBOARD_EVENT_ID = "extra_clipboard_event_id"

        private const val REQ_OPEN_APP = 101
        private const val REQ_SEND_CLIPBOARD = 102
        private const val REQ_STOP_SERVICE = 103

        fun start(context: Context) {
            val intent = Intent(context, TransferForegroundService::class.java).apply {
                action = ACTION_START
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun stop(context: Context) {
            val app = context.applicationContext as? LocalTransferApp
            val intent = Intent(context, TransferForegroundService::class.java).apply {
                action = ACTION_STOP
            }
            if (app?.serviceRunning?.value == true) {
                runCatching { context.startService(intent) }
                    .onFailure { context.stopService(intent) }
            } else {
                app?.markExplicitlyStopped(true)
                context.stopService(intent)
            }
        }

        fun restartServer(context: Context) {
            val intent = Intent(context, TransferForegroundService::class.java).apply {
                action = ACTION_RESTART_SERVER
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun createCopyClipboardIntent(context: Context, eventId: String): PendingIntent {
            val intent = Intent(context, TransferForegroundService::class.java).apply {
                action = ACTION_COPY_CLIPBOARD
                putExtra(EXTRA_CLIPBOARD_EVENT_ID, eventId)
            }
            return PendingIntent.getService(
                context,
                eventId.hashCode(),
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        }

        fun ensureNotificationChannels(context: Context) {
            val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                ?: return

            val serviceChannel = NotificationChannel(
                CHANNEL_SERVICE,
                context.getString(R.string.service_channel_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = context.getString(R.string.service_channel_desc)
                setShowBadge(false)
            }

            val eventsChannel = NotificationChannel(
                CHANNEL_EVENTS,
                context.getString(R.string.events_channel_name),
                NotificationManager.IMPORTANCE_DEFAULT
            ).apply {
                description = context.getString(R.string.events_channel_desc)
            }

            manager.createNotificationChannel(serviceChannel)
            manager.createNotificationChannel(eventsChannel)
        }
    }
}

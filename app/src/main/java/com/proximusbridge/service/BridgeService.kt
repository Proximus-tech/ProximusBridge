package com.proximusbridge.service

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import androidx.core.app.NotificationCompat
import com.proximusbridge.BridgeApp
import com.proximusbridge.R
import com.proximusbridge.data.BridgeFileItem
import com.proximusbridge.data.BridgeMessage
import com.proximusbridge.data.BridgeRepository
import com.proximusbridge.data.FormatUtils
import com.proximusbridge.data.PeerDevice
import com.proximusbridge.data.TransferProgress
import com.proximusbridge.net.DiscoveryManager
import com.proximusbridge.net.LanUtils
import com.proximusbridge.net.LocalBridgeServer
import com.proximusbridge.ui.MainActivity
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

object BridgeRuntime {
    private val _running = MutableStateFlow(false)
    val running: StateFlow<Boolean> = _running.asStateFlow()

    private val _serverUrl = MutableStateFlow("")
    val serverUrl: StateFlow<String> = _serverUrl.asStateFlow()

    private val _serverPort = MutableStateFlow(0)
    val serverPort: StateFlow<Int> = _serverPort.asStateFlow()

    private val _peers = MutableStateFlow<List<PeerDevice>>(emptyList())
    val peers: StateFlow<List<PeerDevice>> = _peers.asStateFlow()

    private val _files = MutableStateFlow<List<BridgeFileItem>>(emptyList())
    val files: StateFlow<List<BridgeFileItem>> = _files.asStateFlow()

    private val _messages = MutableStateFlow<List<BridgeMessage>>(emptyList())
    val messages: StateFlow<List<BridgeMessage>> = _messages.asStateFlow()

    private val _progress = MutableStateFlow(TransferProgress(false))
    val progress: StateFlow<TransferProgress> = _progress.asStateFlow()

    internal var discoveryRef: DiscoveryManager? = null

    fun setRunning(active: Boolean, ip: String, port: Int) {
        _running.value = active
        _serverPort.value = port
        _serverUrl.value = if (active && port > 0) "http://$ip:$port" else ""
    }

    fun updatePeers(list: List<PeerDevice>) { _peers.value = list }
    fun updateFiles(list: List<BridgeFileItem>) { _files.value = list }
    fun updateMessages(list: List<BridgeMessage>) { _messages.value = list }
    fun updateProgress(p: TransferProgress) { _progress.value = p }

    fun triggerProbe() {
        discoveryRef?.triggerProbe()
    }

    fun notifyManualPeersUpdated() {
        discoveryRef?.notifyManualListChanged()
    }
}

class BridgeService : Service() {

    private lateinit var repository: BridgeRepository
    private var server: LocalBridgeServer? = null
    private var discovery: DiscoveryManager? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var multicastLock: WifiManager.MulticastLock? = null
    private val mainHandler = Handler(Looper.getMainLooper())

    override fun onCreate() {
        super.onCreate()
        repository = BridgeRepository(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopBridge()
            stopSelf()
            return START_NOT_STICKY
        }

        if (server == null) {
            startBridge()
        } else {
            val ip = LanUtils.getLocalLanIp()
            val port = server?.boundPort ?: 0
            BridgeRuntime.setRunning(true, ip, port)
            BridgeRuntime.triggerProbe()
        }
        return START_STICKY
    }

    private fun startBridge() {
        startForegroundCompat(buildNotification("Запуск локального моста…"))
        acquireLocks()

        BridgeRuntime.updateFiles(repository.getFiles())
        BridgeRuntime.updateMessages(repository.getMessages())

        val srv = LocalBridgeServer(
            repository = repository,
            onFileReceived = { item ->
                BridgeRuntime.updateFiles(repository.getFiles())
                showIncomingAlert("Получен файл от ${item.sender}", "${item.name} (${FormatUtils.formatSize(item.size)})")
            },
            onMessageReceived = { msg ->
                BridgeRuntime.updateMessages(repository.getMessages())
                if (repository.getSettings().autoCopyText) {
                    mainHandler.post {
                        try {
                            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                            cm.setPrimaryClip(ClipData.newPlainText("ProximusBridge", msg.text))
                        } catch (_: Exception) {}
                    }
                }
                showIncomingAlert("Текст от ${msg.sender}", msg.text.take(120))
            },
            onProgressChanged = { prog ->
                BridgeRuntime.updateProgress(prog)
            }
        )
        val port = srv.start()
        server = srv

        val ip = LanUtils.getLocalLanIp()
        BridgeRuntime.setRunning(true, ip, port)
        updateNotification("Активен: http://$ip:$port")

        val disc = DiscoveryManager(
            repository = repository,
            httpPortProvider = { server?.boundPort ?: 0 },
            onPeersChanged = { list -> BridgeRuntime.updatePeers(list) }
        )
        disc.start()
        discovery = disc
        BridgeRuntime.discoveryRef = disc
        disc.notifyManualListChanged()
    }

    private fun stopBridge() {
        BridgeRuntime.discoveryRef = null
        try { discovery?.stop() } catch (_: Exception) {}
        discovery = null
        try { server?.stop() } catch (_: Exception) {}
        server = null
        releaseLocks()
        BridgeRuntime.setRunning(false, "", 0)
        try { stopForeground(STOP_FOREGROUND_REMOVE) } catch (_: Exception) {}
    }

    override fun onDestroy() {
        stopBridge()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun acquireLocks() {
        try {
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            wifiLock = wm?.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "ProximusBridge:WifiLock")?.apply {
                setReferenceCounted(false)
                acquire()
            }
            multicastLock = wm?.createMulticastLock("ProximusBridge:MulticastLock")?.apply {
                setReferenceCounted(false)
                acquire()
            }
        } catch (_: Exception) {}
    }

    private fun releaseLocks() {
        try { if (wifiLock?.isHeld == true) wifiLock?.release() } catch (_: Exception) {}
        try { if (multicastLock?.isHeld == true) multicastLock?.release() } catch (_: Exception) {}
        wifiLock = null
        multicastLock = null
    }

    private fun startForegroundCompat(notification: Notification) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        } catch (_: Exception) {
            try { startForeground(NOTIFICATION_ID, notification) } catch (_: Exception) {}
        }
    }

    private fun updateNotification(text: String) {
        try {
            val nm = getSystemService(NotificationManager::class.java)
            nm.notify(NOTIFICATION_ID, buildNotification(text))
        } catch (_: Exception) {}
    }

    private fun showIncomingAlert(title: String, body: String) {
        try {
            val openIntent = Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            val pi = PendingIntent.getActivity(
                this, 2, openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val notif = NotificationCompat.Builder(this, BridgeApp.CHANNEL_INCOMING)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(title)
                .setContentText(body)
                .setAutoCancel(true)
                .setContentIntent(pi)
                .build()
            getSystemService(NotificationManager::class.java).notify((System.currentTimeMillis() % 10000).toInt() + 2000, notif)
        } catch (_: Exception) {}
    }

    private fun buildNotification(text: String): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val openPi = PendingIntent.getActivity(
            this, 0, openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = Intent(this, BridgeService::class.java).apply { action = ACTION_STOP }
        val stopPi = PendingIntent.getService(
            this, 1, stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, BridgeApp.CHANNEL_BRIDGE)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle("ProximusBridge")
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openPi)
            .addAction(0, "Остановить", stopPi)
            .build()
    }

    companion object {
        const val ACTION_START = "com.proximusbridge.action.START"
        const val ACTION_STOP = "com.proximusbridge.action.STOP"
        private const val NOTIFICATION_ID = 2001
    }
}

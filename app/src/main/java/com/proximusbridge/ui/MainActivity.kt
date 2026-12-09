package com.proximusbridge.ui

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import com.proximusbridge.R
import com.proximusbridge.data.BridgeFileItem
import com.proximusbridge.data.BridgeMessage
import com.proximusbridge.data.BridgeRepository
import com.proximusbridge.data.FormatUtils
import com.proximusbridge.data.PeerDevice
import com.proximusbridge.databinding.ActivityMainBinding
import com.proximusbridge.databinding.DialogQrBinding
import com.proximusbridge.databinding.DialogSettingsBinding
import com.proximusbridge.net.BridgeClient
import com.proximusbridge.net.DiscoveryManager
import com.proximusbridge.net.LanUtils
import com.proximusbridge.service.BridgeRuntime
import com.proximusbridge.service.BridgeService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var repository: BridgeRepository

    private lateinit var peerAdapter: PeerAdapter
    private lateinit var fileAdapter: FileAdapter
    private lateinit var messageAdapter: MessageAdapter

    private var selectedPeer: PeerDevice? = null
    private var showingMessagesTab = false
    private val peerPinCache = mutableMapOf<String, String>()

    // Pending share-in items when launched via Android "Share" sheet
    private var pendingShareUris: List<Uri> = emptyList()

    private val notifPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { /* optional */ }

    private val pickFilesToSendLauncher = registerForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris ->
        if (uris.isNullOrEmpty()) return@registerForActivityResult
        val target = selectedPeer
        if (target == null) {
            toast("Сначала выберите устройство в списке выше")
            return@registerForActivityResult
        }
        sendUrisToPeerWithPinCheck(target, uris)
    }

    private val pickFilesToShareLauncher = registerForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris ->
        if (uris.isNullOrEmpty()) return@registerForActivityResult
        val me = repository.getSettings().deviceName
        var added = 0
        for (uri in uris) {
            try {
                contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            } catch (_: Exception) {}
            val name = repository.queryDisplayName(uri) ?: "file_${System.currentTimeMillis()}"
            val size = repository.queryFileSize(uri).coerceAtLeast(0L)
            repository.addFileItem(
                BridgeFileItem(
                    name = name,
                    size = size,
                    sender = me,
                    isShared = true,
                    contentUri = uri.toString()
                )
            )
            added++
        }
        BridgeRuntime.updateFiles(repository.getFiles())
        toast("Добавлено в общий доступ: $added")
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        repository = BridgeRepository(this)

        requestNotificationPermissionIfNeeded()
        setupLists()
        setupClicks()
        observeRuntime()
        startBridgeService()
        handleIncomingShareIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingShareIntent(intent)
    }

    private fun startBridgeService() {
        val intent = Intent(this, BridgeService::class.java).apply {
            action = BridgeService.ACTION_START
        }
        ContextCompat.startForegroundService(this, intent)
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }

    private fun setupLists() {
        peerAdapter = PeerAdapter(
            onSelect = { peer ->
                selectedPeer = peer
                peerAdapter.submit(BridgeRuntime.peers.value, peer.id)
                updateTargetLabel()
            },
            onBrowseRemote = { peer ->
                openRemoteFileBrowser(peer)
            }
        )
        binding.rvPeers.layoutManager = LinearLayoutManager(this)
        binding.rvPeers.adapter = peerAdapter

        fileAdapter = FileAdapter(
            onOpenOrInstall = { item -> openOrInstallFile(item) },
            onRemove = { item ->
                repository.removeFileItem(item.id)
                BridgeRuntime.updateFiles(repository.getFiles())
            }
        )
        binding.rvFiles.layoutManager = LinearLayoutManager(this)
        binding.rvFiles.adapter = fileAdapter

        messageAdapter = MessageAdapter(
            onCopy = { msg -> copyToClipboard(msg.text) },
            onOpenUrl = { url -> openExternalUrl(url) },
            onDelete = { msg ->
                repository.removeMessage(msg.id)
                BridgeRuntime.updateMessages(repository.getMessages())
            }
        )
        binding.rvMessages.layoutManager = LinearLayoutManager(this)
        binding.rvMessages.adapter = messageAdapter
    }

    private fun setupClicks() {
        binding.btnShowQr.setOnClickListener { showQrDialog() }
        binding.btnShareLocalFile.setOnClickListener {
            pickFilesToShareLauncher.launch(arrayOf("*/*"))
        }
        binding.btnSettings.setOnClickListener { showSettingsDialog() }

        binding.btnRefreshPeers.setOnClickListener {
            BridgeRuntime.triggerProbe()
            toast("Поиск устройств в локальной сети…")
        }
        binding.btnAddManualPeer.setOnClickListener { showAddManualPeerDialog() }

        binding.btnPasteClipboard.setOnClickListener {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val clipText = cm.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString().orEmpty()
            if (clipText.isNotBlank()) {
                binding.etTextToSend.setText(clipText)
            } else {
                toast("Буфер обмена пуст")
            }
        }

        binding.btnSendText.setOnClickListener {
            val txt = binding.etTextToSend.text.toString().trim()
            if (txt.isEmpty()) {
                toast("Введите текст или ссылку")
                return@setOnClickListener
            }
            val target = selectedPeer
            if (target == null) {
                toast("Сначала выберите устройство в списке «Устройства в сети»")
                return@setOnClickListener
            }
            sendTextToPeerWithPinCheck(target, txt)
        }

        binding.btnSendFiles.setOnClickListener {
            if (selectedPeer == null) {
                toast("Сначала выберите устройство в списке «Устройства в сети»")
                return@setOnClickListener
            }
            pickFilesToSendLauncher.launch(arrayOf("*/*"))
        }

        binding.btnSendPendingNow.setOnClickListener {
            val target = selectedPeer
            if (target == null) {
                toast("Выберите целевое устройство выше")
                return@setOnClickListener
            }
            val uris = pendingShareUris
            pendingShareUris = emptyList()
            binding.layoutPendingShare.visibility = View.GONE
            if (uris.isNotEmpty()) {
                sendUrisToPeerWithPinCheck(target, uris)
            }
        }

        binding.btnCancelPending.setOnClickListener {
            pendingShareUris = emptyList()
            binding.layoutPendingShare.visibility = View.GONE
        }

        binding.btnTabFiles.setOnClickListener {
            showingMessagesTab = false
            updateFeedVisibility()
        }
        binding.btnTabMessages.setOnClickListener {
            showingMessagesTab = true
            updateFeedVisibility()
        }
    }

    private fun observeRuntime() {
        refreshHeaderFromSettings()

        lifecycleScope.launch {
            BridgeRuntime.serverUrl.collect { url ->
                binding.tvLocalUrl.text = if (url.isNotBlank()) {
                    "Веб-мост (QR): $url"
                } else {
                    "Запуск локального сервера…"
                }
            }
        }

        lifecycleScope.launch {
            BridgeRuntime.peers.collect { list ->
                if (selectedPeer != null) {
                    selectedPeer = list.firstOrNull { it.id == selectedPeer?.id }
                }
                if (selectedPeer == null && list.isNotEmpty()) {
                    selectedPeer = list.first()
                }
                binding.tvNoPeers.visibility = if (list.isEmpty()) View.VISIBLE else View.GONE
                peerAdapter.submit(list, selectedPeer?.id)
                updateTargetLabel()
            }
        }

        lifecycleScope.launch {
            BridgeRuntime.files.collect { list ->
                fileAdapter.submit(list)
                binding.btnTabFiles.text = "Файлы (${list.size})"
                updateFeedVisibility()
            }
        }

        lifecycleScope.launch {
            BridgeRuntime.messages.collect { list ->
                messageAdapter.submit(list)
                binding.btnTabMessages.text = "Текст и ссылки (${list.size})"
                updateFeedVisibility()
            }
        }

        lifecycleScope.launch {
            BridgeRuntime.progress.collect { prog ->
                binding.layoutTransferProgress.visibility = if (prog.active) View.VISIBLE else View.GONE
                binding.tvTransferStatus.text = prog.label
                binding.progressTransfer.progress = prog.percent
            }
        }
    }

    private fun refreshHeaderFromSettings() {
        val s = repository.getSettings()
        val icon = if (repository.isAndroidTv()) "📺" else "📱"
        binding.tvDeviceHeader.text = "$icon ${s.deviceName}"
        binding.tvPinBadge.text = if (s.pinCode.isNotBlank()) "PIN: ${s.pinCode}" else "Без PIN"
    }

    private fun updateTargetLabel() {
        val p = selectedPeer
        binding.tvTargetLabel.text = if (p != null) {
            "Отправка на: ${p.platformIcon()} ${p.name} (${p.ip})"
        } else {
            "Отправка: выберите устройство выше"
        }
    }

    private fun updateFeedVisibility() {
        val files = BridgeRuntime.files.value
        val msgs = BridgeRuntime.messages.value
        if (showingMessagesTab) {
            binding.btnTabFiles.setBackgroundResource(R.drawable.bg_button_secondary)
            binding.btnTabMessages.setBackgroundResource(R.drawable.bg_button_primary)
            binding.rvFiles.visibility = View.GONE
            binding.rvMessages.visibility = if (msgs.isEmpty()) View.GONE else View.VISIBLE
            binding.tvEmptyFeed.visibility = if (msgs.isEmpty()) View.VISIBLE else View.GONE
            binding.tvEmptyFeed.text = "Здесь появятся полученные и отправленные ссылки, пароли и заметки."
        } else {
            binding.btnTabFiles.setBackgroundResource(R.drawable.bg_button_primary)
            binding.btnTabMessages.setBackgroundResource(R.drawable.bg_button_secondary)
            binding.rvMessages.visibility = View.GONE
            binding.rvFiles.visibility = if (files.isEmpty()) View.GONE else View.VISIBLE
            binding.tvEmptyFeed.visibility = if (files.isEmpty()) View.VISIBLE else View.GONE
            binding.tvEmptyFeed.text = "Здесь появятся полученные и расшаренные файлы.\nПолученные файлы сохраняются в Загрузки/ProximusBridge."
        }
    }

    // ==================== SEND & PULL OPERATIONS ====================

    private fun withPeerPin(peer: PeerDevice, onReady: (String) -> Unit) {
        if (!peer.pinRequired) {
            onReady("")
            return
        }
        val cached = peerPinCache[peer.id]
        if (!cached.isNullOrBlank()) {
            onReady(cached)
            return
        }
        val input = EditText(this).apply {
            hint = "Введите PIN устройства ${peer.name}"
            setPadding(36, 24, 36, 24)
        }
        AlertDialog.Builder(this)
            .setTitle("Устройство защищено PIN-кодом")
            .setView(input)
            .setPositiveButton("Подтвердить") { _, _ ->
                val pin = input.text.toString().trim()
                peerPinCache[peer.id] = pin
                onReady(pin)
            }
            .setNegativeButton("Отмена", null)
            .show()
    }

    private fun sendTextToPeerWithPinCheck(peer: PeerDevice, text: String) {
        withPeerPin(peer) { pin ->
            val senderName = repository.getSettings().deviceName
            lifecycleScope.launch {
                val res = withContext(Dispatchers.IO) {
                    BridgeClient.sendText(peer, text, senderName, pin)
                }
                if (res.isSuccess) {
                    repository.addMessage(BridgeMessage(text = text, sender = "→ ${peer.name}", isOutgoing = true))
                    BridgeRuntime.updateMessages(repository.getMessages())
                    binding.etTextToSend.setText("")
                    toast("Текст отправлен на ${peer.name}")
                } else {
                    if (res.exceptionOrNull()?.message?.contains("PIN") == true) {
                        peerPinCache.remove(peer.id)
                    }
                    toast("Ошибка: ${res.exceptionOrNull()?.message}")
                }
            }
        }
    }

    private fun sendUrisToPeerWithPinCheck(peer: PeerDevice, uris: List<Uri>) {
        withPeerPin(peer) { pin ->
            val senderName = repository.getSettings().deviceName
            lifecycleScope.launch {
                var okCount = 0
                var lastErr: String? = null
                for (uri in uris) {
                    val res = withContext(Dispatchers.IO) {
                        BridgeClient.sendFileUri(
                            context = this@MainActivity,
                            repository = repository,
                            peer = peer,
                            uri = uri,
                            senderName = senderName,
                            pin = pin,
                            onProgress = { BridgeRuntime.updateProgress(it) }
                        )
                    }
                    if (res.isSuccess) {
                        okCount++
                    } else {
                        lastErr = res.exceptionOrNull()?.message
                        if (lastErr?.contains("PIN") == true) {
                            peerPinCache.remove(peer.id)
                            break
                        }
                    }
                }
                if (okCount > 0) {
                    toast("Отправлено на ${peer.name}: $okCount ф.")
                }
                if (lastErr != null) {
                    toast("Ошибка отправки: $lastErr")
                }
            }
        }
    }

    private fun openRemoteFileBrowser(peer: PeerDevice) {
        withPeerPin(peer) { pin ->
            toast("Загрузка списка файлов с ${peer.name}…")
            lifecycleScope.launch {
                val res = withContext(Dispatchers.IO) {
                    BridgeClient.fetchRemoteFiles(peer, pin)
                }
                if (res.isFailure) {
                    if (res.exceptionOrNull()?.message?.contains("PIN") == true) {
                        peerPinCache.remove(peer.id)
                    }
                    toast("Ошибка: ${res.exceptionOrNull()?.message}")
                    return@launch
                }
                val remoteFiles = res.getOrDefault(emptyList())
                if (remoteFiles.isEmpty()) {
                    toast("На устройстве ${peer.name} пока нет расшаренных или полученных файлов")
                    return@launch
                }
                val labels = remoteFiles.map { f ->
                    "${f.name}  (${FormatUtils.formatSize(f.size)})"
                }.toTypedArray()

                AlertDialog.Builder(this@MainActivity)
                    .setTitle("Файлы на ${peer.name} — нажмите, чтобы скачать")
                    .setItems(labels) { _, which ->
                        val chosen = remoteFiles[which]
                        lifecycleScope.launch {
                            val dl = withContext(Dispatchers.IO) {
                                BridgeClient.downloadRemoteFile(
                                    repository = repository,
                                    peer = peer,
                                    remote = chosen,
                                    pin = pin,
                                    onProgress = { BridgeRuntime.updateProgress(it) }
                                )
                            }
                            if (dl.isSuccess) {
                                BridgeRuntime.updateFiles(repository.getFiles())
                                toast("Скачано: ${dl.getOrNull()?.name}")
                            } else {
                                toast("Ошибка скачивания: ${dl.exceptionOrNull()?.message}")
                            }
                        }
                    }
                    .setNegativeButton("Закрыть", null)
                    .show()
            }
        }
    }

    // ==================== DIALOGS & SYSTEM ACTIONS ====================

    private fun showQrDialog() {
        val port = BridgeRuntime.serverPort.value.takeIf { it > 0 } ?: DiscoveryManager.DEFAULT_HTTP_PORT
        val url = "http://${LanUtils.getLocalLanIp()}:$port"
        val pin = repository.getSettings().pinCode

        val b = DialogQrBinding.inflate(layoutInflater)
        b.tvQrUrl.text = url
        if (pin.isNotBlank()) {
            b.tvQrPinHint.visibility = View.VISIBLE
            b.tvQrPinHint.text = "PIN-код доступа: $pin"
        }
        try {
            b.ivQrCode.setImageBitmap(LanUtils.generateQrBitmap(url, 512))
        } catch (_: Exception) {}

        val dlg = AlertDialog.Builder(this).setView(b.root).create()
        b.btnCloseQr.setOnClickListener { dlg.dismiss() }
        dlg.show()
    }

    private fun showSettingsDialog() {
        val current = repository.getSettings()
        val b = DialogSettingsBinding.inflate(layoutInflater)
        b.etDeviceName.setText(current.deviceName)
        b.etPinCode.setText(current.pinCode)
        b.cbAutoCopyText.isChecked = current.autoCopyText

        val dlg = AlertDialog.Builder(this).setView(b.root).create()
        b.btnSettingsCancel.setOnClickListener { dlg.dismiss() }
        b.btnSettingsSave.setOnClickListener {
            val newName = b.etDeviceName.text.toString().trim().ifBlank { current.deviceName }
            val newPin = b.etPinCode.text.toString().trim()
            repository.saveSettings(newName, newPin, b.cbAutoCopyText.isChecked)
            refreshHeaderFromSettings()
            BridgeRuntime.triggerProbe()
            toast("Настройки сохранены")
            dlg.dismiss()
        }
        dlg.show()
    }

    private fun showAddManualPeerDialog() {
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(44, 24, 44, 8)
        }
        val etIp = EditText(this).apply {
            hint = "IP-адрес (например: 192.168.1.10)"
        }
        val etPort = EditText(this).apply {
            hint = "Порт (по умолчанию 47556)"
            setText(DiscoveryManager.DEFAULT_HTTP_PORT.toString())
        }
        layout.addView(etIp)
        layout.addView(etPort)

        AlertDialog.Builder(this)
            .setTitle("Добавить устройство по IP")
            .setView(layout)
            .setPositiveButton("Подключить") { _, _ ->
                val ip = etIp.text.toString().trim()
                val port = etPort.text.toString().trim().toIntOrNull() ?: DiscoveryManager.DEFAULT_HTTP_PORT
                if (ip.isBlank()) {
                    toast("Введите IP-адрес")
                    return@setPositiveButton
                }
                lifecycleScope.launch {
                    val probed = withContext(Dispatchers.IO) { BridgeClient.probeDevice(ip, port) }
                    val peer = probed ?: PeerDevice(
                        id = "manual_$ip:$port",
                        name = ip,
                        platform = "windows",
                        ip = ip,
                        port = port,
                        isManual = true
                    )
                    repository.addManualPeer(peer)
                    selectedPeer = peer
                    BridgeRuntime.notifyManualPeersUpdated()
                    toast(if (probed != null) "Найдено устройство: ${probed.name}" else "Устройство $ip:$port добавлено")
                }
            }
            .setNegativeButton("Отмена", null)
            .show()
    }

    private fun openOrInstallFile(item: BridgeFileItem) {
        if (item.isApk() && !item.isShared) {
            if (!packageManager.canRequestPackageInstalls()) {
                toast("Разрешите установку APK для ProximusBridge и повторите нажатие")
                try {
                    val i = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$packageName"))
                    startActivity(i)
                } catch (_: Exception) {}
                return
            }
        }

        val uri: Uri? = when {
            item.localPath.isNotBlank() && File(item.localPath).exists() -> {
                FileProvider.getUriForFile(this, "$packageName.fileprovider", File(item.localPath))
            }
            item.contentUri.isNotBlank() -> Uri.parse(item.contentUri)
            else -> null
        }

        if (uri == null) {
            toast("Файл больше не найден на устройстве")
            return
        }

        try {
            val mime = repository.guessMimeType(item.name)
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, mime)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(intent)
        } catch (_: Exception) {
            toast("Нет подходящего приложения для открытия ${item.name}")
        }
    }

    private fun handleIncomingShareIntent(intent: Intent?) {
        if (intent == null) return
        when (intent.action) {
            Intent.ACTION_SEND -> {
                val text = intent.getStringExtra(Intent.EXTRA_TEXT)
                val streamUri = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(Intent.EXTRA_STREAM)
                }
                if (streamUri != null) {
                    pendingShareUris = listOf(streamUri)
                    binding.layoutPendingShare.visibility = View.VISIBLE
                    val n = repository.queryDisplayName(streamUri) ?: "файл"
                    binding.tvPendingShareInfo.text = "Готов к отправке файл: $n"
                } else if (!text.isNullOrBlank()) {
                    binding.etTextToSend.setText(text)
                    toast("Текст готов — выберите устройство и нажмите «Отправить текст»")
                }
            }
            Intent.ACTION_SEND_MULTIPLE -> {
                val uris = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM)
                }
                if (!uris.isNullOrEmpty()) {
                    pendingShareUris = uris
                    binding.layoutPendingShare.visibility = View.VISIBLE
                    binding.tvPendingShareInfo.text = "Готово к отправке файлов: ${uris.size}"
                }
            }
        }
    }

    private fun copyToClipboard(text: String) {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("ProximusBridge", text))
        toast("Скопировано в буфер обмена")
    }

    private fun openExternalUrl(url: String) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        } catch (_: Exception) {
            toast("Не удалось открыть ссылку")
        }
    }

    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }
}

package com.proximusbridge.data

import android.app.UiModeManager
import android.content.ContentValues
import android.content.Context
import android.content.res.Configuration
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID

class BridgeRepository(private val context: Context) {

    private val prefs = context.getSharedPreferences("proximus_bridge_prefs", Context.MODE_PRIVATE)
    private val lock = Any()

    fun isAndroidTv(): Boolean {
        val uiMode = context.getSystemService(Context.UI_MODE_SERVICE) as? UiModeManager
        return uiMode?.currentModeType == Configuration.UI_MODE_TYPE_TELEVISION
    }

    fun platformType(): String = if (isAndroidTv()) "android_tv" else "android"

    fun getSettings(): BridgeSettings {
        var devId = prefs.getString(KEY_DEVICE_ID, null)
        if (devId.isNullOrBlank()) {
            devId = UUID.randomUUID().toString()
            prefs.edit().putString(KEY_DEVICE_ID, devId).apply()
        }
        val defaultName = buildString {
            val prefix = if (isAndroidTv()) "TV " else ""
            val model = Build.MODEL?.trim().orEmpty()
            append(prefix)
            append(if (model.isNotBlank()) model else "Android")
        }
        val name = prefs.getString(KEY_DEVICE_NAME, null)?.takeIf { it.isNotBlank() } ?: defaultName
        val pin = prefs.getString(KEY_PIN_CODE, "") ?: ""
        val autoCopy = prefs.getBoolean(KEY_AUTO_COPY, true)
        return BridgeSettings(devId, name, pin, autoCopy)
    }

    fun saveSettings(name: String, pinCode: String, autoCopyText: Boolean) {
        prefs.edit()
            .putString(KEY_DEVICE_NAME, name.trim())
            .putString(KEY_PIN_CODE, pinCode.trim())
            .putBoolean(KEY_AUTO_COPY, autoCopyText)
            .apply()
    }

    fun getManualPeers(): List<PeerDevice> = synchronized(lock) {
        val raw = prefs.getString(KEY_MANUAL_PEERS, "[]") ?: "[]"
        val list = mutableListOf<PeerDevice>()
        try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                list.add(
                    PeerDevice(
                        id = o.optString("id", UUID.randomUUID().toString()),
                        name = o.optString("name", o.optString("ip")),
                        platform = o.optString("platform", "windows"),
                        ip = o.optString("ip"),
                        port = o.optInt("port", 47556),
                        pinRequired = o.optBoolean("pinRequired", false),
                        isManual = true,
                        lastSeenMs = Long.MAX_VALUE
                    )
                )
            }
        } catch (_: Exception) {}
        list
    }

    fun addManualPeer(peer: PeerDevice) = synchronized(lock) {
        val list = getManualPeers().filterNot { it.ip == peer.ip && it.port == peer.port }.toMutableList()
        list.add(0, peer.copy(isManual = true))
        val arr = JSONArray()
        list.forEach { p ->
            arr.put(JSONObject().apply {
                put("id", p.id)
                put("name", p.name)
                put("platform", p.platform)
                put("ip", p.ip)
                put("port", p.port)
                put("pinRequired", p.pinRequired)
            })
        }
        prefs.edit().putString(KEY_MANUAL_PEERS, arr.toString()).apply()
    }

    fun getFiles(): List<BridgeFileItem> = synchronized(lock) {
        val raw = prefs.getString(KEY_FILES, "[]") ?: "[]"
        val list = mutableListOf<BridgeFileItem>()
        try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                list.add(
                    BridgeFileItem(
                        id = o.optString("id"),
                        name = o.optString("name"),
                        size = o.optLong("size", 0L),
                        sender = o.optString("sender"),
                        timestampMs = o.optLong("timestampMs", 0L),
                        isShared = o.optBoolean("isShared", false),
                        contentUri = o.optString("contentUri", ""),
                        localPath = o.optString("localPath", "")
                    )
                )
            }
        } catch (_: Exception) {}
        list
    }

    fun addFileItem(item: BridgeFileItem) = synchronized(lock) {
        val list = getFiles().toMutableList()
        list.add(0, item)
        saveFilesLocked(list.take(150))
    }

    fun removeFileItem(id: String) = synchronized(lock) {
        val list = getFiles().filterNot { it.id == id }
        saveFilesLocked(list)
    }

    fun findFileById(id: String): BridgeFileItem? = getFiles().firstOrNull { it.id == id }

    private fun saveFilesLocked(list: List<BridgeFileItem>) {
        val arr = JSONArray()
        list.forEach { f ->
            arr.put(JSONObject().apply {
                put("id", f.id)
                put("name", f.name)
                put("size", f.size)
                put("sender", f.sender)
                put("timestampMs", f.timestampMs)
                put("isShared", f.isShared)
                put("contentUri", f.contentUri)
                put("localPath", f.localPath)
            })
        }
        prefs.edit().putString(KEY_FILES, arr.toString()).apply()
    }

    fun getMessages(): List<BridgeMessage> = synchronized(lock) {
        val raw = prefs.getString(KEY_MESSAGES, "[]") ?: "[]"
        val list = mutableListOf<BridgeMessage>()
        try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                list.add(
                    BridgeMessage(
                        id = o.optString("id"),
                        text = o.optString("text"),
                        sender = o.optString("sender"),
                        timestampMs = o.optLong("timestampMs", 0L),
                        isOutgoing = o.optBoolean("isOutgoing", false)
                    )
                )
            }
        } catch (_: Exception) {}
        list
    }

    fun addMessage(msg: BridgeMessage) = synchronized(lock) {
        val list = getMessages().toMutableList()
        list.add(0, msg)
        saveMessagesLocked(list.take(100))
    }

    fun removeMessage(id: String) = synchronized(lock) {
        val list = getMessages().filterNot { it.id == id }
        saveMessagesLocked(list)
    }

    private fun saveMessagesLocked(list: List<BridgeMessage>) {
        val arr = JSONArray()
        list.forEach { m ->
            arr.put(JSONObject().apply {
                put("id", m.id)
                put("text", m.text)
                put("sender", m.sender)
                put("timestampMs", m.timestampMs)
                put("isOutgoing", m.isOutgoing)
            })
        }
        prefs.edit().putString(KEY_MESSAGES, arr.toString()).apply()
    }

    data class IncomingFileTarget(
        val finalName: String,
        val outputStream: OutputStream,
        val localFile: File?,
        val mediaUri: Uri?,
        val onComplete: (Long) -> BridgeFileItem
    )

    fun createIncomingFileTarget(rawName: String, sender: String): IncomingFileTarget {
        val safeName = FormatUtils.sanitizeFileName(rawName)
        val isApk = safeName.lowercase().endsWith(".apk")

        if (isApk) {
            val dir = File(context.getExternalFilesDir("Received"), "").apply { mkdirs() }
            val dest = uniqueFile(dir, safeName)
            val fos = FileOutputStream(dest)
            return IncomingFileTarget(
                finalName = dest.name,
                outputStream = fos,
                localFile = dest,
                mediaUri = null,
                onComplete = { size ->
                    mirrorToDownloadsQuietly(dest)
                    BridgeFileItem(
                        name = dest.name,
                        size = size,
                        sender = sender,
                        isShared = false,
                        localPath = dest.absolutePath
                    )
                }
            )
        }

        try {
            val mime = guessMimeType(safeName)
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, safeName)
                put(MediaStore.Downloads.MIME_TYPE, mime)
                put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/ProximusBridge")
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val resolver = context.contentResolver
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            if (uri != null) {
                val out = resolver.openOutputStream(uri)
                if (out != null) {
                    return IncomingFileTarget(
                        finalName = safeName,
                        outputStream = out,
                        localFile = null,
                        mediaUri = uri,
                        onComplete = { size ->
                            val doneVals = ContentValues().apply {
                                put(MediaStore.Downloads.IS_PENDING, 0)
                            }
                            try { resolver.update(uri, doneVals, null, null) } catch (_: Exception) {}
                            BridgeFileItem(
                                name = queryDisplayName(uri) ?: safeName,
                                size = size,
                                sender = sender,
                                isShared = false,
                                contentUri = uri.toString()
                            )
                        }
                    )
                }
            }
        } catch (_: Exception) {}

        val dir = File(context.getExternalFilesDir("Received"), "").apply { mkdirs() }
        val dest = uniqueFile(dir, safeName)
        return IncomingFileTarget(
            finalName = dest.name,
            outputStream = FileOutputStream(dest),
            localFile = dest,
            mediaUri = null,
            onComplete = { size ->
                BridgeFileItem(
                    name = dest.name,
                    size = size,
                    sender = sender,
                    isShared = false,
                    localPath = dest.absolutePath
                )
            }
        )
    }

    fun openFileInputStream(item: BridgeFileItem): InputStream? {
        if (item.localPath.isNotBlank()) {
            val f = File(item.localPath)
            if (f.exists() && f.isFile) return FileInputStream(f)
        }
        if (item.contentUri.isNotBlank()) {
            return try {
                context.contentResolver.openInputStream(Uri.parse(item.contentUri))
            } catch (_: Exception) {
                null
            }
        }
        return null
    }

    fun resolveFileSize(item: BridgeFileItem): Long {
        if (item.localPath.isNotBlank()) {
            val f = File(item.localPath)
            if (f.exists()) return f.length()
        }
        if (item.size > 0) return item.size
        if (item.contentUri.isNotBlank()) {
            return queryFileSize(Uri.parse(item.contentUri))
        }
        return 0L
    }

    fun queryDisplayName(uri: Uri): String? {
        return try {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
        } catch (_: Exception) {
            null
        }
    }

    fun queryFileSize(uri: Uri): Long {
        return try {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getLong(0) else -1L
            } ?: -1L
        } catch (_: Exception) {
            -1L
        }
    }

    fun guessMimeType(fileName: String): String {
        val ext = fileName.substringAfterLast('.', "").lowercase()
        if (ext == "apk") return "application/vnd.android.package-archive"
        if (ext.isBlank()) return "application/octet-stream"
        return MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "application/octet-stream"
    }

    private fun mirrorToDownloadsQuietly(file: File) {
        try {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, file.name)
                put(MediaStore.Downloads.MIME_TYPE, guessMimeType(file.name))
                put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/ProximusBridge")
            }
            val resolver = context.contentResolver
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: return
            resolver.openOutputStream(uri)?.use { out ->
                FileInputStream(file).use { inp -> inp.copyTo(out, 65536) }
            }
        } catch (_: Exception) {}
    }

    private fun uniqueFile(dir: File, name: String): File {
        var candidate = File(dir, name)
        if (!candidate.exists()) return candidate
        val dot = name.lastIndexOf('.')
        val stem = if (dot > 0) name.substring(0, dot) else name
        val ext = if (dot > 0) name.substring(dot) else ""
        var counter = 1
        while (candidate.exists()) {
            candidate = File(dir, "$stem ($counter)$ext")
            counter++
        }
        return candidate
    }

    companion object {
        private const val KEY_DEVICE_ID = "device_id"
        private const val KEY_DEVICE_NAME = "device_name"
        private const val KEY_PIN_CODE = "pin_code"
        private const val KEY_AUTO_COPY = "auto_copy"
        private const val KEY_FILES = "files_json"
        private const val KEY_MESSAGES = "messages_json"
        private const val KEY_MANUAL_PEERS = "manual_peers_json"
    }
}

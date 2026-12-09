package com.proximusbridge.data

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

data class PeerDevice(
    val id: String,
    val name: String,
    val platform: String,
    val ip: String,
    val port: Int,
    val pinRequired: Boolean = false,
    val isManual: Boolean = false,
    val lastSeenMs: Long = System.currentTimeMillis()
) {
    fun platformIcon(): String = when (platform.lowercase()) {
        "android_tv" -> "📺"
        "windows", "windows_portable" -> "💻"
        else -> "📱"
    }

    fun platformLabel(): String = when (platform.lowercase()) {
        "android_tv" -> "Android TV"
        "windows" -> "Windows ПК"
        "windows_portable" -> "Windows Portable"
        else -> "Android"
    }
}

data class BridgeFileItem(
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    val size: Long,
    val sender: String,
    val timestampMs: Long = System.currentTimeMillis(),
    val isShared: Boolean = false,
    val contentUri: String = "",
    val localPath: String = ""
) {
    fun isApk(): Boolean = name.lowercase().endsWith(".apk")
}

data class RemoteFileItem(
    val id: String,
    val name: String,
    val size: Long,
    val sender: String,
    val timestampMs: Long,
    val isShared: Boolean
)

data class BridgeMessage(
    val id: String = UUID.randomUUID().toString(),
    val text: String,
    val sender: String,
    val timestampMs: Long = System.currentTimeMillis(),
    val isOutgoing: Boolean = false
)

data class BridgeSettings(
    val deviceId: String,
    val deviceName: String,
    val pinCode: String = "",
    val autoCopyText: Boolean = true
)

data class TransferProgress(
    val active: Boolean = false,
    val label: String = "",
    val percent: Int = 0
)

object FormatUtils {
    fun formatSize(bytes: Long): String {
        if (bytes < 0) return "—"
        if (bytes < 1024) return "$bytes Б"
        val kb = bytes / 1024.0
        if (kb < 1024) return String.format(Locale.US, "%.1f КБ", kb)
        val mb = kb / 1024.0
        if (mb < 1024) return String.format(Locale.US, "%.1f МБ", mb)
        val gb = mb / 1024.0
        return String.format(Locale.US, "%.2f ГБ", gb)
    }

    fun formatTime(timestampMs: Long): String {
        return SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(timestampMs))
    }

    fun extractFirstUrl(text: String): String? {
        val regex = Regex("""https?://[^\s<>"]+""", RegexOption.IGNORE_CASE)
        return regex.find(text)?.value
    }

    fun sanitizeFileName(raw: String): String {
        val base = raw.substringAfterLast('/').substringAfterLast('\\').trim()
        val cleaned = base.replace(Regex("""[<>:"/\\|?*\u0000-\u001F]"""), "_")
        return if (cleaned.isBlank()) "file_${System.currentTimeMillis()}" else cleaned.take(180)
    }
}

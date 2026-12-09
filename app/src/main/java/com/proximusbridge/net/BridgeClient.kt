package com.proximusbridge.net

import android.content.Context
import android.net.Uri
import com.proximusbridge.data.BridgeFileItem
import com.proximusbridge.data.BridgeRepository
import com.proximusbridge.data.PeerDevice
import com.proximusbridge.data.RemoteFileItem
import com.proximusbridge.data.TransferProgress
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.Locale

object BridgeClient {

    fun probeDevice(ip: String, port: Int): PeerDevice? {
        return try {
            val conn = (URL("http://$ip:$port/api/info").openConnection() as HttpURLConnection).apply {
                connectTimeout = 4000
                readTimeout = 4000
                requestMethod = "GET"
            }
            if (conn.responseCode !in 200..299) return null
            val body = conn.inputStream.bufferedReader().use { it.readText() }
            val j = JSONObject(body)
            PeerDevice(
                id = j.optString("id", "$ip:$port"),
                name = j.optString("name", ip),
                platform = j.optString("platform", "windows"),
                ip = ip,
                port = port,
                pinRequired = j.optBoolean("pinRequired", false),
                isManual = true
            )
        } catch (_: Exception) {
            null
        }
    }

    fun sendText(peer: PeerDevice, text: String, senderName: String, pin: String): Result<Unit> {
        return try {
            val url = URL("http://${peer.ip}:${peer.port}/api/message")
            val body = JSONObject().apply {
                put("text", text)
                put("sender", senderName)
            }.toString().toByteArray(StandardCharsets.UTF_8)

            val conn = (url.openConnection() as HttpURLConnection).apply {
                connectTimeout = 6000
                readTimeout = 10000
                requestMethod = "POST"
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
                if (pin.isNotBlank()) setRequestProperty("X-Pin", pin)
                setFixedLengthStreamingMode(body.size)
            }
            conn.outputStream.use { it.write(body) }
            val code = conn.responseCode
            if (code in 200..299) {
                Result.success(Unit)
            } else {
                val err = readError(conn)
                Result.failure(IllegalStateException(if (code == 403) "Неверный PIN-код" else "HTTP $code: $err"))
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    fun sendFileUri(
        context: Context,
        repository: BridgeRepository,
        peer: PeerDevice,
        uri: Uri,
        senderName: String,
        pin: String,
        onProgress: (TransferProgress) -> Unit
    ): Result<String> {
        val fileName = repository.queryDisplayName(uri) ?: "file_${System.currentTimeMillis()}"
        val fileSize = repository.queryFileSize(uri)
        val input = context.contentResolver.openInputStream(uri)
            ?: return Result.failure(IllegalStateException("Не удалось открыть файл: $fileName"))

        return try {
            val url = URL("http://${peer.ip}:${peer.port}/api/upload")
            val conn = (url.openConnection() as HttpURLConnection).apply {
                connectTimeout = 8000
                readTimeout = 60000
                requestMethod = "POST"
                doOutput = true
                setRequestProperty("Content-Type", "application/octet-stream")
                setRequestProperty("X-File-Name", URLEncoder.encode(fileName, "UTF-8").replace("+", "%20"))
                setRequestProperty("X-Sender-Name", URLEncoder.encode(senderName, "UTF-8").replace("+", "%20"))
                if (pin.isNotBlank()) setRequestProperty("X-Pin", pin)
                if (fileSize >= 0) {
                    setFixedLengthStreamingMode(fileSize)
                } else {
                    setChunkedStreamingMode(65536)
                }
            }

            onProgress(TransferProgress(true, "Отправка $fileName…", 0))
            val startMs = System.currentTimeMillis()
            var lastUiMs = 0L
            var sent = 0L

            input.use { src ->
                BufferedOutputStream(conn.outputStream, 65536).use { dst ->
                    val buf = ByteArray(65536)
                    while (true) {
                        val n = src.read(buf)
                        if (n <= 0) break
                        dst.write(buf, 0, n)
                        sent += n
                        val now = System.currentTimeMillis()
                        if (now - lastUiMs >= 150) {
                            lastUiMs = now
                            val elapsedSec = ((now - startMs).coerceAtLeast(1L)) / 1000.0
                            val mbps = (sent / (1024.0 * 1024.0)) / elapsedSec
                            val pct = if (fileSize > 0) ((sent * 100L) / fileSize).toInt().coerceIn(0, 100) else 0
                            val spd = String.format(Locale.US, "%.1f МБ/с", mbps)
                            onProgress(TransferProgress(true, "Отправка $fileName • $pct% ($spd)", pct))
                        }
                    }
                    dst.flush()
                }
            }

            val code = conn.responseCode
            if (code in 200..299) {
                Result.success(fileName)
            } else {
                val err = readError(conn)
                Result.failure(IllegalStateException(if (code == 403) "Неверный PIN-код" else "HTTP $code: $err"))
            }
        } catch (e: Exception) {
            Result.failure(e)
        } finally {
            onProgress(TransferProgress(false))
        }
    }

    fun fetchRemoteFiles(peer: PeerDevice, pin: String): Result<List<RemoteFileItem>> {
        return try {
            val conn = (URL("http://${peer.ip}:${peer.port}/api/files").openConnection() as HttpURLConnection).apply {
                connectTimeout = 5000
                readTimeout = 8000
                requestMethod = "GET"
                if (pin.isNotBlank()) setRequestProperty("X-Pin", pin)
            }
            val code = conn.responseCode
            if (code !in 200..299) {
                return Result.failure(IllegalStateException(if (code == 403) "Неверный PIN-код" else "HTTP $code"))
            }
            val body = conn.inputStream.bufferedReader().use { it.readText() }
            val arr = JSONArray(body)
            val list = mutableListOf<RemoteFileItem>()
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                list.add(
                    RemoteFileItem(
                        id = o.optString("id"),
                        name = o.optString("name"),
                        size = o.optLong("size", 0L),
                        sender = o.optString("sender"),
                        timestampMs = o.optLong("timestampMs", 0L),
                        isShared = o.optBoolean("isShared", false)
                    )
                )
            }
            Result.success(list)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    fun downloadRemoteFile(
        repository: BridgeRepository,
        peer: PeerDevice,
        remote: RemoteFileItem,
        pin: String,
        onProgress: (TransferProgress) -> Unit
    ): Result<BridgeFileItem> {
        return try {
            val encId = URLEncoder.encode(remote.id, "UTF-8")
            val conn = (URL("http://${peer.ip}:${peer.port}/api/download/$encId").openConnection() as HttpURLConnection).apply {
                connectTimeout = 8000
                readTimeout = 60000
                requestMethod = "GET"
                if (pin.isNotBlank()) setRequestProperty("X-Pin", pin)
            }
            val code = conn.responseCode
            if (code !in 200..299) {
                return Result.failure(IllegalStateException(if (code == 403) "Неверный PIN-код" else "HTTP $code"))
            }
            val totalLen = conn.contentLengthLong.takeIf { it > 0 } ?: remote.size
            val target = repository.createIncomingFileTarget(remote.name, peer.name)

            onProgress(TransferProgress(true, "Скачивание ${remote.name}…", 0))
            val startMs = System.currentTimeMillis()
            var lastUiMs = 0L
            var downloaded = 0L

            conn.inputStream.use { src ->
                target.outputStream.use { dst ->
                    val buf = ByteArray(65536)
                    while (true) {
                        val n = src.read(buf)
                        if (n <= 0) break
                        dst.write(buf, 0, n)
                        downloaded += n
                        val now = System.currentTimeMillis()
                        if (now - lastUiMs >= 150) {
                            lastUiMs = now
                            val elapsedSec = ((now - startMs).coerceAtLeast(1L)) / 1000.0
                            val mbps = (downloaded / (1024.0 * 1024.0)) / elapsedSec
                            val pct = if (totalLen > 0) ((downloaded * 100L) / totalLen).toInt().coerceIn(0, 100) else 0
                            val spd = String.format(Locale.US, "%.1f МБ/с", mbps)
                            onProgress(TransferProgress(true, "Скачивание ${remote.name} • $pct% ($spd)", pct))
                        }
                    }
                    dst.flush()
                }
            }

            val saved = target.onComplete(downloaded)
            repository.addFileItem(saved)
            Result.success(saved)
        } catch (e: Exception) {
            Result.failure(e)
        } finally {
            onProgress(TransferProgress(false))
        }
    }

    private fun readError(conn: HttpURLConnection): String {
        return try {
            conn.errorStream?.bufferedReader()?.use { it.readText() } ?: ""
        } catch (_: Exception) {
            ""
        }
    }
}

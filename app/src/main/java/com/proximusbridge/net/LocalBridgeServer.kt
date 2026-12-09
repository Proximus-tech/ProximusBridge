package com.proximusbridge.net

import com.proximusbridge.data.BridgeFileItem
import com.proximusbridge.data.BridgeMessage
import com.proximusbridge.data.BridgeRepository
import com.proximusbridge.data.FormatUtils
import com.proximusbridge.data.TransferProgress
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

class LocalBridgeServer(
    private val repository: BridgeRepository,
    private val onFileReceived: (BridgeFileItem) -> Unit,
    private val onMessageReceived: (BridgeMessage) -> Unit,
    private val onProgressChanged: (TransferProgress) -> Unit
) {
    private val running = AtomicBoolean(false)
    private var serverSocket: ServerSocket? = null
    private var executor: ExecutorService? = null

    var boundPort: Int = 0
        private set

    fun start(preferredPort: Int = DiscoveryManager.DEFAULT_HTTP_PORT): Int {
        stop()
        var ss: ServerSocket? = null
        for (p in preferredPort..(preferredPort + 15)) {
            try {
                ss = ServerSocket(p, 64)
                boundPort = p
                break
            } catch (_: Exception) {}
        }
        if (ss == null) {
            ss = ServerSocket(0, 64)
            boundPort = ss.localPort
        }

        val pool = Executors.newCachedThreadPool()
        serverSocket = ss
        executor = pool
        running.set(true)

        pool.execute {
            while (running.get()) {
                try {
                    val client = ss.accept()
                    client.tcpNoDelay = true
                    pool.execute { handleClient(client) }
                } catch (_: Exception) {
                    if (!running.get()) break
                }
            }
        }
        return boundPort
    }

    fun stop() {
        running.set(false)
        try { serverSocket?.close() } catch (_: Exception) {}
        serverSocket = null
        try { executor?.shutdownNow() } catch (_: Exception) {}
        executor = null
        boundPort = 0
    }

    private fun handleClient(socket: Socket) {
        try {
            socket.soTimeout = 30_000
            val inp = socket.getInputStream()
            val out = socket.getOutputStream()

            val headerBytes = readHttpHeaders(inp) ?: return
            val headerText = String(headerBytes, StandardCharsets.ISO_8859_1)
            val lines = headerText.split("\r\n")
            if (lines.isEmpty()) return

            val reqParts = lines[0].trim().split(" ")
            if (reqParts.size < 2) return
            val method = reqParts[0].uppercase()
            val fullTarget = reqParts[1]
            val path = fullTarget.substringBefore('?')
            val queryParams = parseQuery(fullTarget.substringAfter('?', ""))

            val headers = mutableMapOf<String, String>()
            for (i in 1 until lines.size) {
                val line = lines[i]
                val colon = line.indexOf(':')
                if (colon > 0) {
                    headers[line.substring(0, colon).trim().lowercase()] = line.substring(colon + 1).trim()
                }
            }

            if (method == "OPTIONS") {
                sendSimple(out, "204 No Content", "text/plain", ByteArray(0))
                return
            }

            if (headers["expect"]?.lowercase()?.contains("100-continue") == true) {
                out.write("HTTP/1.1 100 Continue\r\n\r\n".toByteArray(StandardCharsets.US_ASCII))
                out.flush()
            }

            if (method == "GET" && (path == "/" || path == "/index.html")) {
                val html = buildWebUiHtml()
                sendSimple(out, "200 OK", "text/html; charset=utf-8", html.toByteArray(StandardCharsets.UTF_8))
                return
            }

            if (method == "GET" && path == "/api/info") {
                val s = repository.getSettings()
                val obj = JSONObject().apply {
                    put("app", "ProximusBridge")
                    put("v", 1)
                    put("id", s.deviceId)
                    put("name", s.deviceName)
                    put("platform", repository.platformType())
                    put("port", boundPort)
                    put("pinRequired", s.pinCode.isNotBlank())
                }
                sendJson(out, "200 OK", obj.toString())
                return
            }

            // PIN validation for protected API endpoints
            val requiredPin = repository.getSettings().pinCode
            if (requiredPin.isNotBlank()) {
                val providedPin = headers["x-pin"] ?: queryParams["pin"] ?: ""
                if (providedPin != requiredPin) {
                    sendJson(out, "403 Forbidden", """{"ok":false,"error":"Требуется верный PIN-код"}""")
                    return
                }
            }

            when {
                method == "GET" && path == "/api/files" -> {
                    val arr = JSONArray()
                    repository.getFiles().forEach { f ->
                        arr.put(JSONObject().apply {
                            put("id", f.id)
                            put("name", f.name)
                            put("size", repository.resolveFileSize(f))
                            put("sender", f.sender)
                            put("timestampMs", f.timestampMs)
                            put("isShared", f.isShared)
                            put("isApk", f.isApk())
                        })
                    }
                    sendJson(out, "200 OK", arr.toString())
                }

                method == "GET" && path == "/api/messages" -> {
                    val arr = JSONArray()
                    repository.getMessages().forEach { m ->
                        arr.put(JSONObject().apply {
                            put("id", m.id)
                            put("text", m.text)
                            put("sender", m.sender)
                            put("timestampMs", m.timestampMs)
                            put("isOutgoing", m.isOutgoing)
                        })
                    }
                    sendJson(out, "200 OK", arr.toString())
                }

                method == "POST" && path == "/api/message" -> {
                    val contentLen = (headers["content-length"]?.toLongOrNull() ?: 0L).coerceIn(0L, 1_048_576L).toInt()
                    val bodyBytes = readExactBytes(inp, contentLen)
                    val obj = JSONObject(String(bodyBytes, StandardCharsets.UTF_8))
                    val text = obj.optString("text", "").trim()
                    val sender = obj.optString("sender", "Браузер").ifBlank { "Браузер" }
                    if (text.isEmpty()) {
                        sendJson(out, "400 Bad Request", """{"ok":false,"error":"Пустой текст"}""")
                    } else {
                        val msg = BridgeMessage(text = text, sender = sender, isOutgoing = false)
                        repository.addMessage(msg)
                        onMessageReceived(msg)
                        sendJson(out, "200 OK", JSONObject().apply {
                            put("ok", true)
                            put("id", msg.id)
                        }.toString())
                    }
                }

                method == "POST" && path == "/api/upload" -> {
                    handleUpload(inp, out, headers)
                }

                method == "GET" && path.startsWith("/api/download/") -> {
                    val fileId = path.removePrefix("/api/download/").trim()
                    handleDownload(out, fileId)
                }

                else -> {
                    sendJson(out, "404 Not Found", """{"ok":false,"error":"Not found"}""")
                }
            }
        } catch (_: Exception) {
        } finally {
            try { socket.close() } catch (_: Exception) {}
        }
    }

    private fun handleUpload(inp: InputStream, out: OutputStream, headers: Map<String, String>) {
        val contentLength = headers["content-length"]?.toLongOrNull() ?: -1L
        val rawName = headers["x-file-name"]?.let { safeUrlDecode(it) } ?: "file_${System.currentTimeMillis()}"
        val sender = headers["x-sender-name"]?.let { safeUrlDecode(it) }?.ifBlank { "Браузер" } ?: "Браузер"

        val target = repository.createIncomingFileTarget(rawName, sender)
        var totalRead = 0L
        val startMs = System.currentTimeMillis()
        var lastUiMs = 0L

        onProgressChanged(TransferProgress(true, "Приём: ${target.finalName}…", 0))

        try {
            target.outputStream.use { destOut ->
                val buf = ByteArray(65536)
                while (true) {
                    val toRead = if (contentLength >= 0) {
                        val rem = contentLength - totalRead
                        if (rem <= 0L) break
                        minOf(buf.size.toLong(), rem).toInt()
                    } else {
                        buf.size
                    }
                    val n = inp.read(buf, 0, toRead)
                    if (n <= 0) break
                    destOut.write(buf, 0, n)
                    totalRead += n

                    val now = System.currentTimeMillis()
                    if (now - lastUiMs >= 150) {
                        lastUiMs = now
                        val elapsedSec = ((now - startMs).coerceAtLeast(1L)) / 1000.0
                        val speedMb = (totalRead / (1024.0 * 1024.0)) / elapsedSec
                        val pct = if (contentLength > 0) ((totalRead * 100L) / contentLength).toInt().coerceIn(0, 100) else 0
                        val speedStr = String.format(java.util.Locale.US, "%.1f МБ/с", speedMb)
                        onProgressChanged(TransferProgress(true, "Приём ${target.finalName} • $pct% ($speedStr)", pct))
                    }
                }
                destOut.flush()
            }

            val savedItem = target.onComplete(totalRead)
            repository.addFileItem(savedItem)
            onFileReceived(savedItem)

            sendJson(out, "200 OK", JSONObject().apply {
                put("ok", true)
                put("id", savedItem.id)
                put("name", savedItem.name)
                put("size", savedItem.size)
            }.toString())
        } catch (e: Exception) {
            try { target.localFile?.delete() } catch (_: Exception) {}
            sendJson(out, "500 Internal Server Error", JSONObject().apply {
                put("ok", false)
                put("error", e.message ?: "Ошибка записи файла")
            }.toString())
        } finally {
            onProgressChanged(TransferProgress(false))
        }
    }

    private fun handleDownload(out: OutputStream, fileId: String) {
        val item = repository.findFileById(fileId)
        if (item == null) {
            sendJson(out, "404 Not Found", """{"ok":false,"error":"Файл не найден"}""")
            return
        }
        val stream = repository.openFileInputStream(item)
        if (stream == null) {
            sendJson(out, "404 Not Found", """{"ok":false,"error":"Файл недоступен на устройстве"}""")
            return
        }

        val size = repository.resolveFileSize(item)
        val mime = repository.guessMimeType(item.name)
        val encodedName = URLEncoder.encode(item.name, "UTF-8").replace("+", "%20")

        val head = buildString {
            append("HTTP/1.1 200 OK\r\n")
            append("Content-Type: ").append(mime).append("\r\n")
            if (size > 0) append("Content-Length: ").append(size).append("\r\n")
            append("Content-Disposition: attachment; filename*=UTF-8''").append(encodedName).append("\r\n")
            append("Access-Control-Allow-Origin: *\r\n")
            append("Connection: close\r\n\r\n")
        }
        out.write(head.toByteArray(StandardCharsets.ISO_8859_1))
        out.flush()

        stream.use { src ->
            val buf = ByteArray(65536)
            while (running.get()) {
                val n = src.read(buf)
                if (n <= 0) break
                out.write(buf, 0, n)
            }
            out.flush()
        }
    }

    private fun sendJson(out: OutputStream, status: String, json: String) {
        sendSimple(out, status, "application/json; charset=utf-8", json.toByteArray(StandardCharsets.UTF_8))
    }

    private fun sendSimple(out: OutputStream, status: String, contentType: String, body: ByteArray) {
        val header = buildString {
            append("HTTP/1.1 ").append(status).append("\r\n")
            append("Content-Type: ").append(contentType).append("\r\n")
            append("Content-Length: ").append(body.size).append("\r\n")
            append("Access-Control-Allow-Origin: *\r\n")
            append("Access-Control-Allow-Headers: *\r\n")
            append("Access-Control-Allow-Methods: GET, POST, OPTIONS\r\n")
            append("Connection: close\r\n\r\n")
        }
        out.write(header.toByteArray(StandardCharsets.ISO_8859_1))
        if (body.isNotEmpty()) out.write(body)
        out.flush()
    }

    private fun readHttpHeaders(inp: InputStream): ByteArray? {
        val buf = ByteArrayOutputStream(512)
        var state = 0
        while (buf.size() < 32768) {
            val b = inp.read()
            if (b == -1) return if (buf.size() == 0) null else buf.toByteArray()
            buf.write(b)
            state = when (state) {
                0 -> if (b == 13) 1 else 0
                1 -> if (b == 10) 2 else if (b == 13) 1 else 0
                2 -> if (b == 13) 3 else 0
                3 -> if (b == 10) 4 else 0
                else -> 0
            }
            if (state == 4) return buf.toByteArray()
        }
        return buf.toByteArray()
    }

    private fun readExactBytes(inp: InputStream, count: Int): ByteArray {
        val buf = ByteArray(count)
        var off = 0
        while (off < count) {
            val n = inp.read(buf, off, count - off)
            if (n <= 0) break
            off += n
        }
        return if (off == count) buf else buf.copyOf(off)
    }

    private fun parseQuery(query: String): Map<String, String> {
        if (query.isBlank()) return emptyMap()
        val map = mutableMapOf<String, String>()
        query.split('&').forEach { part ->
            val eq = part.indexOf('=')
            if (eq > 0) {
                map[safeUrlDecode(part.substring(0, eq))] = safeUrlDecode(part.substring(eq + 1))
            }
        }
        return map
    }

    private fun safeUrlDecode(s: String): String {
        return try {
            URLDecoder.decode(s, "UTF-8")
        } catch (_: Exception) {
            s
        }
    }

    private fun buildWebUiHtml(): String {
        val s = repository.getSettings()
        val devNameEsc = s.deviceName.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
        val pinBlock = if (s.pinCode.isNotBlank()) {
            """<div class="card"><label>PIN-код доступа</label><input id="pin" type="password" placeholder="Введите PIN" oninput="savePin()"></div>"""
        } else {
            """<input id="pin" type="hidden" value="">"""
        }
        return """<!DOCTYPE html>
<html lang="ru">
<head>
<meta charset="UTF-8">
<meta name="viewport" content="width=device-width,initial-scale=1">
<title>ProximusBridge — $devNameEsc</title>
<style>
  *{box-sizing:border-box}
  body{font-family:-apple-system,BlinkMacSystemFont,Roboto,Segoe UI,sans-serif;background:#0B1120;color:#F8FAFC;margin:0;padding:16px}
  .wrap{max-width:600px;margin:0 auto}
  h1{font-size:22px;margin:0 0 2px;color:#38BDF8}
  .sub{color:#94A3B8;font-size:13px;margin:0 0 14px}
  .card{background:#151F32;border:1px solid #2C3B55;border-radius:14px;padding:15px;margin-bottom:14px}
  h2{font-size:15px;margin:0 0 10px;color:#F8FAFC}
  label{display:block;font-size:12px;color:#94A3B8;margin-bottom:6px}
  input,textarea{width:100%;background:#0F172A;border:1px solid #2C3B55;border-radius:9px;color:#F8FAFC;padding:10px;font-size:14px}
  textarea{min-height:70px;resize:vertical}
  .drop{border:2px dashed #38BDF8;border-radius:12px;padding:18px;text-align:center;color:#94A3B8;margin-bottom:10px;cursor:pointer}
  button{width:100%;background:#10B981;color:#fff;border:none;border-radius:10px;padding:11px;font-size:14px;font-weight:700;margin-top:8px;cursor:pointer}
  button.sec{background:#1E293B;border:1px solid #38BDF8;color:#38BDF8}
  .bar-bg{height:10px;background:#0F172A;border-radius:6px;overflow:hidden;margin-top:10px;display:none}
  .bar{height:100%;width:0%;background:#10B981;transition:width .1s}
  .msg{margin-top:8px;font-size:13px;font-weight:600}
  .ok{color:#10B981}.err{color:#EF4444}
  .item{display:flex;align-items:center;justify-content:space-between;gap:10px;padding:10px 0;border-bottom:1px solid #2C3B55}
  .item:last-child{border-bottom:none}
  .iname{font-weight:600;font-size:14px;word-break:break-all}
  .imeta{font-size:12px;color:#94A3B8;margin-top:2px}
  .dl{background:#1E3A5F;color:#38BDF8;text-decoration:none;padding:7px 12px;border-radius:8px;font-size:13px;font-weight:700;white-space:nowrap}
  .copybtn{width:auto;margin:0;padding:7px 12px;font-size:12px}
</style>
</head>
<body>
<div class="wrap">
  <h1>ProximusBridge</h1>
  <p class="sub">Подключено к устройству: <b>$devNameEsc</b> • Локальный обмен в обе стороны</p>
  $pinBlock

  <div class="card">
    <h2>Отправить файлы на $devNameEsc</h2>
    <div class="drop" onclick="document.getElementById('fileIn').click()">
      Нажмите, чтобы выбрать файлы (можно несколько сразу, любого размера)
    </div>
    <input id="fileIn" type="file" multiple style="display:none" onchange="uploadFiles(this.files)">
    <div id="barBg" class="bar-bg"><div id="bar" class="bar"></div></div>
    <div id="upMsg" class="msg"></div>
  </div>

  <div class="card">
    <h2>Отправить текст или ссылку</h2>
    <textarea id="txtIn" placeholder="Вставьте ссылку, логин, пароль или заметку…"></textarea>
    <button class="sec" onclick="sendText()">Отправить текст на устройство</button>
    <div id="txtMsg" class="msg"></div>
  </div>

  <div class="card">
    <h2>Файлы на $devNameEsc (скачать к себе)</h2>
    <div id="filesList" style="color:#94A3B8;font-size:13px">Загрузка…</div>
  </div>

  <div class="card">
    <h2>Обмен текстом и ссылками</h2>
    <div id="msgsList" style="color:#94A3B8;font-size:13px">Загрузка…</div>
  </div>
</div>
<script>
const pinEl = document.getElementById('pin');
if (pinEl && pinEl.type !== 'hidden') {
  pinEl.value = localStorage.getItem('pb_pin') || '';
}
function getPin(){ return pinEl ? pinEl.value.trim() : ''; }
function savePin(){ localStorage.setItem('pb_pin', getPin()); loadAll(); }
function fmtSize(b){
  if(b<1024) return b+' Б';
  if(b<1048576) return (b/1024).toFixed(1)+' КБ';
  if(b<1073741824) return (b/1048576).toFixed(1)+' МБ';
  return (b/1073741824).toFixed(2)+' ГБ';
}
function esc(s){ return String(s).replace(/&/g,'&amp;').replace(/</g,'&lt;').replace(/>/g,'&gt;'); }

async function uploadFiles(fileList){
  const files = Array.from(fileList || []);
  if(!files.length) return;
  const barBg = document.getElementById('barBg');
  const bar = document.getElementById('bar');
  const msg = document.getElementById('upMsg');
  barBg.style.display = 'block';
  for(let i=0;i<files.length;i++){
    const f = files[i];
    msg.className='msg';
    msg.textContent='Отправка ('+(i+1)+'/'+files.length+'): '+f.name+'…';
    try{
      await new Promise((resolve,reject)=>{
        const xhr = new XMLHttpRequest();
        xhr.open('POST','/api/upload',true);
        xhr.setRequestHeader('X-File-Name', encodeURIComponent(f.name));
        xhr.setRequestHeader('X-Sender-Name', encodeURIComponent('Браузер'));
        if(getPin()) xhr.setRequestHeader('X-Pin', getPin());
        xhr.upload.onprogress = e => {
          if(e.lengthComputable){
            const pct = Math.round(e.loaded*100/e.total);
            bar.style.width = pct+'%';
            msg.textContent = 'Отправка '+f.name+' — '+pct+'%';
          }
        };
        xhr.onload = () => {
          if(xhr.status>=200 && xhr.status<300) resolve();
          else reject(new Error('HTTP '+xhr.status+': '+xhr.responseText));
        };
        xhr.onerror = () => reject(new Error('Ошибка сети'));
        xhr.send(f);
      });
    }catch(e){
      msg.className='msg err';
      msg.textContent='Ошибка: '+e.message;
      return;
    }
  }
  bar.style.width='100%';
  msg.className='msg ok';
  msg.textContent='Готово! Отправлено файлов: '+files.length;
  document.getElementById('fileIn').value='';
  loadAll();
}

async function sendText(){
  const txt = document.getElementById('txtIn').value.trim();
  const msg = document.getElementById('txtMsg');
  if(!txt){ msg.className='msg err'; msg.textContent='Введите текст'; return; }
  try{
    const r = await fetch('/api/message', {
      method:'POST',
      headers:{'Content-Type':'application/json','X-Pin':getPin()},
      body: JSON.stringify({text:txt, sender:'Браузер'})
    });
    const j = await r.json();
    if(j.ok){
      msg.className='msg ok';
      msg.textContent='Текст отправлен!';
      document.getElementById('txtIn').value='';
      loadAll();
    }else{
      msg.className='msg err';
      msg.textContent=j.error||'Ошибка';
    }
  }catch(e){
    msg.className='msg err';
    msg.textContent='Ошибка отправки';
  }
}

function copyText(t){
  navigator.clipboard?.writeText(t).then(()=>alert('Скопировано!')).catch(()=>prompt('Скопируйте текст:', t));
}

async function loadAll(){
  const headers = {'X-Pin': getPin()};
  try{
    const rf = await fetch('/api/files', {headers});
    if(rf.status===403){
      document.getElementById('filesList').innerHTML='<span class="err">Введите верный PIN-код выше</span>';
      document.getElementById('msgsList').innerHTML='<span class="err">Введите верный PIN-код выше</span>';
      return;
    }
    const files = await rf.json();
    const fl = document.getElementById('filesList');
    if(!files.length){ fl.textContent='Пока нет файлов для скачивания.'; }
    else {
      const pq = getPin() ? '?pin='+encodeURIComponent(getPin()) : '';
      fl.innerHTML = files.map(f=>
        '<div class="item"><div><div class="iname">'+esc(f.name)+'</div><div class="imeta">'+fmtSize(f.size)+' • '+esc(f.sender)+'</div></div>'+
        '<a class="dl" href="/api/download/'+encodeURIComponent(f.id)+pq+'">Скачать</a></div>'
      ).join('');
    }
    const rm = await fetch('/api/messages', {headers});
    const msgs = await rm.json();
    const ml = document.getElementById('msgsList');
    if(!msgs.length){ ml.textContent='Пока нет текстовых сообщений.'; }
    else {
      ml.innerHTML = msgs.map((m,idx)=>
        '<div class="item"><div><div class="iname">'+esc(m.text)+'</div><div class="imeta">от '+esc(m.sender)+'</div></div>'+
        '<button class="sec copybtn" onclick="copyText(window._msgs['+idx+'])">Копировать</button></div>'
      ).join('');
      window._msgs = msgs.map(m=>m.text);
    }
  }catch(e){}
}
loadAll();
setInterval(loadAll, 5000);
</script>
</body>
</html>"""
    }
}

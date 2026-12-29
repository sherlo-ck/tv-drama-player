package com.tvdrama.player.util

import android.util.Log
import com.google.gson.Gson
import com.google.gson.JsonObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.util.concurrent.Executors

/**
 * 局域网“手机扫码打字传到电视”轻量 HTTP 服务。
 * 手机与电视连接同一 Wi-Fi / 局域网后，扫二维码即可在浏览器直接输入剧名并推送到电视端触发搜索。
 */
class LanInputServer(
    private val historyProvider: () -> List<String>,
    private val onTextReceived: (String) -> Unit
) {
    private val gson = Gson()
    private val executor = Executors.newCachedThreadPool()

    @Volatile
    private var serverSocket: ServerSocket? = null

    @Volatile
    private var running = false

    @Volatile
    var boundPort: Int = 0
        private set

    @Synchronized
    fun start(): String? {
        val ip = detectLanIpv4() ?: return null
        if (!running || serverSocket == null || serverSocket?.isClosed == true) {
            val ss = try {
                ServerSocket(PREFERRED_PORT, 16, InetAddress.getByName("0.0.0.0"))
            } catch (_: Throwable) {
                ServerSocket(0, 16, InetAddress.getByName("0.0.0.0"))
            }
            serverSocket = ss
            boundPort = ss.localPort
            running = true
            executor.execute { acceptLoop(ss) }
            Log.i(TAG, "局域网扫码输入服务已启动: http://$ip:$boundPort/")
        }
        return "http://$ip:$boundPort/"
    }

    @Synchronized
    fun stop() {
        running = false
        runCatching { serverSocket?.close() }
        serverSocket = null
        boundPort = 0
        executor.shutdownNow()
    }

    private fun acceptLoop(ss: ServerSocket) {
        while (running && !ss.isClosed) {
            val socket = try {
                ss.accept()
            } catch (_: Throwable) {
                break
            }
            executor.execute { handleClient(socket) }
        }
    }

    private fun handleClient(socket: Socket) {
        socket.use { conn ->
            conn.soTimeout = 10_000
            val input = BufferedInputStream(conn.getInputStream())
            val output = BufferedOutputStream(conn.getOutputStream())
            try {
                val reqLine = readLine(input) ?: return
                val parts = reqLine.split(' ')
                if (parts.size < 2) return
                val method = parts[0].uppercase()
                val rawTarget = parts[1]
                val path = rawTarget.substringBefore('?')
                val query = rawTarget.substringAfter('?', "")

                val headers = HashMap<String, String>()
                while (true) {
                    val line = readLine(input) ?: break
                    if (line.isEmpty()) break
                    val idx = line.indexOf(':')
                    if (idx > 0) {
                        headers[line.substring(0, idx).trim().lowercase()] = line.substring(idx + 1).trim()
                    }
                }

                if (method == "OPTIONS") {
                    writeResponse(output, 204, "No Content", "text/plain; charset=utf-8", ByteArray(0))
                    return
                }

                val contentLength = headers["content-length"]?.toIntOrNull()?.coerceIn(0, 16 * 1024) ?: 0
                val bodyBytes = if (contentLength > 0) readExact(input, contentLength) else ByteArray(0)

                when {
                    path == "/" || path == "/index.html" -> {
                        val html = buildMobilePageHtml()
                        writeResponse(output, 200, "OK", "text/html; charset=utf-8", html.toByteArray(Charsets.UTF_8))
                    }
                    path == "/api/history" -> {
                        val json = gson.toJson(mapOf("history" to historyProvider()))
                        writeResponse(output, 200, "OK", "application/json; charset=utf-8", json.toByteArray(Charsets.UTF_8))
                    }
                    path == "/api/input" || path == "/search" -> {
                        val keyword = extractKeyword(query, headers["content-type"].orEmpty(), bodyBytes)
                        if (keyword.isEmpty()) {
                            val errJson = """{"ok":false,"message":"请输入要搜索的关键词"}"""
                            writeResponse(output, 400, "Bad Request", "application/json; charset=utf-8", errJson.toByteArray(Charsets.UTF_8))
                        } else {
                            onTextReceived(keyword)
                            val okJson = gson.toJson(mapOf("ok" to true, "keyword" to keyword))
                            writeResponse(output, 200, "OK", "application/json; charset=utf-8", okJson.toByteArray(Charsets.UTF_8))
                        }
                    }
                    else -> {
                        writeResponse(output, 404, "Not Found", "text/plain; charset=utf-8", "Not Found".toByteArray(Charsets.UTF_8))
                    }
                }
            } catch (e: Throwable) {
                Log.w(TAG, "处理手机扫码请求异常: ${e.message}")
            }
        }
    }

    private fun extractKeyword(query: String, contentType: String, bodyBytes: ByteArray): String {
        val fromQuery = parseQueryParam(query, "q") ?: parseQueryParam(query, "keyword") ?: parseQueryParam(query, "text")
        if (!fromQuery.isNullOrBlank()) return sanitizeKeyword(fromQuery)

        val rawBody = String(bodyBytes, Charsets.UTF_8).trim()
        if (rawBody.isEmpty()) return ""

        if (contentType.contains("json", ignoreCase = true) || rawBody.startsWith("{")) {
            val obj = runCatching { gson.fromJson(rawBody, JsonObject::class.java) }.getOrNull()
            val candidate = obj?.get("keyword")?.asString
                ?: obj?.get("q")?.asString
                ?: obj?.get("text")?.asString
            if (!candidate.isNullOrBlank()) return sanitizeKeyword(candidate)
        }

        if (rawBody.contains("=")) {
            val formVal = parseQueryParam(rawBody, "q")
                ?: parseQueryParam(rawBody, "keyword")
                ?: parseQueryParam(rawBody, "text")
            if (!formVal.isNullOrBlank()) return sanitizeKeyword(formVal)
        }
        return sanitizeKeyword(rawBody)
    }

    private fun sanitizeKeyword(raw: String): String =
        raw.replace('\r', ' ').replace('\n', ' ').replace(Regex("\\s+"), " ").trim().take(80)

    private fun parseQueryParam(query: String, key: String): String? {
        if (query.isBlank()) return null
        for (pair in query.split('&')) {
            val idx = pair.indexOf('=')
            if (idx <= 0) continue
            val k = runCatching { URLDecoder.decode(pair.substring(0, idx), "UTF-8") }.getOrDefault(pair.substring(0, idx))
            if (k == key) {
                val rawVal = pair.substring(idx + 1)
                return runCatching { URLDecoder.decode(rawVal, "UTF-8") }.getOrDefault(rawVal)
            }
        }
        return null
    }

    private fun readLine(input: InputStream): String? {
        val bos = ByteArrayOutputStream(128)
        var prev = -1
        while (true) {
            val b = input.read()
            if (b == -1) return if (bos.size() == 0) null else bos.toString("ISO-8859-1")
            if (b == '\n'.code) {
                val raw = bos.toByteArray()
                val len = if (prev == '\r'.code && raw.isNotEmpty()) raw.size - 1 else raw.size
                return String(raw, 0, len, Charsets.ISO_8859_1)
            }
            bos.write(b)
            prev = b
        }
    }

    private fun readExact(input: InputStream, length: Int): ByteArray {
        val buf = ByteArray(length)
        var read = 0
        while (read < length) {
            val n = input.read(buf, read, length - read)
            if (n <= 0) break
            read += n
        }
        return if (read == length) buf else buf.copyOf(read)
    }

    private fun writeResponse(
        out: OutputStream,
        code: Int,
        reason: String,
        contentType: String,
        body: ByteArray
    ) {
        val header = buildString {
            append("HTTP/1.1 $code $reason\r\n")
            append("Content-Type: $contentType\r\n")
            append("Content-Length: ${body.size}\r\n")
            append("Access-Control-Allow-Origin: *\r\n")
            append("Access-Control-Allow-Methods: GET, POST, OPTIONS\r\n")
            append("Access-Control-Allow-Headers: Content-Type\r\n")
            append("Cache-Control: no-store\r\n")
            append("Connection: close\r\n\r\n")
        }
        out.write(header.toByteArray(Charsets.US_ASCII))
        if (body.isNotEmpty()) out.write(body)
        out.flush()
    }

    private fun buildMobilePageHtml(): String = """
<!DOCTYPE html>
<html lang="zh-CN">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1,maximum-scale=1,user-scalable=no">
<title>剧享 TV · 手机扫码输字</title>
<style>
  * { box-sizing: border-box; }
  body { margin: 0; font-family: -apple-system, BlinkMacSystemFont, "PingFang SC", "Helvetica Neue", sans-serif; background: #0B0F17; color: #F3F6FA; padding: 24px 18px; }
  .card { max-width: 480px; margin: 0 auto; background: #151C28; border: 1px solid #283448; border-radius: 18px; padding: 22px 18px; }
  h1 { margin: 0 0 6px; font-size: 20px; color: #FF5A36; }
  p.sub { margin: 0 0 18px; font-size: 13px; color: #98A6BD; }
  form { display: flex; flex-direction: column; gap: 12px; }
  input[type=text] { width: 100%; padding: 14px 14px; font-size: 16px; border-radius: 12px; border: 1.5px solid #283448; background: #0B0F17; color: #FFF; outline: none; }
  input[type=text]:focus { border-color: #FF7A59; }
  .row { display: flex; gap: 10px; }
  button { flex: 1; padding: 13px; font-size: 16px; font-weight: 600; border-radius: 12px; border: none; cursor: pointer; }
  .primary { background: #FF5A36; color: #FFF; }
  .secondary { background: #1E2738; color: #F3F6FA; flex: 0 0 88px; }
  #status { min-height: 22px; margin-top: 12px; font-size: 14px; color: #22C55E; }
  .hist-wrap { margin-top: 18px; }
  .hist-title { font-size: 13px; color: #98A6BD; margin-bottom: 10px; }
  .chips { display: flex; flex-wrap: wrap; gap: 8px; }
  .chip { background: #1E2738; border: 1px solid #283448; color: #F3F6FA; border-radius: 999px; padding: 7px 14px; font-size: 14px; cursor: pointer; }
</style>
</head>
<body>
  <div class="card">
    <h1>剧享 TV · 手机输字</h1>
    <p class="sub">输入剧名或关键词，点击发送即可同步到电视搜索</p>
    <form id="f">
      <input id="kw" type="text" placeholder="请输入短剧名称，如：废土黑作坊" autocomplete="off" autofocus />
      <div class="row">
        <button class="primary" type="submit">发送到电视并搜索</button>
        <button class="secondary" type="button" id="clr">清空</button>
      </div>
    </form>
    <div id="status"></div>
    <div class="hist-wrap" id="histWrap" style="display:none;">
      <div class="hist-title">最近搜索历史（点击直接发送到电视）</div>
      <div class="chips" id="chips"></div>
    </div>
  </div>
<script>
  const kw = document.getElementById('kw');
  const status = document.getElementById('status');
  const chips = document.getElementById('chips');
  const histWrap = document.getElementById('histWrap');

  async function sendKeyword(text) {
    const clean = (text || '').trim();
    if (!clean) {
      status.style.color = '#FF7A59';
      status.textContent = '请先输入剧名或关键词';
      return;
    }
    status.style.color = '#98A6BD';
    status.textContent = '正在发送到电视...';
    try {
      const res = await fetch('/api/input', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json; charset=utf-8' },
        body: JSON.stringify({ keyword: clean })
      });
      const data = await res.json();
      if (data.ok) {
        status.style.color = '#22C55E';
        status.textContent = '已发送到电视：' + data.keyword;
        loadHistory();
      } else {
        status.style.color = '#FF7A59';
        status.textContent = data.message || '发送失败';
      }
    } catch (e) {
      status.style.color = '#FF7A59';
      status.textContent = '连接电视失败，请确认与电视在同一 Wi-Fi 下';
    }
  }

  async function loadHistory() {
    try {
      const res = await fetch('/api/history');
      const data = await res.json();
      const list = Array.isArray(data.history) ? data.history : [];
      chips.innerHTML = '';
      if (!list.length) { histWrap.style.display = 'none'; return; }
      histWrap.style.display = 'block';
      list.forEach(item => {
        const btn = document.createElement('button');
        btn.type = 'button';
        btn.className = 'chip';
        btn.textContent = item;
        btn.onclick = () => { kw.value = item; sendKeyword(item); };
        chips.appendChild(btn);
      });
    } catch (_) {}
  }

  document.getElementById('f').addEventListener('submit', e => {
    e.preventDefault();
    sendKeyword(kw.value);
  });
  document.getElementById('clr').addEventListener('click', () => {
    kw.value = '';
    kw.focus();
    status.textContent = '';
  });
  loadHistory();
</script>
</body>
</html>
    """.trimIndent()

    companion object {
        private const val TAG = "LanInputServer"
        private const val PREFERRED_PORT = 18688

        fun detectLanIpv4(): String? {
            val candidates = mutableListOf<Pair<Int, String>>()
            val ifaces = runCatching { NetworkInterface.getNetworkInterfaces()?.toList().orEmpty() }.getOrDefault(emptyList())
            for (iface in ifaces) {
                if (!iface.isUp || iface.isLoopback || iface.isVirtual) continue
                val name = iface.name.orEmpty().lowercase()
                if (name.startsWith("lo") || name.startsWith("tun") || name.startsWith("rmnet") || name.startsWith("p2p") || name.startsWith("dummy")) {
                    continue
                }
                for (addr in iface.inetAddresses.toList()) {
                    if (addr !is Inet4Address || addr.isLoopbackAddress || addr.isLinkLocalAddress) continue
                    val ip = addr.hostAddress ?: continue
                    val priority = when {
                        (name.startsWith("wlan") || name.startsWith("eth")) && ip.startsWith("192.168.") -> 0
                        (name.startsWith("wlan") || name.startsWith("eth")) && (ip.startsWith("10.") || ip.startsWith("172.")) -> 1
                        ip.startsWith("192.168.") -> 2
                        ip.startsWith("10.") || ip.startsWith("172.") -> 3
                        else -> 4
                    }
                    candidates += priority to ip
                }
            }
            return candidates.minByOrNull { it.first }?.second
        }
    }
}

package com.cubacupa.mytvbox

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.URLDecoder
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 局域网推送：电视开 HTTP 服务，手机同 Wi-Fi 打开网页把配置地址推上来。
 * GET  /?t=token        -> 输入页
 * POST /push?t=token    -> body=text=<urlencoded>，记下并回 JSON
 * token 不对 403，防同网段乱推。
 */
object PushServer {

    private const val PORT = 8899
    private val running = AtomicBoolean(false)
    private var server: ServerSocket? = null
    private var token: String = ""
    @Volatile
    private var pending: String? = null
    @Volatile
    var lastError: String = ""
    /** 当前推送目标：vod / live，决定网页标题与文案 */
    @Volatile
    var target: String = "vod"

    fun isRunning() = running.get()

    fun url(): String {
        val ip = localIp() ?: return ""
        return "http://$ip:$PORT/?t=$token"
    }

    private fun localIp(): String? {
        try {
            val en = NetworkInterface.getNetworkInterfaces()
            while (en.hasMoreElements()) {
                val ni = en.nextElement()
                if (!ni.isUp || ni.isLoopback || ni.name.contains("wlan0") == false && ni.name.contains("eth") == false) continue
                val addrs = ni.inetAddresses
                while (addrs.hasMoreElements()) {
                    val a = addrs.nextElement()
                    if (a is Inet4Address && !a.isLoopbackAddress) return a.hostAddress
                }
            }
        } catch (_: Throwable) {}
        return null
    }

    /** 绑定端口后立即返回；accept 循环跑在独立守护线程 */
    fun start(target: String = "vod"): Boolean {
        if (!running.compareAndSet(false, true)) return true
        this.target = target
        token = UUID.randomUUID().toString().substring(0, 8)
        pending = null
        lastError = ""
        return try {
            server = ServerSocket(PORT).apply { reuseAddress = true }
            Thread {
                while (running.get()) {
                    try {
                        val socket = server?.accept() ?: break
                        Thread { handle(socket) }.apply { isDaemon = true }.start()
                    } catch (e: Throwable) {
                        if (running.get()) lastError = e.message ?: "accept 失败"
                    }
                }
            }.apply { isDaemon = true; name = "PushServer-accept" }.start()
            true
        } catch (e: Throwable) {
            lastError = e.message ?: "启动失败"
            running.set(false)
            false
        }
    }

    fun stop() {
        running.set(false)
        try { server?.close() } catch (_: Throwable) {}
        server = null
    }

    /** 取走推送上来的地址（取一次清空） */
    fun take(): String? {
        val v = pending
        pending = null
        return v
    }

    private fun handle(socket: java.net.Socket) {
        try {
            val reader = BufferedReader(InputStreamReader(socket.getInputStream()))
            val first = reader.readLine() ?: return
            val parts = first.split(" ")
            if (parts.size < 2) return
            val pathWithQuery = parts[1]
            val qIndex = pathWithQuery.indexOf('?')
            val path = if (qIndex >= 0) pathWithQuery.substring(0, qIndex) else pathWithQuery
            val query = if (qIndex >= 0) pathWithQuery.substring(qIndex + 1) else ""
            val params = query.split("&").mapNotNull {
                val eq = it.indexOf('=')
                if (eq < 0) null else URLDecoder.decode(it.substring(0, eq), "UTF-8") to URLDecoder.decode(it.substring(eq + 1), "UTF-8")
            }.toMap()
            val out: OutputStream = socket.getOutputStream()

            if (params["t"] != token) {
                val body = "Forbidden".toByteArray()
                out.write("HTTP/1.1 403 Forbidden\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n".toByteArray())
                out.write(body); out.flush(); return
            }

            var contentLength = 0
            var line: String?
            while (reader.readLine().also { line = it }?.isNotEmpty() == true) {
                if (line!!.startsWith("Content-Length:", true)) {
                    contentLength = line!!.substringAfter(":").trim().toIntOrNull() ?: 0
                }
            }
            val bodyBuf = CharArray(contentLength)
            if (contentLength > 0) reader.read(bodyBuf, 0, contentLength)
            val bodyStr = String(bodyBuf)

            if (path == "/push" && "POST".equals(parts[0], true)) {
                val text = bodyStr.split("&").mapNotNull {
                    val eq = it.indexOf('=')
                    if (eq < 0) null else URLDecoder.decode(it.substring(0, eq), "UTF-8") to URLDecoder.decode(it.substring(eq + 1), "UTF-8")
                }.toMap()["text"].orEmpty()
                pending = text
                val resp = """{"ok":true}""".toByteArray()
                out.write("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${resp.size}\r\nConnection: close\r\n\r\n".toByteArray())
                out.write(resp)
            } else {
                val html = page().toByteArray(Charsets.UTF_8)
                out.write("HTTP/1.1 200 OK\r\nContent-Type: text/html; charset=utf-8\r\nContent-Length: ${html.size}\r\nConnection: close\r\n\r\n".toByteArray())
                out.write(html)
            }
            out.flush()
        } catch (_: Throwable) {}
        finally { try { socket.close() } catch (_: Throwable) {} }
    }

    private fun page(): String {
        val (title, hint, ph) = when (target) {
            "live" -> Triple("推送直播源到电视", "粘贴 m3u / txt 直播源直链：", "http://.../live.m3u")
            "rule" -> Triple("推送 Kazumi 规则到电视", "粘贴规则名、规则链接或整段 JSON：", "giriGiriLove")
            else -> Triple("推送配置到电视", "粘贴 TVBox 配置 JSON 的 URL：", "https://.../config.json")
        }
        return """<!doctype html><html><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1"><title>$title</title>
<style>body{font-family:system-ui;background:#f5f5f5;margin:0;padding:24px}input,button{font-size:16px;padding:10px;width:100%;box-sizing:border-box;margin:8px 0}button{background:#1677ff;color:#fff;border:0;border-radius:6px}</style></head>
<body><h2>$title</h2><p>$hint</p>
<input id="u" placeholder="$ph"><button onclick="go()">推送</button><p id="r"></p>
<script>function go(){var u=document.getElementById('u').value.trim();if(!u){alert('请输入地址');return}fetch('/push?t=$token',{method:'POST',headers:{'Content-Type':'application/x-www-form-urlencoded'},body:'text='+encodeURIComponent(u)}).then(r=>r.json()).then(j=>document.getElementById('r').textContent='已推送，电视上会自动加载')}</script></body></html>"""
    }
}

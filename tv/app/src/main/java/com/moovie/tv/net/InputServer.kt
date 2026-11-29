package com.moovie.tv.net

import android.os.Handler
import android.os.Looper
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.security.SecureRandom

/**
 * 「用手机输入」：搜索页打开期间，在局域网里开一个极小的网页服务。
 * 电视屏幕上的二维码是 http://电视的局域网地址:端口/随机令牌，手机（连着同一个 Wi-Fi）扫码打开后，
 * 在手机上打字，文字直接发给电视的搜索框。不经过影牛服务器，也不需要登录。
 *
 * 只认带令牌的请求；离开搜索页就关掉。每次打开搜索页令牌都不同。
 */
class InputServer(private val onText: (String) -> Unit) {
    private val main = Handler(Looper.getMainLooper())
    private var server: ServerSocket? = null
    private val token = ByteArray(6).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }

    /** 手机要打开的地址；电视没连局域网时为 null。 */
    var url: String? = null
        private set

    fun start(): String? {
        val ip = lanAddress() ?: return null
        val socket = try {
            ServerSocket().apply { reuseAddress = true; bind(InetSocketAddress(0)) }
        } catch (e: Exception) {
            return null
        }
        server = socket
        url = "http://$ip:${socket.localPort}/$token"
        Thread({ loop(socket) }, "input-server").apply { isDaemon = true; start() }
        return url
    }

    fun stop() {
        runCatching { server?.close() }
        server = null
    }

    private fun loop(socket: ServerSocket) {
        while (!socket.isClosed) {
            val client = try { socket.accept() } catch (e: SocketException) { return } catch (e: Exception) { continue }
            Thread({ handle(client) }, "input-client").apply { isDaemon = true; start() }
        }
    }

    private fun handle(client: Socket) {
        client.use {
            it.soTimeout = 10_000
            val input = BufferedInputStream(it.getInputStream())
            val head = readHead(input) ?: return
            val lines = head.split("\r\n")
            val parts = lines.first().split(" ")
            if (parts.size < 2) return
            val method = parts[0]
            val path = parts[1].substringBefore('?')
            val length = lines.firstOrNull { l -> l.startsWith("Content-Length:", ignoreCase = true) }
                ?.substringAfter(':')?.trim()?.toIntOrNull() ?: 0
            val out = it.getOutputStream()
            fun respond(status: String, type: String, body: ByteArray) {
                out.write("HTTP/1.1 $status\r\nContent-Type: $type\r\nContent-Length: ${body.size}\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n".toByteArray())
                out.write(body)
                out.flush()
            }
            when {
                method == "GET" && path == "/$token" -> respond("200 OK", "text/html; charset=utf-8", PAGE.toByteArray(Charsets.UTF_8))
                method == "POST" && path == "/$token/q" && length in 0..2000 -> {
                    val body = ByteArray(length)
                    var read = 0
                    while (read < length) {
                        val n = input.read(body, read, length - read)
                        if (n < 0) break
                        read += n
                    }
                    val text = String(body, 0, read, Charsets.UTF_8).take(60)
                    main.post { onText(text) }
                    respond("204 No Content", "text/plain", ByteArray(0))
                }
                else -> respond("404 Not Found", "text/plain; charset=utf-8", "这个二维码已经失效，请在电视上重新打开搜索页".toByteArray(Charsets.UTF_8))
            }
        }
    }

    /** 读到空行为止的请求头；太长或者连接断了返回 null。 */
    private fun readHead(input: BufferedInputStream): String? {
        val buffer = ByteArrayOutputStream()
        var matched = 0
        val end = byteArrayOf(13, 10, 13, 10)
        while (buffer.size() < 8192) {
            val b = input.read()
            if (b < 0) return null
            buffer.write(b)
            matched = if (b.toByte() == end[matched]) matched + 1 else if (b == 13) 1 else 0
            if (matched == 4) return buffer.toString("ISO-8859-1")
        }
        return null
    }

    companion object {
        /** 电视在局域网里的 IPv4 地址（有线、无线都算），没有返回 null。 */
        fun lanAddress(): String? = runCatching {
            NetworkInterface.getNetworkInterfaces().toList()
                .filter { it.isUp && !it.isLoopback && !it.isVirtual && !it.name.startsWith("tun") && !it.name.startsWith("ppp") }
                .flatMap { it.inetAddresses.toList() }
                .filterIsInstance<Inet4Address>()
                .firstOrNull { it.isSiteLocalAddress }?.hostAddress
        }.getOrNull()

        // 手机上的输入页：边打字边发给电视（停顿 0.4 秒发一次），按「搜索」立即发
        private const val PAGE = """<!doctype html><html lang="zh-CN"><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1"><title>给电视输入</title>
<style>
body{margin:0;background:#0a0a0c;color:#f5f5f7;font:16px/1.5 -apple-system,BlinkMacSystemFont,"PingFang SC","Microsoft YaHei",sans-serif;padding:32px 20px}
h1{font-size:22px;margin:0 0 6px}p{color:#a1a1aa;margin:0 0 20px;font-size:14px}
form{display:flex;gap:10px}
input{flex:1;min-width:0;font-size:18px;padding:12px 14px;border-radius:10px;border:1px solid #3f3f46;background:#1a1a1f;color:#f5f5f7}
button{font-size:16px;padding:0 18px;border-radius:10px;border:0;background:#f5f5f7;color:#0a0a0c;font-weight:600}
#s{margin-top:14px;font-size:14px;color:#a1a1aa}
</style></head><body>
<h1>给电视输入</h1><p>在这里打字，电视上的搜索框会同步显示。手机要和电视连着同一个 Wi-Fi。</p>
<form id="f"><input id="q" placeholder="片名、原名、别名" autocomplete="off" autofocus enterkeyhint="search"><button>搜索</button></form>
<div id="s"></div>
<script>
var q=document.getElementById('q'),s=document.getElementById('s'),t;
function send(){fetch(location.pathname+'/q',{method:'POST',body:q.value}).then(function(r){s.textContent=r.ok?'已发送到电视':'电视那边已经关掉了搜索页，请重新扫码'}).catch(function(){s.textContent='发不过去：手机和电视要连着同一个 Wi-Fi'})}
q.addEventListener('input',function(){clearTimeout(t);t=setTimeout(send,400)});
document.getElementById('f').addEventListener('submit',function(e){e.preventDefault();clearTimeout(t);send();q.blur()});
</script></body></html>"""
    }
}

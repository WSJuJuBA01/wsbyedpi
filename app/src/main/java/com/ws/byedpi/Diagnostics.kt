package com.ws.byedpi

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.ConnectException
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLException
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

class Target(
    val name: String,
    val host: String,
    val control: Boolean = false,
    /** false — сайт заблокирован по IP, TCP-обход его не откроет. */
    val bypassable: Boolean = true
)

class CheckResult(val ok: Boolean, val ms: Long, val error: String?, val bytes: Int = 0)

class TestRow(val target: Target) {
    @Volatile
    var direct: CheckResult? = null

    @Volatile
    var proxy: CheckResult? = null
}

object Diagnostics {
    private const val TIMEOUT = 7000
    private const val SOCKS_PORT = 1080
    private const val MAX_HEADER = 64 * 1024
    private const val MAX_BODY = 8 * 1024 * 1024

    // Список можно менять: имя для показа и домен для проверки
    val targets: List<Target> = listOf(
        Target("YouTube", "www.youtube.com"),
        Target("Discord", "discord.com"),
        Target("Discord Gateway", "gateway.discord.gg"),
        Target("Discord CDN", "cdn.discordapp.com"),
        Target("Instagram (IP-блок)", "www.instagram.com", bypassable = false),
        Target("Facebook", "www.facebook.com"),
        Target("X (Twitter)", "x.com"),
        Target("LinkedIn", "www.linkedin.com"),
        Target("Speedtest", "www.speedtest.net"),
        Target("SoundCloud", "soundcloud.com"),
        Target("Signal", "signal.org"),
        Target("Viber", "www.viber.com"),
        Target("Wikipedia (контроль)", "www.wikipedia.org", control = true)
    )

    /**
     * Честная проверка: полный HTTPS GET главной страницы (заголовки + тело)
     * напрямую или через SOCKS-прокси wsdpi. Успех — только если ответ
     * дочитан до конца по Content-Length/chunked/EOF, а не просто TLS handshake.
     */
    fun check(
        host: String,
        viaProxy: Boolean,
        timeoutMs: Int = TIMEOUT,
        proxyPort: Int = SOCKS_PORT
    ): CheckResult {
        val start = System.currentTimeMillis()
        var raw: Socket? = null
        var ssl: SSLSocket? = null
        return try {
            raw = if (viaProxy) {
                Socket(Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", proxyPort)))
            } else {
                Socket()
            }
            raw.soTimeout = timeoutMs
            val addr = if (viaProxy) {
                InetSocketAddress.createUnresolved(host, 443)
            } else {
                InetSocketAddress(host, 443)
            }
            raw.connect(addr, timeoutMs)
            raw.soTimeout = timeoutMs
            val factory = SSLSocketFactory.getDefault() as SSLSocketFactory
            ssl = factory.createSocket(raw, host, 443, true) as SSLSocket
            ssl.soTimeout = timeoutMs
            ssl.startHandshake()

            val request =
                "GET / HTTP/1.1\r\n" +
                    "Host: $host\r\n" +
                    "User-Agent: Mozilla/5.0 (Linux; Android 13; Mobile) " +
                    "AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0 Mobile Safari/537.36\r\n" +
                    "Accept: */*\r\n" +
                    "Accept-Encoding: identity\r\n" +
                    "Connection: close\r\n\r\n"
            val out = ssl.outputStream
            out.write(request.toByteArray(Charsets.US_ASCII))
            out.flush()

            val input = BufferedInputStream(ssl.inputStream, 16 * 1024)
            val header = readHeader(input)
            val headerText = String(header.toByteArray(), Charsets.ISO_8859_1)
            val lines = headerText.split("\r\n")
            val status = lines.firstOrNull() ?: fail("пустой ответ")
            if (!status.startsWith("HTTP/")) fail("не HTTP-ответ")
            val code = status.split(' ').getOrNull(1)?.toIntOrNull()
                ?: fail("непонятный HTTP-статус")

            var contentLength: Long? = null
            var chunked = false
            for (i in 1 until lines.size) {
                val line = lines[i]
                val colon = line.indexOf(':')
                if (colon <= 0) continue
                val name = line.substring(0, colon).trim().lowercase()
                val value = line.substring(colon + 1).trim()
                when (name) {
                    "content-length" -> contentLength = value.toLongOrNull()
                    "transfer-encoding" -> {
                        if (value.lowercase().contains("chunked")) chunked = true
                    }
                }
            }

            val bytes = when {
                code == 204 || code == 304 || code in 100..199 -> 0
                chunked -> readChunked(input)
                contentLength != null -> readFixed(input, contentLength)
                else -> readToEof(input)
            }
            CheckResult(true, System.currentTimeMillis() - start, null, bytes)
        } catch (e: Exception) {
            CheckResult(false, System.currentTimeMillis() - start, describe(e))
        } finally {
            try {
                ssl?.close()
            } catch (_: Exception) {
            }
            try {
                raw?.close()
            } catch (_: Exception) {
            }
        }
    }

    private fun fail(message: String): Nothing = throw IOException(message)

    private fun readHeader(input: BufferedInputStream): ByteArrayOutputStream {
        val out = ByteArrayOutputStream(2048)
        var matched = 0
        while (out.size() < MAX_HEADER) {
            val b = input.read()
            if (b < 0) fail("соединение закрыто до заголовков")
            out.write(b)
            matched = when {
                b == 13 && matched == 0 -> 1
                b == 10 && matched == 1 -> 2
                b == 13 && matched == 2 -> 3
                b == 10 && matched == 3 -> return out
                b == 13 -> 1
                else -> 0
            }
        }
        fail("слишком большой заголовок ответа")
    }

    private fun readFixed(input: BufferedInputStream, length: Long): Int {
        if (length < 0) fail("неверный Content-Length")
        if (length > MAX_BODY) fail("слишком большой ответ")
        val buf = ByteArray(16 * 1024)
        var left = length
        var total = 0
        while (left > 0) {
            val want = minOf(buf.size.toLong(), left).toInt()
            val n = input.read(buf, 0, want)
            if (n < 0) fail("ответ оборван")
            left -= n
            total += n
        }
        return total
    }

    private fun readToEof(input: BufferedInputStream): Int {
        val buf = ByteArray(16 * 1024)
        var total = 0
        while (true) {
            val n = input.read(buf)
            if (n < 0) return total
            total += n
            if (total > MAX_BODY) fail("слишком большой ответ")
        }
    }

    private fun readLine(input: BufferedInputStream): String? {
        val out = ByteArrayOutputStream(64)
        var any = false
        while (out.size() < 4096) {
            val b = input.read()
            if (b < 0) {
                if (!any) return null
                break
            }
            any = true
            if (b == 10) break
            if (b != 13) out.write(b)
        }
        return String(out.toByteArray(), Charsets.US_ASCII)
    }

    private fun readChunked(input: BufferedInputStream): Int {
        val buf = ByteArray(16 * 1024)
        var total = 0
        while (true) {
            val line = readLine(input) ?: fail("ответ оборван")
            val sizeText = line.substringBefore(';').trim()
            val size = sizeText.toLongOrNull(16) ?: fail("битый chunked-ответ")
            if (size == 0L) {
                while (true) {
                    val trailer = readLine(input) ?: fail("ответ оборван")
                    if (trailer.isEmpty()) return total
                }
            }
            if (size < 0 || total + size > MAX_BODY) fail("слишком большой ответ")
            var left = size
            while (left > 0) {
                val want = minOf(buf.size.toLong(), left).toInt()
                val n = input.read(buf, 0, want)
                if (n < 0) fail("ответ оборван")
                left -= n
                total += n
            }
            // Завершающий CRLF после данных чанка.
            if (input.read() < 0 || input.read() < 0) fail("ответ оборван")
        }
    }

    private fun describe(e: Exception): String {
        val msg = (e.message ?: "").lowercase()
        return when {
            e is SocketTimeoutException -> "таймаут"
            e is UnknownHostException -> "DNS не нашёл"
            msg.contains("reset") -> "сброс соединения"
            e is ConnectException || msg.contains("refused") -> "нет соединения"
            e is SSLHandshakeException -> "ошибка TLS"
            msg.contains("обрыв") || msg.contains("закрыт") -> "ответ оборван"
            msg.contains("слишком") -> "слишком большой ответ"
            msg.contains("chunked") || msg.contains("статус") ||
                msg.contains("http-") || msg.contains("content-length") -> "ошибка ответа"
            e is SSLException -> "обрыв TLS"
            e is SocketException -> "обрыв"
            e is IOException && !e.message.isNullOrBlank() -> e.message!!
            else -> e.javaClass.simpleName
        }
    }

    /** Заглушка для совместимости со старым кодом, тест теперь на отдельном экране */
    fun run(): String = "Тест перенесён на отдельный экран"
}

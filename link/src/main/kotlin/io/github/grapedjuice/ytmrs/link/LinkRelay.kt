package io.github.grapedjuice.ytmrs.link

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URI
import java.util.Locale
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

interface LinkTransport : Closeable {
    val address: LinkAddress?
    val viaRelay: Boolean
    val input: InputStream
    val output: OutputStream
    fun setReadTimeout(ms: Int)
}

internal class SocketTransport(private val socket: Socket, override val address: LinkAddress) : LinkTransport {
    override val viaRelay = false
    override val input: InputStream get() = socket.getInputStream()
    override val output: OutputStream get() = socket.getOutputStream()
    override fun setReadTimeout(ms: Int) { socket.soTimeout = ms }
    override fun close() { try { socket.close() } catch (_: IOException) { } }
}

object LinkRelay {
    fun normalizeUrl(raw: String): String? {
        val value = raw.trim()
        if (value.isEmpty() || value.any { it.isWhitespace() || it.isISOControl() }) return null
        val withScheme = when {
            value.startsWith("ws://", true) || value.startsWith("wss://", true) -> value
            value.startsWith("http://", true) -> "ws://" + value.substringAfter("://")
            value.startsWith("https://", true) -> "wss://" + value.substringAfter("://")
            "://" in value -> return null
            else -> {
                val host = value.trimEnd('/')
                if ('/' in host || '?' in host || '#' in host) return null
                "wss://$host"
            }
        }
        return try {
            val uri = URI(withScheme)
            if (uri.scheme?.lowercase(Locale.ROOT) !in setOf("ws", "wss") || uri.host.isNullOrBlank() || uri.rawUserInfo != null) return null
            withScheme.trimEnd('/')
        } catch (_: Exception) { null }
    }

    fun normalizeDesktopId(raw: String): String? {
        var value = raw.trim()
        if (value.startsWith("aeri://link/", true)) value = value.substring(12)
        else if (value.startsWith("connect:", true)) value = value.substring(8)
        value = value.filterNot { it == '-' || it.isWhitespace() }.lowercase(Locale.ROOT)
        return value.takeIf(LinkCrypto::isId)
    }

    fun formatDesktopId(id: String): String = if (id.length == 16) id.chunked(4).joinToString("-") else id
    fun connectUrl(baseUrl: String, desktopId: String): String = "${baseUrl.trimEnd('/')}/connect/${desktopId.lowercase(Locale.ROOT)}?role=phone&v=1"

    sealed interface Target {
        data class Address(val address: LinkAddress) : Target
        data class Remote(val desktopId: String) : Target
    }

    fun parseTarget(raw: String): Target? = LinkAddress.parse(raw)?.let(Target::Address) ?: normalizeDesktopId(raw)?.let(Target::Remote)
}

class RelayTransport private constructor(
    private val ws: WebSocket,
    private val incoming: LinkedBlockingQueue<ByteArray>,
    private val closed: AtomicBoolean,
) : LinkTransport {
    override val address: LinkAddress? = null
    override val viaRelay = true
    @Volatile private var readTimeoutMs = 0
    override val input: InputStream = QueueInputStream()
    override val output: OutputStream = object : OutputStream() {
        override fun write(b: Int) = write(byteArrayOf(b.toByte()))
        override fun write(b: ByteArray, off: Int, len: Int) {
            if (closed.get()) throw IOException("closed")
            var at = off
            val end = off + len
            while (at < end) {
                val next = minOf(at + 65_536, end)
                if (!ws.send(ByteString.of(*b.copyOfRange(at, next)))) throw IOException("WebSocket send failed")
                at = next
            }
        }
        override fun close() = this@RelayTransport.close()
    }

    override fun setReadTimeout(ms: Int) { readTimeoutMs = ms.coerceAtLeast(0) }

    private inner class QueueInputStream : InputStream() {
        private var current = ByteArray(0)
        private var at = 0
        private var eof = false
        override fun read(): Int {
            val one = ByteArray(1)
            return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 255
        }
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            if (eof) return -1
            while (at >= current.size) {
                if (closed.get() && incoming.isEmpty()) return -1
                current = try {
                    val timeout = readTimeoutMs
                    if (timeout > 0) incoming.poll(timeout.toLong(), TimeUnit.MILLISECONDS) ?: throw SocketTimeoutException()
                    else incoming.take()
                } catch (e: InterruptedException) { Thread.currentThread().interrupt(); throw IOException("interrupted", e) }
                at = 0
                if (current.isEmpty()) { eof = true; return -1 }
            }
            val count = minOf(len, current.size - at)
            current.copyInto(b, off, at, at + count)
            at += count
            return count
        }
    }

    override fun close() {
        if (closed.compareAndSet(false, true)) {
            incoming.offer(ByteArray(0))
            ws.close(1000, "bye")
        }
    }

    companion object {
        suspend fun connect(http: OkHttpClient, baseUrl: String, desktopId: String, connectTimeoutMs: Long = 10_000L): RelayTransport {
            val ready = CompletableDeferred<LinkFail?>()
            val queue = LinkedBlockingQueue<ByteArray>()
            val closed = AtomicBoolean()
            val client = http.newBuilder().pingInterval(0, TimeUnit.SECONDS).readTimeout(0, TimeUnit.SECONDS)
                .writeTimeout(10, TimeUnit.SECONDS).connectTimeout(connectTimeoutMs, TimeUnit.MILLISECONDS)
                .callTimeout(0, TimeUnit.SECONDS).build()
            val request = Request.Builder().url(LinkRelay.connectUrl(baseUrl, desktopId)).build()
            val listener = object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) = Unit
                override fun onMessage(webSocket: WebSocket, text: String) {
                    if (text == "pong") return
                    val type = try { Json.parseToJsonElement(text).jsonObject["t"]?.jsonPrimitive?.content } catch (_: Exception) { null }
                    when (type) {
                        "ready" -> if (!ready.isCompleted) ready.complete(null)
                        "busy" -> ready.complete(LinkFail.Busy)
                        else -> ready.complete(LinkFail.Unreachable)
                    }
                }
                override fun onMessage(webSocket: WebSocket, bytes: ByteString) { if (bytes.size > 0) queue.offer(bytes.toByteArray()) }
                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    closed.set(true)
                    if (code == 4004 || code == 4029) ready.completeExceptionally(LinkException(if (code == 4029) LinkFail.Busy else LinkFail.Unreachable))
                    queue.offer(ByteArray(0))
                }
                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    closed.set(true)
                    if (code == 4004 || code == 4029) ready.completeExceptionally(LinkException(if (code == 4029) LinkFail.Busy else LinkFail.Unreachable))
                    else if (!ready.isCompleted) ready.complete(LinkFail.Unreachable)
                    queue.offer(ByteArray(0))
                }
                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    closed.set(true)
                    ready.complete(LinkFail.Unreachable); queue.offer(ByteArray(0))
                }
            }
            val ws = client.newWebSocket(request, listener)
            try {
                val fail = withTimeout(connectTimeoutMs) { ready.await() }
                if (fail != null) throw LinkException(fail)
                return RelayTransport(ws, queue, closed)
            } catch (e: CancellationException) {
                ws.cancel(); throw e
            } catch (e: LinkException) {
                ws.cancel(); throw e
            } catch (_: Exception) {
                ws.cancel(); throw LinkException(LinkFail.Unreachable)
            }
        }
    }
}

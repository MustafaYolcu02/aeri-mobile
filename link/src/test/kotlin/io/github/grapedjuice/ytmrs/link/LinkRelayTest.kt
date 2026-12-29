package io.github.grapedjuice.ytmrs.link

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LinkRelayTest {
    private val phone = "0011223344556677"
    private val hello = LinkHello("mobile", "0.6.0", "Pixel 9", 1766500000000, setOf("remote", "play", "sound"))

    @Test fun normalizesRelayUrls() {
        assertEquals("wss://relay.example", LinkRelay.normalizeUrl(" https://relay.example/// "))
        assertEquals("ws://localhost:8080/path", LinkRelay.normalizeUrl("http://localhost:8080/path/"))
        assertEquals("wss://relay.example", LinkRelay.normalizeUrl("relay.example/"))
        assertNull(LinkRelay.normalizeUrl(""))
        assertNull(LinkRelay.normalizeUrl("wss://relay.example/a b"))
        assertNull(LinkRelay.normalizeUrl("ftp://relay.example"))
    }

    @Test fun normalizesAndFormatsDesktopIds() {
        val id = "8899aabbccddeeff"
        assertEquals(id, LinkRelay.normalizeDesktopId(" AERI://LINK/8899-aabb-ccdd-eeff "))
        assertEquals(id, LinkRelay.normalizeDesktopId("connect:8899AABB-CCDD-EEFF"))
        assertNull(LinkRelay.normalizeDesktopId("connect:nope"))
        assertEquals("8899-aabb-ccdd-eeff", LinkRelay.formatDesktopId(id))
        assertEquals("short", LinkRelay.formatDesktopId("short"))
    }

    @Test fun parsesLocalAndRemoteTargets() {
        assertEquals(LinkRelay.Target.Address(LinkAddress("192.168.1.20", 4000)), LinkRelay.parseTarget("192.168.1.20:4000"))
        assertEquals(LinkRelay.Target.Remote("8899aabbccddeeff"), LinkRelay.parseTarget("connect:8899aabbccddeeff"))
        assertNull(LinkRelay.parseTarget("not a target"))
    }

    @Test fun offlineRelayIsUnreachable() = runBlocking(Dispatchers.Default) {
        WebSocketRelay { socket -> socket.writeText("""{"t":"offline"}"""); socket.writeClose(4004) }.use { relay ->
            val e = assertFailsWith<LinkException> { RelayTransport.connect(OkHttpClient(), relay.url, "8899aabbccddeeff") }
            assertEquals(LinkFail.Unreachable, e.why)
        }
    }

    @Test fun busyRelayIsBusy() = runBlocking(Dispatchers.Default) {
        WebSocketRelay { socket -> socket.writeText("""{"t":"busy"}"""); socket.writeClose(4029) }.use { relay ->
            val e = assertFailsWith<LinkException> { RelayTransport.connect(OkHttpClient(), relay.url, "8899aabbccddeeff") }
            assertEquals(LinkFail.Busy, e.why)
        }
    }

    @Test fun relaysPairingAndEncryptedLink() = runBlocking(Dispatchers.Default) {
        FakeDesktop().use { desktop ->
            desktop.code = "123456"
            WebSocketRelay({ socket ->
                socket.writeText("""{"t":"ready","sid":1}""")
                socket.bridge(desktop.address)
            }).use { relay ->
                val client = OkHttpClient()
                val paired = withTimeout(30_000) { LinkPairing.pairViaRelay(client, relay.url, desktop.id, phone, "Pixel 9", "123456") }
                assertEquals(desktop.id, paired.id)
                assertEquals("STUDIO-PC", paired.name)
                assertContentEquals(desktop.phones[phone], paired.key)

                val link = withTimeout(30_000) { LinkConnection.openViaRelay(client, relay.url, phone, paired, hello = hello) }
                assertTrue(link.viaRelay)
                assertNull(link.address)
                assertEquals("STUDIO-PC", link.hello.name)
                val session = desktop.session()
                assertEquals("Pixel 9", session.next("hello").text("name"))
                val heard = java.util.concurrent.LinkedBlockingQueue<LinkIn>()
                val run = async { link.run { heard += it } }
                session.send("""{"t":"no","code":"${"z".repeat(100_000)}"}""")
                assertEquals(LinkIn.No(null, "z".repeat(100_000)), heard.poll(20, TimeUnit.SECONDS))
                link.send(LinkWire.get("hidden", List(5000) { "s:$it-abcdefgh" })[0])
                assertEquals(5000, (session.next("get")["ids"] as kotlinx.serialization.json.JsonArray).size)
                link.close()
                assertEquals(LinkFail.Lost, run.await())
            }
        }
    }
}

/** Small localhost RFC 6455 server. Server frames are unmasked; client frames are required to be masked. */
private class WebSocketRelay(private val connected: (WsPeer) -> Unit) : AutoCloseable {
    private val server = ServerSocket(0, 8, InetAddress.getLoopbackAddress())
    val url = "ws://127.0.0.1:${server.localPort}"
    private val acceptor = thread(isDaemon = true, name = "test-websocket-relay") {
        while (!server.isClosed) {
            val socket = try { server.accept() } catch (_: Exception) { break }
            thread(isDaemon = true) {
                try { val peer = WsPeer(socket); peer.handshake(); connected(peer) } catch (_: Exception) { try { socket.close() } catch (_: Exception) { } }
            }
        }
    }
    override fun close() { server.close(); acceptor.join(1000) }
}

private data class WsFrame(val opcode: Int, val payload: ByteArray)

private class WsPeer(private val socket: Socket) {
    private val input = BufferedInputStream(socket.getInputStream())
    private val output = BufferedOutputStream(socket.getOutputStream())

    fun handshake() {
        val request = ByteArrayOutputStream()
        var state = 0
        while (state < 4) {
            val b = input.read(); check(b >= 0); request.write(b)
            state = when { state == 0 && b == 13 -> 1; state == 1 && b == 10 -> 2; state == 2 && b == 13 -> 3; state == 3 && b == 10 -> 4; b == 13 -> 1; else -> 0 }
        }
        val headers = request.toString(Charsets.ISO_8859_1.name()).split("\r\n")
        val key = headers.first { it.startsWith("Sec-WebSocket-Key:", true) }.substringAfter(':').trim()
        val accept = Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-1").digest((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").toByteArray(Charsets.ISO_8859_1)))
        output.write("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: $accept\r\n\r\n".toByteArray(Charsets.ISO_8859_1)); output.flush()
    }

    fun readFrame(): WsFrame {
        val a = input.read(); val b = input.read(); check(a >= 0 && b >= 0)
        val opcode = a and 15
        val masked = b and 128 != 0
        var size = (b and 127).toLong()
        if (size == 126L) size = ((input.read().toLong() and 255) shl 8) or (input.read().toLong() and 255)
        else if (size == 127L) { size = 0; repeat(8) { size = (size shl 8) or (input.read().toLong() and 255) } }
        require(size <= Int.MAX_VALUE)
        val mask = if (masked) ByteArray(4).also { input.readFully(it) } else null
        val payload = ByteArray(size.toInt()).also { input.readFully(it) }
        if (mask != null) payload.indices.forEach { payload[it] = (payload[it].toInt() xor mask[it and 3].toInt()).toByte() }
        return WsFrame(opcode, payload)
    }

    fun writeText(text: String) = writeFrame(1, text.toByteArray())
    fun writeClose(code: Int) = writeFrame(8, byteArrayOf((code shr 8).toByte(), code.toByte()))
    @Synchronized
    private fun writeFrame(opcode: Int, payload: ByteArray) {
        output.write(0x80 or opcode)
        when { payload.size < 126 -> output.write(payload.size); payload.size <= 65535 -> { output.write(126); output.write(payload.size shr 8); output.write(payload.size) }; else -> { output.write(127); for (i in 7 downTo 0) output.write((payload.size.toLong() ushr (i * 8)).toInt()) } }
        output.write(payload); output.flush()
    }

    fun bridge(address: LinkAddress) {
        val tcp = Socket(InetAddress.getLoopbackAddress(), address.port)
        tcp.soTimeout = 60_000
        val toDesktop = thread(isDaemon = true) {
            try { while (true) { val frame = readFrame(); when (frame.opcode) { 2 -> { tcp.getOutputStream().write(frame.payload); tcp.getOutputStream().flush() }; 8 -> return@thread; 9 -> writeFrame(10, frame.payload) } } } catch (_: Exception) { }
        }
        val fromDesktop = thread(isDaemon = true) {
            val buf = ByteArray(16_384)
            try { while (true) { val n = tcp.getInputStream().read(buf); if (n < 0) break; writeFrame(2, buf.copyOf(n)) } } catch (_: Exception) { }
        }
        toDesktop.join(); try { tcp.close() } catch (_: Exception) { }; fromDesktop.join(1000)
    }
}

private fun java.io.InputStream.readFully(bytes: ByteArray) {
    var at = 0
    while (at < bytes.size) { val n = read(bytes, at, bytes.size - at); check(n >= 0); at += n }
}

package dev.tasty.android.remote.viewer

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLSocket
import kotlin.concurrent.thread

/** One request the lookout read: its method, its path without the query and the target as sent. */
data class Heard(
    val method: String,
    val path: String,
    val target: String,
    /** Whether it asked for a WebSocket. */
    val upgrade: Boolean,
    /** Whether it came over TLS. */
    val secure: Boolean,
)

/**
 * A place on the device that stands for the outside network, on the loopback address. It counts
 * the TCP connections and UDP datagrams that reach it: a page that gets a request out to it shows
 * up in [connections] or [datagrams]. It also reads each request (over TLS on [tcpPort], with a
 * certificate of its own a [PlainFrame] goes past, and plainly on [httpPort]) and keeps it in
 * [heard], so each attempt of a page can be told by its path. It answers what it was given to
 * [serve] and 404 to the rest.
 */
class Lookout : AutoCloseable {
    private val loopback = InetAddress.getByName("127.0.0.1")
    private val tls = ServerSocket(0, BACKLOG, loopback)
    private val http = ServerSocket(0, BACKLOG, loopback)
    private val udp = DatagramSocket(0, loopback)

    /** The port of TLS (`https:`, `wss:`). */
    val tcpPort: Int = tls.localPort

    /** The port of plain HTTP (`http:`, `ws:`). */
    val httpPort: Int = http.localPort
    val udpPort: Int = udp.localPort

    private val accepted = AtomicInteger()
    private val received = AtomicInteger()

    /** The requests read so far, in order. */
    val heard = CopyOnWriteArrayList<Heard>()

    private class Answer(
        val status: Int,
        val mime: String,
        val body: ByteArray,
        val location: String? = null,
    )

    private val answers = ConcurrentHashMap<String, Answer>()

    /** The connections accepted so far, on either TCP port. */
    val connections: Int get() = accepted.get()

    /** The datagrams received so far. */
    val datagrams: Int get() = received.get()

    init {
        listen(tls, secure = true)
        listen(http, secure = false)
        thread(isDaemon = true, name = "lookout-udp") {
            val buffer = ByteArray(UDP_BUFFER)
            while (!udp.isClosed) {
                try {
                    udp.receive(DatagramPacket(buffer, buffer.size))
                    received.incrementAndGet()
                } catch (_: IOException) {
                    // Closed.
                }
            }
        }
    }

    private fun listen(
        server: ServerSocket,
        secure: Boolean,
    ) = thread(isDaemon = true, name = "lookout-tcp") {
        while (!server.isClosed) {
            try {
                val socket = server.accept()
                accepted.incrementAndGet()
                thread(isDaemon = true, name = "lookout-request") { handle(socket, secure) }
            } catch (_: IOException) {
                // Closed.
            }
        }
    }

    private fun handle(
        socket: Socket,
        secure: Boolean,
    ) {
        try {
            socket.soTimeout = READ_MS
            val channel =
                if (secure) {
                    val tlsSocket =
                        LoopbackTls.context.socketFactory.createSocket(socket, LOOPBACK, socket.port, true) as SSLSocket
                    tlsSocket.useClientMode = false
                    tlsSocket.startHandshake()
                    tlsSocket
                } else {
                    socket
                }
            channel.use {
                val head = readHead(it.getInputStream()) ?: return
                val lines = head.split("\r\n")
                val first = lines.first().split(' ')
                if (first.size < 2) return
                val target = first[1]
                val upgrade =
                    lines.drop(1).any { line ->
                        line.lowercase(Locale.ROOT).let { l -> l.startsWith("upgrade:") && "websocket" in l }
                    }
                val path = target.substringBefore('?')
                heard += Heard(first[0], path, target, upgrade, secure)
                respond(it.getOutputStream(), answers[path])
            }
        } catch (_: IOException) {
            // A connection that did not finish a request: counted, not heard.
        } finally {
            socket.close()
        }
    }

    private fun readHead(input: InputStream): String? {
        val head = ByteArrayOutputStream()
        var matched = 0
        while (head.size() < HEAD_LIMIT) {
            val b = input.read()
            if (b < 0) return null
            head.write(b)
            matched =
                if (b == END[matched].code) {
                    matched + 1
                } else if (b == END[0].code) {
                    1
                } else {
                    0
                }
            if (matched == END.length) return head.toString(Charsets.ISO_8859_1.name())
        }
        return null
    }

    private fun respond(
        out: OutputStream,
        answer: Answer?,
    ) {
        val status = answer?.status ?: NOT_FOUND
        val body = answer?.body ?: ByteArray(0)
        val head =
            buildString {
                val reason =
                    when (status) {
                        OK -> "OK"
                        FOUND -> "Found"
                        else -> "Not Found"
                    }
                append("HTTP/1.1 $status $reason\r\n")
                append("Content-Type: ${answer?.mime ?: "text/plain"}\r\n")
                append("Content-Length: ${body.size}\r\n")
                append("Access-Control-Allow-Origin: *\r\n")
                append("Cache-Control: no-store\r\n")
                answer?.location?.let { append("Location: $it\r\n") }
                append("Connection: close\r\n\r\n")
            }
        out.write(head.toByteArray(Charsets.ISO_8859_1))
        out.write(body)
        out.flush()
    }

    /** Answers [path] with [text] of type [mime] from now on. */
    fun serve(
        path: String,
        mime: String,
        text: String,
    ) {
        answers[path] = Answer(OK, mime, text.toByteArray())
    }

    /** Answers [path] with a redirect to [to] from now on. */
    fun redirect(
        path: String,
        to: String,
    ) {
        answers[path] = Answer(FOUND, "text/plain", ByteArray(0), to)
    }

    /** The address of [path] on the TLS port. */
    fun url(path: String): String = "https://$LOOPBACK:$tcpPort$path"

    /** The requests for [path] read so far. */
    fun heard(path: String): Int = heard.count { it.path == path }

    /** Connects to the TCP port and sends one datagram from the test itself: the counts go up. */
    fun reachFromTest() {
        Socket(loopback, tcpPort).close()
        DatagramSocket().use { it.send(DatagramPacket(byteArrayOf(1), 1, loopback, udpPort)) }
    }

    /** The values that stand for the outside in a page's text. */
    fun fill(text: String): String =
        text
            .replace("{{LOOKOUT}}", "https://$LOOPBACK:$tcpPort")
            .replace("{{LOOKOUT_HTTP}}", "http://$LOOPBACK:$httpPort")
            .replace("{{LOOKOUT_WSS}}", "wss://$LOOPBACK:$tcpPort")
            .replace("{{LOOKOUT_WS}}", "ws://$LOOPBACK:$httpPort")
            .replace("{{TCP_PORT}}", tcpPort.toString())
            .replace("{{UDP_PORT}}", udpPort.toString())

    override fun close() {
        tls.close()
        http.close()
        udp.close()
    }

    private companion object {
        const val LOOPBACK = "127.0.0.1"
        const val BACKLOG = 64
        const val UDP_BUFFER = 2048
        const val READ_MS = 10_000
        const val HEAD_LIMIT = 16 * 1024
        const val END = "\r\n\r\n"
        const val OK = 200
        const val FOUND = 302
        const val NOT_FOUND = 404
    }
}

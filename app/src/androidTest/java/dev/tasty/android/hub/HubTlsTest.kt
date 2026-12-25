package dev.tasty.android.hub

import android.content.Context
import android.net.http.X509TrustManagerExtensions
import android.util.Base64
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.tasty.android.core.hubTlsReady
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import uniffi.tasty_account.HubClient
import uniffi.tasty_account.LoginCallback
import uniffi.tasty_account.TokenFailure
import uniffi.tasty_account.TransientKind
import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.security.KeyFactory
import java.security.KeyStore
import java.security.cert.Certificate
import java.security.cert.CertificateFactory
import java.security.spec.PKCS8EncodedKeySpec
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLException
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager
import kotlin.concurrent.thread

/**
 * The TLS of the Hub client on a device: its own library, the check of the server's certificate by
 * Android, and the first message it sends. The servers are on the loopback address, with
 * certificates for `localhost`. [trustingTheTestAuthority] makes the check trust the authority of
 * one of them, whose key was deleted; the app itself never does.
 *
 * The tests whose names begin with `alone` need a process in which nothing has opened the library.
 * A run of one of them names `freshProcess=true`, and the test then fails instead of being skipped
 * when the library is open:
 *
 * `am instrument -w -e freshProcess true -e class dev.tasty.android.hub.HubTlsTest#<test> <runner>`
 */
@RunWith(AndroidJUnit4::class)
class HubTlsTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app: Context = instrumentation.targetContext

    @Test
    fun aServerWithATrustedCertificateIsHeard() {
        assertTrue(HubTls.init(app))
        TlsServer("trusted").use { server ->
            val failure =
                trustingTheTestAuthority {
                    assertThrows(TokenFailure.Transient::class.java) { exchange(server.port) }
                }
            assertNull(server.end())
            // The answer of the server, so the whole connection worked.
            assertEquals(TransientKind.SERVER, failure.failure.kind)
            assertEquals(STATUS.toUShort(), failure.failure.status)
        }
    }

    @Test
    fun aServerWithACertificateOfAnUnknownAuthorityIsRefused() {
        assertTrue(HubTls.init(app))
        TlsServer("untrusted").use { server -> trustingTheTestAuthority { assertRefused(server) } }
    }

    @Test
    fun theAppDoesNotTrustTheTestAuthority() {
        assertTrue(HubTls.init(app))
        TlsServer("trusted").use(::assertRefused)
    }

    /** The client itself ends the handshake with [server], over its certificate. */
    private fun assertRefused(server: TlsServer) {
        val failure = assertThrows(TokenFailure.Transient::class.java) { exchange(server.port) }
        assertEquals(TransientKind.NOT_CONNECTED, failure.failure.kind)
        val end = server.end()
        assertNotNull(end)
        assertTrue("$end", end.toString().contains("ALERT", ignoreCase = true))
    }

    @Test
    fun initCanBeCalledAgain() {
        assertTrue(HubTls.init(app))
        assertTrue(HubTls.init(app))
        assertTrue(hubTlsReady())
    }

    @Test
    fun theFirstKeyShareIsThePostQuantumOne() {
        ServerSocket(0, 1, LOOPBACK).use { listener ->
            val groups = CompletableFuture<List<Int>>()
            thread(name = "hello") {
                try {
                    listener.accept().use { groups.complete(keyShareGroups(it)) }
                } catch (e: IOException) {
                    groups.completeExceptionally(e)
                }
            }
            assertThrows(TokenFailure::class.java) { exchange(listener.localPort) }
            assertEquals(listOf(X25519_MLKEM768, X25519), groups.get(WAIT_S, TimeUnit.SECONDS))
        }
    }

    @Test
    fun aloneTheBindingsOpenTheLibraryFirst() {
        needsFreshProcess()
        // Through JNA, before anything has asked for System.loadLibrary.
        assertFalse(hubTlsReady())
        assertTrue(HubTls.init(app))
        assertTrue(hubTlsReady())
    }

    @Test
    fun aloneTheSystemOpensTheLibraryFirst() {
        needsFreshProcess()
        System.loadLibrary("tasty_mobile_core")
        assertTrue(libraryOpen())
        assertTrue(HubTls.init(app))
        assertTrue(hubTlsReady())
    }

    @Test
    fun aloneARequestWithoutInitFails() {
        needsFreshProcess()
        TlsServer("trusted").use { server ->
            assertThrows(Exception::class.java) { exchange(server.port) }
            assertNotNull("the server finished the handshake", server.end())
        }
        assertFalse(hubTlsReady())
    }

    private fun needsFreshProcess() {
        val why = "the library is open in this process already"
        if (InstrumentationRegistry.getArguments().getString("freshProcess") == "true") {
            assertFalse(why, libraryOpen())
        } else {
            assumeTrue(why, !libraryOpen())
        }
    }

    /** Whether code of the app's native libraries is mapped: unpacked, or inside its APK. */
    private fun libraryOpen(): Boolean {
        val places = listOf(app.applicationInfo.sourceDir, app.applicationInfo.nativeLibraryDir)
        return File("/proc/self/maps").readLines().any { line ->
            val permissions = line.split(' ').getOrElse(1) { "" }
            'x' in permissions && places.any { it in line }
        }
    }

    /** Sends the code of a login to `https://localhost:[port]`: the one request that needs no sign-in. */
    private fun exchange(port: Int) {
        HubClient("https://localhost:$port").use { client ->
            client.startLogin().use { login ->
                val state = login.authorizeUrl().substringAfter("state=").substringBefore('&')
                val callback =
                    login.checkCallback("io.github.tasty-terminal.tasty:/hub-auth?code=code&state=$state")
                (callback as LoginCallback.Approved).grant.use { client.exchangeCode(it, null).close() }
            }
        }
    }

    /** One connection of a TLS server with the certificate [name], which answers [STATUS] to a request. */
    private inner class TlsServer(
        name: String,
    ) : AutoCloseable {
        private val listener = ServerSocket(0, 1, LOOPBACK)
        private val context = context(name)
        private val end = CompletableFuture<Exception?>()

        val port: Int = listener.localPort

        init {
            thread(name = "tls-server") {
                try {
                    listener.accept().use(::answer)
                    end.complete(null)
                } catch (e: IOException) {
                    end.complete(e)
                }
            }
        }

        /** How the connection ended: null when a request was answered. */
        fun end(): Exception? = end.get(WAIT_S, TimeUnit.SECONDS)

        override fun close() = listener.close()

        private fun answer(socket: Socket) {
            socket.soTimeout = TimeUnit.SECONDS.toMillis(WAIT_S).toInt()
            val tls = context.socketFactory.createSocket(socket, "localhost", socket.port, true) as SSLSocket
            tls.useClientMode = false
            tls.startHandshake()
            val head = tls.inputStream.bufferedReader().readLine()
            if (head?.startsWith("POST ") != true) throw SSLException("no request: ${head?.length}")
            val response = "HTTP/1.1 $STATUS Test\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
            tls.outputStream.write(response.toByteArray())
            tls.outputStream.flush()
            tls.close()
        }
    }

    /**
     * Runs [block] while the check trusts the authority of the certificate `trusted`, and no other.
     * The library makes its trust manager from the certificate store of the system and never reads
     * the network security configuration of the app, so the test puts another in its place. The
     * rest of the check is the library's own.
     */
    private fun <T> trustingTheTestAuthority(block: () -> T): T {
        val store = KeyStore.getInstance(KeyStore.getDefaultType()).apply { load(null) }
        store.setCertificateEntry("authority", certificate("authority"))
        val factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
        factory.init(store)
        val manager = X509TrustManagerExtensions(factory.trustManagers.filterIsInstance<X509TrustManager>().single())

        val verifier = Class.forName("org.rustls.platformverifier.CertificateVerifier")
        val lazy = verifier.getDeclaredField("systemTrustManager").apply { isAccessible = true }.get(null)
        val value = checkNotNull(lazy).javaClass.getDeclaredField("_value").apply { isAccessible = true }
        val before = value.get(lazy)
        value.set(lazy, manager)
        try {
            return block()
        } finally {
            value.set(lazy, before)
        }
    }

    private fun certificate(name: String): Certificate =
        CertificateFactory.getInstance("X.509").generateCertificate(ByteArrayInputStream(asset("$name.pem")))

    private fun context(name: String): SSLContext {
        val pem = String(asset("localhost-key.pem"), Charsets.US_ASCII)
        val der = Base64.decode(pem.lines().filterNot { it.startsWith("-----") }.joinToString(""), Base64.DEFAULT)
        val key = KeyFactory.getInstance("EC").generatePrivate(PKCS8EncodedKeySpec(der))
        val store = KeyStore.getInstance(KeyStore.getDefaultType()).apply { load(null) }
        store.setKeyEntry("localhost", key, CharArray(0), arrayOf(certificate(name)))
        val keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
        keys.init(store, CharArray(0))
        return SSLContext.getInstance("TLS").apply { init(keys.keyManagers, null, null) }
    }

    private fun asset(name: String): ByteArray =
        instrumentation.context.assets
            .open("hub-tls/$name")
            .use { it.readBytes() }

    /** The groups of the key shares in the ClientHello that arrives on [socket], in their order. */
    private fun keyShareGroups(socket: Socket): List<Int> {
        socket.soTimeout = TimeUnit.SECONDS.toMillis(WAIT_S).toInt()
        val input = DataInputStream(socket.getInputStream())
        var hello = ByteArray(0)
        // The message may take more than one record.
        while (hello.size < 4 || hello.size < 4 + (ByteBuffer.wrap(hello).int and 0xFFFFFF)) {
            assertEquals("a handshake record", 22, input.readUnsignedByte())
            input.readUnsignedShort()
            hello += ByteArray(input.readUnsignedShort()).also(input::readFully)
        }
        val message = ByteBuffer.wrap(hello)
        assertEquals("a ClientHello", 1, message.int ushr 24)
        message.skip(2 + 32) // version, random
        message.skip(message.get().toInt() and 0xFF) // session ID
        message.skip(message.short.toInt() and 0xFFFF) // cipher suites
        message.skip(message.get().toInt() and 0xFF) // compression methods
        message.short // the length of the extensions, which are the rest
        while (message.hasRemaining()) {
            val kind = message.short.toInt() and 0xFFFF
            val length = message.short.toInt() and 0xFFFF
            if (kind != KEY_SHARE) {
                message.skip(length)
                continue
            }
            val end = message.position() + length
            message.short // the length of the list
            return buildList {
                while (message.position() < end) {
                    add(message.short.toInt() and 0xFFFF)
                    message.skip(message.short.toInt() and 0xFFFF)
                }
            }
        }
        throw IOException("no key_share extension")
    }

    private fun ByteBuffer.skip(count: Int) {
        position(position() + count)
    }

    private companion object {
        const val WAIT_S = 20L

        /** An answer the client can only have from the server. */
        const val STATUS = 503

        const val KEY_SHARE = 0x0033
        const val X25519_MLKEM768 = 0x11EC
        const val X25519 = 0x001D
        val LOOPBACK: InetAddress = InetAddress.getByName("127.0.0.1")
    }
}

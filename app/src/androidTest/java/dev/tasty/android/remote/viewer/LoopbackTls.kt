package dev.tasty.android.remote.viewer

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.SecureRandom
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext

/**
 * The TLS side of the [Lookout]: a key made when the tests start and a certificate for the
 * loopback address signed by itself, so that a WebView told to go past its error talks to the
 * lookout and its requests can be read. Nothing of it is kept on the disk.
 */
object LoopbackTls {
    val context: SSLContext by lazy { make() }

    private val PASSWORD = "lookout".toCharArray()
    private const val KEY_BITS = 2048
    private const val DAY_MS = 24L * 60 * 60 * 1000
    private const val DAYS = 30

    private fun make(): SSLContext {
        val keys = KeyPairGenerator.getInstance("RSA").apply { initialize(KEY_BITS) }.generateKeyPair()
        val store = KeyStore.getInstance(KeyStore.getDefaultType())
        store.load(null)
        store.setKeyEntry("lookout", keys.private, PASSWORD, arrayOf(certificate(keys)))
        val managers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
        managers.init(store, PASSWORD)
        return SSLContext.getInstance("TLS").apply { init(managers.keyManagers, null, null) }
    }

    /** An X.509 v3 certificate for 127.0.0.1, written out in DER by hand. */
    private fun certificate(keys: KeyPair): X509Certificate {
        val algorithm = sequence(der(OID, SHA256_WITH_RSA), byteArrayOf(NULL, 0))
        val name = sequence(der(SET, sequence(der(OID, COMMON_NAME), der(UTF8, "127.0.0.1".toByteArray()))))
        val now = System.currentTimeMillis()
        val validity = sequence(time(now - DAY_MS), time(now + DAYS * DAY_MS))
        val serial = ByteArray(SERIAL_BYTES).also { SecureRandom().nextBytes(it) }
        serial[0] = (serial[0].toInt() and 0x7F or 0x01).toByte()
        val loopback = der(IP_ADDRESS, byteArrayOf(127, 0, 0, 1))
        val alternativeName = sequence(der(OID, SUBJECT_ALT_NAME), der(OCTETS, sequence(loopback)))
        val tbs =
            sequence(
                der(VERSION, der(INTEGER, byteArrayOf(2))),
                der(INTEGER, serial),
                algorithm,
                name,
                validity,
                name,
                keys.public.encoded,
                der(EXTENSIONS, sequence(alternativeName)),
            )
        val signature =
            Signature.getInstance("SHA256withRSA").run {
                initSign(keys.private)
                update(tbs)
                sign()
            }
        val encoded = sequence(tbs, algorithm, der(BITS, byteArrayOf(0) + signature))
        return CertificateFactory
            .getInstance(
                "X.509",
            ).generateCertificate(ByteArrayInputStream(encoded)) as X509Certificate
    }

    private fun time(ms: Long): ByteArray {
        val format = SimpleDateFormat("yyMMddHHmmss'Z'", Locale.ROOT)
        format.timeZone = TimeZone.getTimeZone("UTC")
        return der(UTC_TIME, format.format(Date(ms)).toByteArray())
    }

    private fun sequence(vararg parts: ByteArray): ByteArray =
        der(
            SEQUENCE,
            parts.fold(ByteArray(0)) { all, part ->
                all +
                    part
            },
        )

    private fun der(
        tag: Int,
        content: ByteArray,
    ): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(tag)
        val size = content.size
        when {
            size < SHORT_LENGTH -> {
                out.write(size)
            }

            size < ONE_BYTE -> {
                out.write(LONG_LENGTH_1)
                out.write(size)
            }

            else -> {
                out.write(LONG_LENGTH_2)
                out.write(size shr BYTE_BITS)
                out.write(size and BYTE_MASK)
            }
        }
        out.write(content)
        return out.toByteArray()
    }

    private const val INTEGER = 0x02
    private const val BITS = 0x03
    private const val OCTETS = 0x04
    private const val NULL: Byte = 0x05
    private const val OID = 0x06
    private const val UTF8 = 0x0C
    private const val UTC_TIME = 0x17
    private const val SEQUENCE = 0x30
    private const val SET = 0x31
    private const val VERSION = 0xA0
    private const val EXTENSIONS = 0xA3
    private const val IP_ADDRESS = 0x87
    private const val SERIAL_BYTES = 8
    private const val SHORT_LENGTH = 0x80
    private const val ONE_BYTE = 0x100
    private const val LONG_LENGTH_1 = 0x81
    private const val LONG_LENGTH_2 = 0x82
    private const val BYTE_BITS = 8
    private const val BYTE_MASK = 0xFF

    /** 1.2.840.113549.1.1.11 */
    private val SHA256_WITH_RSA =
        byteArrayOf(0x2A, 0x86.toByte(), 0x48, 0x86.toByte(), 0xF7.toByte(), 0x0D, 0x01, 0x01, 0x0B)

    /** 2.5.4.3 */
    private val COMMON_NAME = byteArrayOf(0x55, 0x04, 0x03)

    /** 2.5.29.17 */
    private val SUBJECT_ALT_NAME = byteArrayOf(0x55, 0x1D, 0x11)
}

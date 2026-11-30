package dev.tasty.android.net

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import kotlin.random.Random

/** The UTF-8 check of [SshKeys.checkImportable], which reads the bytes in place. */
class SshKeysUtf8Test {
    private fun bytes(vararg values: Int): ByteArray = ByteArray(values.size) { values[it].toByte() }

    /** What the JDK's strict decoder says, as the reference. */
    private fun jdkSaysUtf8(input: ByteArray): Boolean =
        try {
            Charsets.UTF_8
                .newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(input))
            true
        } catch (e: CharacterCodingException) {
            false
        }

    private fun randomByte(random: Random): Byte {
        val value = if (random.nextInt(4) == 0) random.nextInt(0x80) else random.nextInt(0x80, 0x100)
        return value.toByte()
    }

    @Test
    fun wellFormedTextIsUtf8() {
        val cases =
            listOf(
                "-----BEGIN OPENSSH PRIVATE KEY-----\n".toByteArray(),
                "공백 있는 설명 ü €".toByteArray(),
                bytes(0xf0, 0x9f, 0x94, 0x91),
                bytes(0xf4, 0x8f, 0xbf, 0xbf),
                bytes(0xed, 0x9f, 0xbf),
                bytes(0xee, 0x80, 0x80),
                ByteArray(0),
            )
        for (case in cases) assertTrue(case.contentToString(), SshKeys.isUtf8(case))
    }

    @Test
    fun malformedBytesAreNot() {
        val cases =
            listOf(
                bytes(0x80),
                bytes(0xc0, 0x80),
                bytes(0xc1, 0xbf),
                bytes(0xe0, 0x80, 0x80),
                bytes(0xed, 0xa0, 0x80),
                bytes(0xf0, 0x80, 0x80, 0x80),
                bytes(0xf4, 0x90, 0x80, 0x80),
                bytes(0xf5, 0x80, 0x80, 0x80),
                bytes(0xff),
                bytes(0xe2, 0x82),
                bytes(0xc3),
                "abc".toByteArray() + bytes(0xe2, 0x28, 0xa1),
            )
        for (case in cases) assertFalse(case.contentToString(), SshKeys.isUtf8(case))
    }

    @Test
    fun theCheckAgreesWithTheJdkDecoder() {
        val random = Random(20261130)
        var utf8 = 0
        repeat(20_000) {
            // Short arrays biased to high bytes, so most of them hit an edge of the rules.
            val input = ByteArray(random.nextInt(1, 6)) { randomByte(random) }
            val expected = jdkSaysUtf8(input)
            if (expected) utf8++
            assertEquals(input.contentToString(), expected, SshKeys.isUtf8(input))
        }
        // The control: both outcomes came up.
        assertTrue("utf8=$utf8", utf8 in 1 until 20_000)
    }
}

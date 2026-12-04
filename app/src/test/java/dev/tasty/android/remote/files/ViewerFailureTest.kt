package dev.tasty.android.remote.files

import dev.tasty.android.core.ImageDecodeException
import dev.tasty.android.core.ImageExcess
import org.junit.Assert.assertEquals
import org.junit.Test
import uniffi.tasty_net.SftpFailure
import uniffi.tasty_net.SshFailure
import java.time.Duration

/**
 * The session state of each SFTP failure variant, against a table with one row per variant. The
 * table is checked to name every variant the type has, so a variant added later fails here until
 * its row is written.
 */
class ViewerFailureTest {
    private val sftpCases: List<Pair<SftpFailure, SftpSessionState>> =
        listOf(
            SftpFailure.PermissionDenied() to SftpSessionState.Open,
            SftpFailure.NotFound() to SftpSessionState.Open,
            SftpFailure.SubsystemUnavailable() to SftpSessionState.NotOpened,
            SftpFailure.EndedBeforeSftp(null, "tail") to SftpSessionState.NotOpened,
            SftpFailure.SessionLost() to SftpSessionState.Lost,
            SftpFailure.Timeout() to SftpSessionState.Open,
            SftpFailure.ChannelTimeout(Duration.ofSeconds(30)) to SftpSessionState.Lost,
            SftpFailure.Cancelled() to SftpSessionState.NotOpened,
            SftpFailure.Ssh(SshFailure.UserRequired("box")) to SftpSessionState.NotOpened,
            SftpFailure.Other(null, "other") to SftpSessionState.MaybeLost,
            SftpFailure.UnknownSshTarget("box") to SftpSessionState.NotOpened,
            SftpFailure.NoSshSetup() to SftpSessionState.NotOpened,
            SftpFailure.AlreadyClosed() to SftpSessionState.Lost,
        )

    private fun variants(type: Class<*>): Set<String> =
        type.declaredClasses
            .filter { it != type && type.isAssignableFrom(it) }
            .map { it.simpleName }
            .toSet()

    @Test
    fun everyVariantIsPlaced() {
        val names = sftpCases.map { it.first.javaClass.simpleName }
        assertEquals(names.size, names.toSet().size)
        assertEquals(variants(SftpFailure::class.java), names.toSet())
        assertEquals(13, names.size)
    }

    @Test
    fun eachVariantGivesTheStateOfTheTable() {
        for ((failure, expected) in sftpCases) {
            assertEquals(failure.javaClass.simpleName, expected, sftpSessionState(failure))
            assertEquals(ViewerFailure.File(failure, expected), viewerFailure(failure))
        }
    }

    @Test
    fun aServerCodeKeepsTheSessionOpen() {
        assertEquals(SftpSessionState.Open, sftpSessionState(SftpFailure.Other(4u, "failure")))
        assertEquals(SftpSessionState.MaybeLost, sftpSessionState(SftpFailure.Other(null, "")))
    }

    @Test
    fun theSizeCheckBeforeReceivingIsPlaced() {
        val limit = SizeLimit.IMAGE
        val cases: List<Triple<SizeVerdict, Boolean, ViewerFailure?>> =
            listOf(
                Triple(SizeVerdict.Open(10u), false, null),
                Triple(SizeVerdict.Unknown, false, null),
                Triple(SizeVerdict.TooLarge(60u), true, ViewerFailure.TooLarge(60u, limit)),
                Triple(SizeVerdict.Confirm(20u), true, null),
                Triple(SizeVerdict.Confirm(20u), false, ViewerFailure.ConfirmDeclined(20u, limit)),
            )
        val names = cases.map { it.first.javaClass.simpleName }.toSet()
        assertEquals(variants(SizeVerdict::class.java), names)
        for ((verdict, confirmed, expected) in cases) {
            assertEquals("$verdict $confirmed", expected, viewerFailure(verdict, limit, confirmed))
        }
        // A declined confirmation is its own value, not the hard limit's.
        val size: ULong = 20uL * 1024uL * 1024uL
        val declined = viewerFailure(limit.before(size), limit, confirmed = false)
        assertEquals(ViewerFailure.ConfirmDeclined(size, limit), declined)
    }

    @Test
    fun aDecodeLimitCarriesTheSizeTheDecoderRead() {
        assertEquals(
            ViewerFailure.DecodeTooLarge(6400, 6400, DecodeExcess.Pixels, DecodeLimit.IMAGE),
            viewerFailure(DecodeVerdict.TooLarge(DecodeExcess.Pixels), 6400, 6400, DecodeLimit.IMAGE),
        )
    }

    @Test
    fun theAppDecoderFailuresArePlaced() {
        val cases =
            listOf(
                ImageDecodeException.TooLarge(8193u, 8u, ImageExcess.SIDE) to
                    ViewerFailure.DecodeTooLarge(8193, 8, DecodeExcess.Side, DecodeLimit.IMAGE),
                ImageDecodeException.Unreadable() to ViewerFailure.DecodeFailed(FileFormat.Tiff),
            )
        val names = cases.map { it.first.javaClass.simpleName }.toSet()
        assertEquals(variants(ImageDecodeException::class.java), names)
        for ((failure, expected) in cases) {
            assertEquals(expected, viewerFailure(failure, FileFormat.Tiff, DecodeLimit.IMAGE))
        }
    }

    @Test
    fun eachExcessOfTheAppDecoderHasItsKotlinValue() {
        val table =
            mapOf(
                ImageExcess.SIDE to DecodeExcess.Side,
                ImageExcess.PIXELS to DecodeExcess.Pixels,
                ImageExcess.MEMORY to DecodeExcess.Memory,
            )
        assertEquals(ImageExcess.entries.toSet(), table.keys)
        for ((excess, expected) in table) assertEquals(expected, decodeExcess(excess))
        // The decoder ran out of memory before it read a size.
        assertEquals(
            ViewerFailure.DecodeTooLarge(0, 0, DecodeExcess.Memory, DecodeLimit.IMAGE),
            viewerFailure(
                ImageDecodeException.TooLarge(0u, 0u, ImageExcess.MEMORY),
                FileFormat.Tiff,
                DecodeLimit.IMAGE,
            ),
        )
    }
}

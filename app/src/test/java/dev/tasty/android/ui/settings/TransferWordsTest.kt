package dev.tasty.android.ui.settings

import org.junit.Assert.assertEquals
import org.junit.Test
import uniffi.tasty_account.Platform
import uniffi.tasty_account.SectionProvenance
import java.time.ZoneId

class TransferWordsTest {
    private val mib = 1024L * 1024

    @Test
    fun aWholeSizeHasNoDecimal() {
        assertEquals("4 MiB", shortSize(4 * mib))
        assertEquals("256 KiB", shortSize(256 * 1024))
        assertEquals("1.5 MiB", shortSize(mib * 3 / 2))
    }

    @Test
    fun aSizeOverTheLimitNeverReadsAsTheLimit() {
        assertEquals("4.1 MiB", sizeOver(4 * mib + 1))
        assertEquals("4.6 MiB", sizeOver(mib * 46 / 10))
        assertEquals("4.7 MiB", sizeOver(mib * 46 / 10 + 10))
        assertEquals("5 MiB", sizeOver(5 * mib))
    }

    private fun origin(
        version: String,
        time: String,
    ) = originLine(SectionProvenance(Platform.MACOS, version, time, schema = 1), ZoneId.of("Asia/Seoul"))

    @Test
    fun anOriginHasItsTimeWhereTheDeviceIs() {
        assertEquals("macOS 0.9.1 · 2026-12-18 09:12", origin("0.9.1", "2026-12-18T00:12:59Z"))
        assertEquals("macOS · 2026-12-19 00:00", origin("", "2026-12-18T15:00:00Z"))
    }

    @Test
    fun onlyASizeOverTheLimitIsRoundedUp() {
        val limit = 4 * mib
        assertEquals("4.1 MiB", sizeBeside(limit + 1, limit))
        assertEquals("4 MiB", sizeBeside(limit, limit))
        assertEquals("3.1 MiB", sizeBeside(limit * 31 / 40 + 10, limit))
    }
}

package dev.tasty.android.ui.remote

import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.Instant
import java.time.ZoneOffset

class FileValuesTest {
    @Test
    fun sizesAreInBinaryUnitsWithOneDecimalBelowAHundred() {
        assertEquals("0 B", FileValues.size(0))
        assertEquals("1023 B", FileValues.size(1023))
        assertEquals("1.0 KiB", FileValues.size(1024))
        assertEquals("1.5 KiB", FileValues.size(1536))
        assertEquals("99.9 KiB", FileValues.size(102_297))
        assertEquals("100 KiB", FileValues.size(102_400))
        assertEquals("50.0 MiB", FileValues.size(50L * 1024 * 1024))
        assertEquals("2.0 GiB", FileValues.size(2L * 1024 * 1024 * 1024))
        assertEquals("10.0 MiB", FileValues.size((10uL * 1024uL * 1024uL)))
    }

    @Test
    fun aSizeThatRoundsUpToTheNextUnitIsShownInIt() {
        assertEquals("1.0 MiB", FileValues.size(1024L * 1024 - 1))
        assertEquals("1.0 GiB", FileValues.size(1024L * 1024 * 1024 - 1))
    }

    @Test
    fun theLargestSizeStaysInTheLastUnit() {
        assertEquals("8388608 TiB", FileValues.size(ULong.MAX_VALUE))
    }

    @Test
    fun timesAreToTheSecondInTheGivenZone() {
        val time = Instant.parse("2026-11-30T05:02:17Z")
        assertEquals("2026-11-30 05:02:17", FileValues.time(time, ZoneOffset.UTC))
        assertEquals("2026-11-30 14:02:17", FileValues.time(time, ZoneOffset.ofHours(9)))
    }

    @Test
    fun permissionsAreAsLsPrintsThem() {
        assertEquals("rwxr-xr-x", FileValues.permissions(0x1EDu))
        assertEquals("rw-r--r--", FileValues.permissions(0x1A4u))
        assertEquals("---------", FileValues.permissions(0u))
        assertEquals("rwsr-xr-x", FileValues.permissions(0x9EDu))
        assertEquals("rwSr--r--", FileValues.permissions(0x9A4u))
        assertEquals("rwxr-sr-x", FileValues.permissions(0x5EDu))
        assertEquals("rwxr-Sr--", FileValues.permissions(0x5E4u))
        assertEquals("rwxrwxrwt", FileValues.permissions(0x3FFu))
        assertEquals("rwxrwxrwT", FileValues.permissions(0x3FEu))
    }
}

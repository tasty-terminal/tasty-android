package dev.tasty.android.ui.remote

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * The values the file screens show as they are in every language: a size, a modified time and a
 * permission string. They are not words, so they are never translated.
 */
object FileValues {
    private const val UNIT = 1024.0
    private val UNITS = listOf("KiB", "MiB", "GiB", "TiB")
    private val TIME: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss", Locale.ROOT)

    /**
     * [bytes] in binary units, as the limits are counted: B below 1024, then KiB, MiB, GiB. One
     * decimal below 100 and none from 100 and for B; a point for the decimal in every language.
     */
    fun size(bytes: Long): String {
        if (bytes < UNIT) return "$bytes B"
        var value = bytes / UNIT
        var unit = 0
        // Rounding to one decimal can give 1024.0: that is the next unit's 1.0.
        while (unit < UNITS.lastIndex && rounded(value) >= UNIT) {
            value /= UNIT
            unit++
        }
        return "${number(value)} ${UNITS[unit]}"
    }

    /** [bytes] as [size] gives it. */
    fun size(bytes: ULong): String = size(bytes.coerceAtMost(Long.MAX_VALUE.toULong()).toLong())

    private fun rounded(value: Double): Double =
        if (value < 100) Math.round(value * 10) / 10.0 else Math.round(value).toDouble()

    private fun number(value: Double): String =
        if (rounded(value) < 100) {
            String.format(Locale.ROOT, "%.1f", value)
        } else {
            String.format(Locale.ROOT, "%.0f", value)
        }

    /** [time] in [zone], to the second: 2026-11-30 14:02:17. */
    fun time(
        time: Instant,
        zone: ZoneId = ZoneId.systemDefault(),
    ): String = TIME.format(time.atZone(zone))

    /**
     * The nine characters `ls -l` prints after the kind for the mode [bits]: `rwxr-xr-x`, with
     * `s`, `S`, `t` and `T` where set-user-ID, set-group-ID and sticky apply.
     */
    fun permissions(bits: UInt): String {
        val mode = bits.toInt()

        fun bit(mask: Int) = mode and mask != 0

        fun triple(
            read: Int,
            write: Int,
            exec: Int,
            special: Int,
            lower: Char,
            upper: Char,
        ): String {
            val x =
                when {
                    bit(special) && bit(exec) -> lower
                    bit(special) -> upper
                    bit(exec) -> 'x'
                    else -> '-'
                }
            return "${if (bit(read)) 'r' else '-'}${if (bit(write)) 'w' else '-'}$x"
        }
        return triple(0x100, 0x80, 0x40, 0x800, 's', 'S') +
            triple(0x20, 0x10, 0x8, 0x400, 's', 'S') +
            triple(0x4, 0x2, 0x1, 0x200, 't', 'T')
    }
}

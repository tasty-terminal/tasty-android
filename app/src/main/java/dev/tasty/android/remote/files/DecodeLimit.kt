package dev.tasty.android.remote.files

/**
 * The largest image the viewer decodes: [side] pixels on either side and [pixels] in all. A small
 * file can name a huge bitmap, so the size the decoder reads from the image is checked before any
 * pixel is allocated. The sides are checked first and the product is taken in 64 bits, so it does
 * not wrap.
 */
data class DecodeLimit(
    val side: Int,
    val pixels: Long,
) {
    init {
        require(side > 0 && pixels > 0)
    }

    /** Whether an image of [width] × [height] pixels, as its decoder reads them, may be decoded. */
    fun check(
        width: Long,
        height: Long,
    ): DecodeVerdict =
        when {
            width <= 0 || height <= 0 -> DecodeVerdict.NoSize
            width > side || height > side -> DecodeVerdict.TooLarge(DecodeExcess.Side)
            width * height > pixels -> DecodeVerdict.TooLarge(DecodeExcess.Pixels)
            else -> DecodeVerdict.Fits
        }

    companion object {
        /** The viewer's limit: 8192 pixels on a side, 40 million pixels in all. */
        val IMAGE = DecodeLimit(side = 8192, pixels = 40_000_000L)
    }
}

/**
 * The most bytes the bitmap of a decode takes. An image within [DecodeLimit] can still be more than
 * a screen's canvas draws: Android 10 refuses to draw a bitmap of more than 100 MiB, so a larger
 * image is decoded scaled down, keeping its shape, to at most [pixels] of [BYTES_PER_PIXEL] bytes
 * (the decoders give ARGB_8888, or a smaller config); the bitmap a decoder gives is then judged on
 * its own bytes, whatever its config. The limits are judged on the size the image names, never on
 * the scaled one.
 */
data class DecodeTarget(
    val bytes: Long,
) {
    init {
        require(bytes >= BYTES_PER_PIXEL)
    }

    /** The most pixels of the bitmap, at [BYTES_PER_PIXEL] bytes each. */
    val pixels: Long
        get() = bytes / BYTES_PER_PIXEL

    /** This target, or [DRAWABLE] when this one is larger: a caller may only make it smaller. */
    fun drawable(): DecodeTarget = if (bytes <= DRAWABLE.bytes) this else DRAWABLE

    /** Whether a bitmap of [byteCount] bytes, as its decoder gave it, is within this target. */
    fun holds(byteCount: Long): Boolean = byteCount in 0..bytes

    /**
     * The size of an image of [width] × [height] scaled down to at most [pixels], keeping its
     * shape: each side scaled and rounded, then the longer one made shorter until it fits; the same
     * size when it fits. Each side is at least 1. The app decoder (Rust) works it out the same way.
     */
    fun sizeFor(
        width: Int,
        height: Int,
    ): Pair<Int, Int> {
        val all = width.toLong() * height
        if (all <= pixels) return width to height
        val scale = Math.sqrt(pixels.toDouble() / all)
        var outWidth = maxOf(1, Math.round(width * scale).toInt())
        var outHeight = maxOf(1, Math.round(height * scale).toInt())
        while (outWidth.toLong() * outHeight > pixels) {
            if (outWidth >= outHeight) outWidth-- else outHeight--
        }
        return outWidth to outHeight
    }

    companion object {
        /** The bytes of one ARGB_8888 pixel, the largest config a decode gives. */
        const val BYTES_PER_PIXEL = 4L

        /** 100 MiB: the largest bitmap every Android version draws, and the most a decode gives. */
        val DRAWABLE = DecodeTarget(100L * 1024 * 1024)
    }
}

/** Which limit an image passes. */
enum class DecodeExcess {
    /** One side is longer than the limit. */
    Side,

    /** Both sides are within the limit, but the pixels in all are more. */
    Pixels,

    /** The decoder would need more memory than it may take (the app's decoder only). */
    Memory,
}

/** The check of an image's size before its pixels. */
sealed interface DecodeVerdict {
    data object Fits : DecodeVerdict

    data class TooLarge(
        val excess: DecodeExcess,
    ) : DecodeVerdict

    /** The decoder read no usable size (zero or negative). */
    data object NoSize : DecodeVerdict
}

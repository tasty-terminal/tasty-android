package dev.tasty.android.remote.files

import android.graphics.Bitmap
import android.graphics.Color
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.CRC32
import java.util.zip.Deflater
import java.util.zip.DeflaterOutputStream

/**
 * Image files of every format of the viewer's table, made in the test. A small one has its whole
 * pixel data; a large one ([header]) names its size in the header and is cut after it (PNG, which
 * compresses blank rows to little, has its whole data), so it shows what the decoder does with the
 * size before it would make pixels.
 */
object ImageSamples {
    /** A whole small image of [format], [width] × [height]. */
    fun small(
        format: FileFormat,
        width: Int,
        height: Int,
    ): ByteArray =
        when (format) {
            FileFormat.Png -> png(width, height)
            FileFormat.Jpeg -> compressed(Bitmap.CompressFormat.JPEG, width, height)
            FileFormat.Webp -> compressed(webpFormat(), width, height)
            FileFormat.Gif -> gif(width, height)
            FileFormat.Bmp -> bmp(width, height, whole = true)
            FileFormat.Ico -> ico(png(width, height), width, height)
            FileFormat.Tiff -> tiff(width, height, whole = true)
            FileFormat.Markdown, FileFormat.Html, FileFormat.Svg -> error("not an image")
        }

    /** An image of [format] whose header names [width] × [height]. */
    fun header(
        format: FileFormat,
        width: Int,
        height: Int,
    ): ByteArray =
        when (format) {
            FileFormat.Png -> png(width, height)
            FileFormat.Jpeg -> jpegNamed(width, height)
            FileFormat.Webp -> webpNamed(width, height)
            FileFormat.Gif -> gif(width, height, whole = false)
            FileFormat.Bmp -> bmp(width, height, whole = false)
            FileFormat.Ico -> ico(png(width, height), width, height)
            FileFormat.Tiff -> tiff(width, height, whole = false)
            FileFormat.Markdown, FileFormat.Html, FileFormat.Svg -> error("not an image")
        }

    /** The image formats of the table. */
    val formats: List<FileFormat> =
        listOf(
            FileFormat.Png,
            FileFormat.Jpeg,
            FileFormat.Gif,
            FileFormat.Webp,
            FileFormat.Bmp,
            FileFormat.Ico,
            FileFormat.Tiff,
        )

    @Suppress("DEPRECATION")
    private fun webpFormat(): Bitmap.CompressFormat = Bitmap.CompressFormat.WEBP

    private fun compressed(
        format: Bitmap.CompressFormat,
        width: Int,
        height: Int,
    ): ByteArray {
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(Color.rgb(40, 120, 200))
        val out = ByteArrayOutputStream()
        check(bitmap.compress(format, 80, out))
        bitmap.recycle()
        return out.toByteArray()
    }

    /** A JPEG whose frame header names [width] × [height], over the data of a small one. */
    private fun jpegNamed(
        width: Int,
        height: Int,
    ): ByteArray {
        val bytes = compressed(Bitmap.CompressFormat.JPEG, 16, 16)
        // The baseline frame header: FF C0, length, precision, height, width.
        var at = 2
        while (at + 9 < bytes.size) {
            check(bytes[at] == 0xFF.toByte()) { "no marker" }
            val marker = bytes[at + 1].toInt() and 0xFF
            val length = ((bytes[at + 2].toInt() and 0xFF) shl 8) or (bytes[at + 3].toInt() and 0xFF)
            if (marker == 0xC0) {
                putBigEndian16(bytes, at + 5, height)
                putBigEndian16(bytes, at + 7, width)
                return bytes
            }
            at += 2 + length
        }
        error("no frame header")
    }

    /**
     * A lossless WebP of [width] × [height] pixels, all one colour. Each of its five prefix codes
     * has a single symbol, which takes no bits, so the pixel data is empty however large the image.
     */
    private fun webpNamed(
        width: Int,
        height: Int,
    ): ByteArray {
        val bits = BitWriter()
        bits.write(0x2F, 8)
        bits.write(width - 1, 14)
        bits.write(height - 1, 14)
        // No alpha, version 0; then no transform, no colour cache and no meta prefix codes.
        bits.write(0, 1)
        bits.write(0, 3)
        bits.write(0, 3)
        // Green, red, blue, alpha and distance: a simple code of one 8-bit symbol each.
        for (symbol in intArrayOf(120, 40, 200, 255, 0)) {
            bits.write(1, 1)
            bits.write(0, 1)
            bits.write(1, 1)
            bits.write(symbol, 8)
        }
        val data = bits.bytes() + ByteArray(4)
        val chunk = data + if (data.size % 2 == 1) ByteArray(1) else ByteArray(0)
        val out = ByteBuffer.allocate(20 + chunk.size).order(ByteOrder.LITTLE_ENDIAN)
        out.put("RIFF".toByteArray(Charsets.US_ASCII)).putInt(12 + chunk.size)
        out.put("WEBPVP8L".toByteArray(Charsets.US_ASCII)).putInt(data.size)
        out.put(chunk)
        return out.array()
    }

    /** An 8-bit grey PNG, all black; its blank rows deflate to little even for a large size. */
    fun png(
        width: Int,
        height: Int,
    ): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte(), 13, 10, 26, 10))
        val header =
            ByteBuffer
                .allocate(13)
                .putInt(width)
                .putInt(height)
                .put(8.toByte())
                .put(ZERO)
                .put(ZERO)
                .put(ZERO)
                .put(ZERO)
                .array()
        chunk(out, "IHDR", header)
        val data = ByteArrayOutputStream()
        DeflaterOutputStream(data, Deflater(Deflater.BEST_SPEED)).use { deflate ->
            val row = ByteArray(width + 1)
            repeat(height) { deflate.write(row) }
        }
        chunk(out, "IDAT", data.toByteArray())
        chunk(out, "IEND", ByteArray(0))
        return out.toByteArray()
    }

    /**
     * A 16-bit PNG (IHDR bit depth 16), every colour sample 0x4040: RGBA, opaque, when [alpha],
     * otherwise grey. Its rows deflate to little even for a large size.
     */
    fun png16(
        width: Int,
        height: Int,
        alpha: Boolean,
    ): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte(), 13, 10, 26, 10))
        val colourType: Byte = if (alpha) 6 else 0
        val header =
            ByteBuffer
                .allocate(13)
                .putInt(width)
                .putInt(height)
                .put(16.toByte())
                .put(colourType)
                .put(ZERO)
                .put(ZERO)
                .put(ZERO)
                .array()
        chunk(out, "IHDR", header)
        val pixel = if (alpha) byteArrayOf(GREY, GREY, GREY, GREY, GREY, GREY, -1, -1) else byteArrayOf(GREY, GREY)
        val row = ByteArray(1 + width * pixel.size)
        for (x in 0 until width) pixel.copyInto(row, 1 + x * pixel.size)
        val data = ByteArrayOutputStream()
        DeflaterOutputStream(data, Deflater(Deflater.BEST_SPEED)).use { deflate ->
            repeat(height) { deflate.write(row) }
        }
        chunk(out, "IDAT", data.toByteArray())
        chunk(out, "IEND", ByteArray(0))
        return out.toByteArray()
    }

    /** An icon file holding one 16-bit RGBA PNG ([png16]). */
    fun ico16(
        width: Int,
        height: Int,
    ): ByteArray = ico(png16(width, height, alpha = true), width, height)

    private fun chunk(
        out: OutputStream,
        type: String,
        data: ByteArray,
    ) {
        val typeBytes = type.toByteArray(Charsets.US_ASCII)
        out.write(ByteBuffer.allocate(4).putInt(data.size).array())
        out.write(typeBytes)
        out.write(data)
        val crc = CRC32()
        crc.update(typeBytes)
        crc.update(data)
        out.write(ByteBuffer.allocate(4).putInt(crc.value.toInt()).array())
    }

    /**
     * A GIF with a two-colour table. Each pixel is coded after a clear code, so the code size
     * stays three bits. A [whole] one has every pixel; otherwise the data ends after the first.
     */
    private fun gif(
        width: Int,
        height: Int,
        whole: Boolean = true,
    ): ByteArray {
        val out = ByteArrayOutputStream()
        out.write("GIF89a".toByteArray(Charsets.US_ASCII))
        out.write(littleEndian16(width))
        out.write(littleEndian16(height))
        out.write(byteArrayOf(0x80.toByte(), 0, 0))
        out.write(byteArrayOf(0, 0, 0, -1, -1, -1))
        out.write(0x2C)
        out.write(littleEndian16(0))
        out.write(littleEndian16(0))
        out.write(littleEndian16(width))
        out.write(littleEndian16(height))
        out.write(0)
        out.write(2)
        val pixels = if (whole) width.toLong() * height else 1L
        val codes = BitWriter()
        var coded = 0L
        while (coded < pixels) {
            codes.write(4, 3)
            codes.write(0, 3)
            coded++
        }
        if (whole) codes.write(5, 3)
        val data = codes.bytes()
        var at = 0
        while (at < data.size) {
            val n = minOf(255, data.size - at)
            out.write(n)
            out.write(data, at, n)
            at += n
        }
        if (whole) {
            out.write(0)
            out.write(0x3B)
        }
        return out.toByteArray()
    }

    /** A 24-bit BMP; a [whole] one has every row, otherwise only the headers. */
    private fun bmp(
        width: Int,
        height: Int,
        whole: Boolean,
    ): ByteArray {
        val rowSize = ((width * 3 + 3) / 4) * 4
        val dataSize = rowSize.toLong() * height
        val header = ByteBuffer.allocate(54).order(ByteOrder.LITTLE_ENDIAN)
        header.put('B'.code.toByte()).put('M'.code.toByte())
        header.putInt((54 + dataSize).coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
        header.putInt(0).putInt(54)
        header.putInt(40).putInt(width).putInt(height)
        header.putShort(1.toShort()).putShort(24.toShort())
        header.putInt(0).putInt(dataSize.coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
        header
            .putInt(2835)
            .putInt(2835)
            .putInt(0)
            .putInt(0)
        if (!whole) return header.array()
        val out = ByteArrayOutputStream()
        out.write(header.array())
        val row = ByteArray(rowSize) { 0x60 }
        repeat(height) { out.write(row) }
        return out.toByteArray()
    }

    /** An icon file holding one PNG image. */
    private fun ico(
        png: ByteArray,
        width: Int,
        height: Int,
    ): ByteArray {
        val out = ByteBuffer.allocate(22 + png.size).order(ByteOrder.LITTLE_ENDIAN)
        out.putShort(0.toShort()).putShort(1.toShort()).putShort(1.toShort())
        out.put(if (width >= 256) ZERO else width.toByte())
        out.put(if (height >= 256) ZERO else height.toByte())
        out.put(ZERO).put(ZERO)
        out.putShort(1.toShort()).putShort(32.toShort())
        out.putInt(png.size).putInt(22)
        out.put(png)
        return out.array()
    }

    /** An uncompressed 8-bit grey TIFF in one strip; a [whole] one has the strip, otherwise not. */
    private fun tiff(
        width: Int,
        height: Int,
        whole: Boolean,
    ): ByteArray {
        if (!whole) return tiffWith(width, height, UNCOMPRESSED, width.toLong() * height, ByteArray(0))
        val data = ByteArray(width * height) { GREY }
        return tiffWith(width, height, UNCOMPRESSED, data.size.toLong(), data)
    }

    /**
     * A whole 8-bit grey TIFF in one strip packed with PackBits: each row is runs of one grey, so
     * a large image is a small file.
     */
    fun tiffPacked(
        width: Int,
        height: Int,
    ): ByteArray {
        val row = ByteArrayOutputStream()
        var left = width
        while (left > 0) {
            val run = minOf(128, left)
            row.write(1 - run)
            row.write(GREY.toInt())
            left -= run
        }
        val packedRow = row.toByteArray()
        val data = ByteArray(packedRow.size * height)
        for (y in 0 until height) packedRow.copyInto(data, y * packedRow.size)
        return tiffWith(width, height, PACK_BITS, data.size.toLong(), data)
    }

    /**
     * A TIFF of one strip holding a JPEG (compression 7) that Android's encoder made of a [width] ×
     * [height] image: three 8-bit samples, the JPEG's frame the strip's size.
     */
    fun tiffJpeg(
        width: Int,
        height: Int,
    ): ByteArray = tiffOfJpeg(width, height, compressed(Bitmap.CompressFormat.JPEG, width, height))

    /**
     * [tiffJpeg] with an Adobe segment naming colour transform 0 put after the JPEG's start of
     * image. The JPEG's three components are named by numbers, not `R`, `G`, `B` (checked), so the
     * segment makes the decoder's headers read it as CMYK.
     */
    fun tiffJpegAdobe(
        width: Int,
        height: Int,
    ): ByteArray {
        val jpeg = compressed(Bitmap.CompressFormat.JPEG, width, height)
        check(jpegComponentIds(jpeg).all { it in 1..3 }) { "components named R, G, B" }
        // The marker, a length of 14, "Adobe", version 100, two flags of 0, transform 0.
        val adobe =
            byteArrayOf(0xFF.toByte(), 0xEE.toByte(), 0, 14) +
                "Adobe".toByteArray() +
                byteArrayOf(0, 100, 0, 0, 0, 0, 0)
        return tiffOfJpeg(width, height, jpeg.copyOfRange(0, 2) + adobe + jpeg.copyOfRange(2, jpeg.size))
    }

    /** The component ids of the baseline frame header of [jpeg], which must have three. */
    private fun jpegComponentIds(jpeg: ByteArray): List<Int> {
        // The baseline frame header: FF C0, length, precision, height, width, count, then three
        // bytes for each component, its id first.
        var at = 2
        while (at + 9 < jpeg.size) {
            check(jpeg[at] == 0xFF.toByte()) { "no marker" }
            val marker = jpeg[at + 1].toInt() and 0xFF
            val length = ((jpeg[at + 2].toInt() and 0xFF) shl 8) or (jpeg[at + 3].toInt() and 0xFF)
            if (marker == 0xC0) {
                check(jpeg[at + 9].toInt() == 3) { "not three components" }
                return (0 until 3).map { jpeg[at + 10 + 3 * it].toInt() and 0xFF }
            }
            at += 2 + length
        }
        error("no frame header")
    }

    /** A TIFF of one strip holding [jpeg], of [width] × [height] and three 8-bit samples. */
    private fun tiffOfJpeg(
        width: Int,
        height: Int,
        jpeg: ByteArray,
    ): ByteArray {
        val entries = 10
        val bitsOffset = 8 + 2 + entries * 12 + 4
        val dataOffset = bitsOffset + 6
        val buffer = ByteBuffer.allocate(dataOffset + jpeg.size).order(ByteOrder.LITTLE_ENDIAN)
        buffer
            .put('I'.code.toByte())
            .put('I'.code.toByte())
            .putShort(42.toShort())
            .putInt(8)
        buffer.putShort(entries.toShort())

        fun entry(
            tag: Int,
            type: Int,
            count: Int,
            value: Int,
        ) {
            buffer.putShort(tag.toShort()).putShort(type.toShort()).putInt(count)
            if (type == SHORT && count == 1) {
                buffer.putShort(value.toShort()).putShort(0.toShort())
            } else {
                buffer.putInt(value)
            }
        }
        entry(256, LONG, 1, width)
        entry(257, LONG, 1, height)
        entry(258, SHORT, 3, bitsOffset)
        entry(259, SHORT, 1, JPEG)
        entry(262, SHORT, 1, RGB)
        entry(273, LONG, 1, dataOffset)
        entry(277, SHORT, 1, 3)
        entry(278, LONG, 1, height)
        entry(279, LONG, 1, jpeg.size)
        entry(284, SHORT, 1, 1)
        buffer.putInt(0)
        repeat(3) { buffer.putShort(8.toShort()) }
        buffer.put(jpeg)
        return buffer.array()
    }

    private fun tiffWith(
        width: Int,
        height: Int,
        compression: Int,
        stripBytes: Long,
        data: ByteArray,
    ): ByteArray {
        val entries = 9
        val ifdSize = 2 + entries * 12 + 4
        val dataOffset = 8 + ifdSize
        val buffer = ByteBuffer.allocate(dataOffset + data.size).order(ByteOrder.LITTLE_ENDIAN)
        buffer
            .put('I'.code.toByte())
            .put('I'.code.toByte())
            .putShort(42.toShort())
            .putInt(8)
        buffer.putShort(entries.toShort())

        fun entry(
            tag: Int,
            type: Int,
            value: Long,
        ) {
            buffer.putShort(tag.toShort()).putShort(type.toShort()).putInt(1)
            if (type == SHORT) {
                buffer.putShort(value.toInt().toShort()).putShort(0.toShort())
            } else {
                buffer.putInt(value.toInt())
            }
        }
        entry(256, LONG, width.toLong())
        entry(257, LONG, height.toLong())
        entry(258, SHORT, 8)
        entry(259, SHORT, compression.toLong())
        entry(262, SHORT, 1)
        entry(273, LONG, dataOffset.toLong())
        entry(277, SHORT, 1)
        entry(278, LONG, height.toLong())
        entry(279, LONG, stripBytes.coerceAtMost(UInt.MAX_VALUE.toLong()))
        buffer.putInt(0)
        buffer.put(data)
        return buffer.array()
    }

    private const val ZERO: Byte = 0
    private const val GREY: Byte = 0x40
    private const val UNCOMPRESSED = 1
    private const val PACK_BITS = 32773
    private const val JPEG = 7
    private const val RGB = 2
    private const val SHORT = 3
    private const val LONG = 4

    private fun littleEndian16(value: Int): ByteArray = byteArrayOf(value.toByte(), (value shr 8).toByte())

    private fun putBigEndian16(
        bytes: ByteArray,
        at: Int,
        value: Int,
    ) {
        bytes[at] = (value shr 8).toByte()
        bytes[at + 1] = value.toByte()
    }

    /** Writes codes of a few bits each, the first bit lowest, as GIF data does. */
    private class BitWriter {
        private val out = ByteArrayOutputStream()
        private var current = 0
        private var bits = 0

        fun write(
            code: Int,
            size: Int,
        ) {
            current = current or (code shl bits)
            bits += size
            while (bits >= 8) {
                out.write(current and 0xFF)
                current = current ushr 8
                bits -= 8
            }
        }

        fun bytes(): ByteArray {
            if (bits > 0) out.write(current and 0xFF)
            return out.toByteArray()
        }
    }
}

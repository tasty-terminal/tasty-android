//! The app's own image decoder, for the image formats of the viewer that Android's decoder does
//! not open (TIFF). It reads only the bytes it is given.
//!
//! The size the decoder reads from the image is checked against the viewer's limits (a side, and
//! the pixels in all as a 64-bit product) before any pixel is made, and so is the most memory alive
//! at once in the decode, its conversion to 8-bit RGBA and its scaling ([`peak_bytes`]). The
//! `image` crate's own limits have no total pixel count, so that check is made here; its
//! allocation limit, and after the check its width and height limits, are also set on the decoder.
//!
//! An image within the limits can still be more pixels than a screen's canvas draws, so the decoded
//! image is scaled down to at most the limits' output pixels, keeping its shape ([`output_size`]).
//! The limits are judged on the size the image names, not on the scaled one.

use std::borrow::Cow;
use std::fmt;
use std::io::Cursor;
use std::panic;
use std::sync::Arc;

use image::error::LimitErrorKind;
use image::{
    ColorType, DynamicImage, ExtendedColorType, ImageDecoder, ImageError, ImageFormat, ImageReader,
    Limits, RgbaImage, imageops,
};
use tiff::decoder::Decoder as TiffReader;
use tiff::tags::{CompressionMethod, Tag};
use zune_jpeg::JpegDecoder;
use zune_jpeg::zune_core::bytestream::ZCursor;
use zune_jpeg::zune_core::colorspace::ColorSpace;
use zune_jpeg::zune_core::options::DecoderOptions;

/// An image format the app decodes itself.
#[derive(Clone, Copy, Debug, PartialEq, Eq, uniffi::Enum)]
pub enum AppImageFormat {
    Tiff,
}

impl AppImageFormat {
    fn image_format(self) -> ImageFormat {
        match self {
            Self::Tiff => ImageFormat::Tiff,
        }
    }
}

/// Which limit an image passes.
#[derive(Clone, Copy, Debug, PartialEq, Eq, uniffi::Enum)]
pub enum ImageExcess {
    /// One side is longer than the limit.
    Side,
    /// Both sides are within the limit, the pixels in all are not.
    Pixels,
    /// Decoding and converting it would take more memory than the limit.
    Memory,
}

/// The limits of one decode.
#[derive(Clone, Copy, Debug, PartialEq, Eq, uniffi::Record)]
pub struct ImageLimits {
    /// The longest side, in pixels.
    pub max_side: u32,
    /// The most pixels in all.
    pub max_pixels: u64,
    /// The most bytes alive at once in the decode: the file, the reader's buffer, the output, the
    /// RGBA image and its scaled copy, as they live on the decode's path ([`peak_bytes`]).
    pub max_bytes: u64,
    /// The most pixels of the image given back; a larger one is scaled down to fit (at least 1).
    pub max_output_pixels: u64,
}

/// Why an image gave no pixels.
#[derive(Debug, PartialEq, Eq, uniffi::Error)]
pub enum ImageDecodeError {
    /// The image is `width` × `height` pixels, past a limit; no pixel was made.
    TooLarge {
        width: u32,
        height: u32,
        excess: ImageExcess,
    },
    /// The bytes are not an image the decoder reads (not of its format, cut, or broken).
    Unreadable,
}

impl fmt::Display for ImageDecodeError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            Self::TooLarge {
                width,
                height,
                excess,
            } => write!(
                f,
                "the image is {width} x {height} pixels, past the {excess:?} limit"
            ),
            Self::Unreadable => f.write_str("the image could not be read"),
        }
    }
}

impl std::error::Error for ImageDecodeError {}

/// A decoded image in 8-bit RGBA, held until the app copies its rows.
#[derive(Debug, uniffi::Object)]
pub struct DecodedImage {
    pixels: RgbaImage,
    source_width: u32,
    source_height: u32,
}

#[uniffi::export]
impl DecodedImage {
    /// The width of the pixels given back, after any scaling.
    pub fn width(&self) -> u32 {
        self.pixels.width()
    }

    /// The height of the pixels given back, after any scaling.
    pub fn height(&self) -> u32 {
        self.pixels.height()
    }

    /// The width the image names.
    pub fn source_width(&self) -> u32 {
        self.source_width
    }

    /// The height the image names.
    pub fn source_height(&self) -> u32 {
        self.source_height
    }

    /// `count` rows from row `first` (fewer at the bottom), each pixel as four bytes A, R, G, B:
    /// read as big-endian 32-bit values they are Android's non-premultiplied ARGB colours.
    pub fn argb_rows(&self, first: u32, count: u32) -> Vec<u8> {
        let width = self.pixels.width() as usize;
        let height = self.pixels.height();
        let first = first.min(height);
        let last = first.saturating_add(count).min(height);
        let raw = self.pixels.as_raw();
        let from = first as usize * width * 4;
        let to = last as usize * width * 4;
        let mut out = Vec::with_capacity(to - from);
        for pixel in raw[from..to].chunks_exact(4) {
            out.extend_from_slice(&[pixel[3], pixel[0], pixel[1], pixel[2]]);
        }
        out
    }
}

/// Decodes `bytes`, a file of `format` (or of the format its content shows), within `limits`.
#[uniffi::export]
pub fn image_decode(
    bytes: Vec<u8>,
    format: AppImageFormat,
    limits: ImageLimits,
) -> Result<Arc<DecodedImage>, ImageDecodeError> {
    decode(&bytes, format, limits).map(Arc::new)
}

/// The size of an image of `width` × `height` scaled down, keeping its shape, to at most
/// `max_pixels` pixels (at least 1): each side scaled and rounded, then the longer one made shorter
/// until it fits; the same size when it fits. Each side is at least 1.
pub fn output_size(width: u32, height: u32, max_pixels: u64) -> (u32, u32) {
    let max_pixels = max_pixels.max(1);
    let pixels = u64::from(width) * u64::from(height);
    if pixels <= max_pixels {
        return (width, height);
    }
    let scale = (max_pixels as f64 / pixels as f64).sqrt();
    let mut out_width = ((f64::from(width) * scale).round() as u32).max(1);
    let mut out_height = ((f64::from(height) * scale).round() as u32).max(1);
    while u64::from(out_width) * u64::from(out_height) > max_pixels {
        if out_width >= out_height {
            out_width -= 1;
        } else {
            out_height -= 1;
        }
    }
    (out_width, out_height)
}

/// Decodes `bytes` within `limits` ([`decode_checked`]). A decoder that panics on bytes it does
/// not expect (an index past its components, an assertion) gives unreadable bytes: the decoders
/// and their buffers are dropped as the panic unwinds, and nothing of them is used again.
fn decode(
    bytes: &[u8],
    format: AppImageFormat,
    limits: ImageLimits,
) -> Result<DecodedImage, ImageDecodeError> {
    unwound(|| decode_checked(bytes, format, limits))
}

/// What `work` gives, or unreadable bytes when it panics.
fn unwound<T>(
    work: impl FnOnce() -> Result<T, ImageDecodeError> + panic::UnwindSafe,
) -> Result<T, ImageDecodeError> {
    panic::catch_unwind(work).unwrap_or(Err(ImageDecodeError::Unreadable))
}

fn decode_checked(
    bytes: &[u8],
    format: AppImageFormat,
    limits: ImageLimits,
) -> Result<DecodedImage, ImageDecodeError> {
    let mut reader = ImageReader::with_format(Cursor::new(bytes), format.image_format())
        .with_guessed_format()
        .map_err(|_| ImageDecodeError::Unreadable)?;
    let mut decoder_limits = Limits::default();
    decoder_limits.max_alloc = Some(limits.max_bytes);
    reader.limits(decoder_limits.clone());
    // No width or height limit is given to the decoder yet, so that it reads the size and the
    // check below says which limit the image passes; they are given to it after that check.
    let mut decoder = reader.into_decoder().map_err(unreadable_or_memory)?;
    let (width, height) = decoder.dimensions();
    let too_large = |excess| ImageDecodeError::TooLarge {
        width,
        height,
        excess,
    };
    if width == 0 || height == 0 {
        return Err(ImageDecodeError::Unreadable);
    }
    if width > limits.max_side || height > limits.max_side {
        return Err(too_large(ImageExcess::Side));
    }
    let pixels = u64::from(width) * u64::from(height);
    if pixels > limits.max_pixels {
        return Err(too_large(ImageExcess::Pixels));
    }
    let (out_width, out_height) = output_size(width, height, limits.max_output_pixels);
    let scaled = (out_width, out_height) != (width, height);
    let needed = needed_bytes(&decoder, bytes, &limits).ok_or(ImageDecodeError::Unreadable)?;
    if needed > limits.max_bytes {
        return Err(too_large(ImageExcess::Memory));
    }
    decoder_limits.max_image_width = Some(limits.max_side);
    decoder_limits.max_image_height = Some(limits.max_side);
    // The sides are within these, so the decoder's own check passes.
    decoder
        .set_limits(decoder_limits)
        .map_err(|_| ImageDecodeError::Unreadable)?;
    let image =
        DynamicImage::from_decoder(decoder).map_err(|error| match unreadable_or_memory(error) {
            ImageDecodeError::TooLarge { .. } => too_large(ImageExcess::Memory),
            other => other,
        })?;
    let mut pixels = image.into_rgba8();
    if scaled {
        pixels = imageops::thumbnail(&pixels, out_width, out_height);
    }
    Ok(DecodedImage {
        pixels,
        source_width: width,
        source_height: height,
    })
}

/// Bytes a codec keeps while it reads one chunk beside what is counted apart: the LZW reader's
/// buffer (at most 32 KiB), the inflate state, the fax decoder's lines, the JPEG decoder's tables
/// and state, and the reader's own buffers.
const CODEC_BYTES: u64 = 1024 * 1024;

/// The most bytes one entry of the first image's directory takes while the reader holds it (a
/// 24-byte entry and its tag in a B-tree map, with room for half-full nodes).
const DIRECTORY_ENTRY_BYTES: u64 = 64;

/// The most bytes per column, per component, of the row buffers a JPEG decoder keeps while it
/// decodes one chunk (coefficient rows, upsampling rows and scratch).
const JPEG_ROW_BYTES: u64 = 1024;

/// The most bytes the JPEG decoder (zune-jpeg 0.5.15) holds for the metadata of a stream, for each
/// byte of the stream. It copies the body of each metadata segment it knows (`headers.rs` 465,
/// 553, 562, 591, 626, 657, 674) and puts extended XMP together beside its segments
/// (`decoder.rs` 341–381): at most twice the stream. Its lists of segments take more for short
/// segments. The most is a stream of the shortest ICC profile segments, 19 bytes each with one
/// byte of profile (`headers.rs` 616–633): each is a 32-byte entry of a list with no limit on its
/// length (`decoder.rs` 74–78), the list has room for up to twice its entries after it grows, and
/// while it grows the old list is alive beside the new one, so 96 bytes of list and the byte
/// copied for 19 of the stream. The lists of extended XMP segments (`headers.rs` 593) and of gain
/// maps (650–661) take less for each byte. The segments between the scans of a progressive frame
/// are read the same way, so this is for the whole stream.
const JPEG_METADATA_COPIES: u64 = 6;

/// The most bytes one pixel of a chunk row takes in the reader (four 32-bit float samples).
const MAX_PIXEL_BYTES: u64 = 16;

/// What the memory of one decode is counted from.
struct PeakInput {
    /// The bytes of the file, held for the whole decode.
    input: u64,
    /// The pixels the image names.
    pixels: u64,
    /// The decoder's output, in its own colour type.
    decoded: u64,
    /// Whether that output is already 8-bit RGBA, so that no RGBA copy is made.
    rgba8: bool,
    /// The bytes of one pixel in the reader's buffer when it is CMYK (larger than the RGB output).
    cmyk: Option<u64>,
    /// The tables the reader holds while it reads the pixels: the offsets and lengths of the
    /// chunks, the JPEG tables and the image's directory ([`TiffLayout::tables`]).
    tables: u64,
    /// The most bytes alive while one chunk is read, beside the buffers ([`TiffLayout::chunk`]).
    chunk: u64,
    /// The bytes of the scaled copy, when there is one.
    scaled: Option<u64>,
}

/// The most bytes alive at once in a decode, on the path `decode` takes (image 0.25, tiff 0.11),
/// beside the file's bytes, which are held all along:
///
/// 1. Reading the pixels: the TIFF reader decodes the whole image into a buffer of its own, and
///    then copies it into the output the image crate made beforehand; all along it holds its
///    tables, and while one chunk is read, what its codec takes for it.
/// 2. The reader is then dropped; the output is converted to 8-bit RGBA, both alive.
/// 3. The output is dropped; the RGBA image is scaled down, both alive.
fn peak_bytes(input: &PeakInput) -> u64 {
    let buffer = match input.cmyk {
        Some(bytes) => input.pixels.saturating_mul(bytes),
        None => input.decoded,
    };
    let reading = buffer
        .saturating_add(input.decoded)
        .saturating_add(input.tables)
        .saturating_add(input.chunk);
    let rgba = if input.rgba8 {
        input.decoded
    } else {
        input.pixels.saturating_mul(4)
    };
    let converting = if input.rgba8 {
        input.decoded
    } else {
        input.decoded.saturating_add(rgba)
    };
    let scaling = input.scaled.map_or(0, |scaled| rgba.saturating_add(scaled));
    input
        .input
        .saturating_add(reading.max(converting).max(scaling))
}

/// The most bytes alive at once in the decode of `bytes`, which `decoder` opened, within `limits`
/// ([`peak_bytes`]); `None` when its first image is not one the decode can count, so not opened.
fn needed_bytes(decoder: &impl ImageDecoder, bytes: &[u8], limits: &ImageLimits) -> Option<u64> {
    let (width, height) = decoder.dimensions();
    let pixels = u64::from(width) * u64::from(height);
    let layout = tiff_layout(bytes, limits.max_bytes)?;
    let (out_width, out_height) = output_size(width, height, limits.max_output_pixels);
    let scaled = if (out_width, out_height) == (width, height) {
        None
    } else {
        Some(u64::from(out_width) * u64::from(out_height) * 4)
    };
    Some(peak_bytes(&PeakInput {
        input: bytes.len() as u64,
        pixels,
        decoded: decoder.total_bytes(),
        rgba8: decoder.color_type() == ColorType::Rgba8,
        cmyk: match decoder.original_color_type() {
            ExtendedColorType::Cmyk8 => Some(4),
            ExtendedColorType::Cmyk16 => Some(8),
            _ => None,
        },
        tables: layout.tables,
        chunk: layout.chunk,
        scaled,
    }))
}

/// The TIFF codecs that stream their rows into the reader's buffer, as the tag gives them.
const STREAMED: [u16; 6] = [
    CompressionMethod::None.to_u16(),
    CompressionMethod::Fax4.to_u16(),
    CompressionMethod::LZW.to_u16(),
    CompressionMethod::Deflate.to_u16(),
    CompressionMethod::OldDeflate.to_u16(),
    CompressionMethod::PackBits.to_u16(),
];

/// What the TIFF reader holds for the first image beside its pixel buffers.
struct TiffLayout {
    /// Held from the reader's start to its end: the chunk offsets and lengths (one `u64` each per
    /// chunk), the JPEG tables, and the directory.
    tables: u64,
    /// The most bytes alive while one chunk is read.
    chunk: u64,
}

/// What the TIFF reader (tiff 0.11) holds for the first image of `bytes`, read before any pixel.
/// `None` for a codec that is not in this build or whose memory is not counted (old JPEG, ZSTD,
/// WebP), for a JPEG chunk whose own frame is not within its chunk, and for a directory the
/// reader would refuse.
///
/// A streamed codec reads a chunk into the reader's buffer with its own state and, for the
/// floating point predictor, one row of the chunk ([`CODEC_BYTES`], [`MAX_PIXEL_BYTES`]). A JPEG
/// chunk is decoded whole, at the size its own frame header names, before the reader compares it
/// with the chunk (tiff 0.11.3 `decoder/image.rs` 553–604, zune-jpeg 0.5.15): so the headers of
/// each chunk are read here first, by the same decoder from the same bytes ([`jpeg_stream`],
/// [`jpeg_header`]), and held to the chunk's size and samples ([`jpeg_chunk_bytes`]). This
/// depends on the order of the work inside tiff and on the buffers zune-jpeg makes, to be looked
/// at again when either changes.
///
/// The decoder copies a stream's metadata while it reads the headers. So a stream that with the
/// file is alone past `max_bytes` is counted as that much and its headers are not read: the count
/// is then past the limit whatever the other chunks hold.
fn tiff_layout(bytes: &[u8], max_bytes: u64) -> Option<TiffLayout> {
    let mut tiff = TiffReader::new(Cursor::new(bytes)).ok()?;
    let TiffChunks {
        jpeg,
        tile,
        offsets,
        lengths,
        jpeg_tables,
    } = tiff_chunks(&mut tiff)?;
    let (width, height) = tiff.dimensions().ok()?;
    let jpeg_bytes = jpeg_tables.as_ref().map_or(0, Vec::len) as u64;
    let directory = first_directory_entries(bytes)?.saturating_mul(DIRECTORY_ENTRY_BYTES);
    let tables = (offsets.len() as u64 * 16)
        .saturating_add(jpeg_bytes)
        .saturating_add(directory);
    let chunk = if jpeg {
        let planar = tiff
            .find_tag_unsigned::<u16>(Tag::PlanarConfiguration)
            .ok()?
            == Some(2);
        // A chunk of a planar image holds one sample of each pixel.
        let samples = if planar {
            1
        } else {
            tiff.find_tag_unsigned::<u16>(Tag::SamplesPerPixel)
                .ok()?
                .unwrap_or(1)
        };
        let rows_per_strip = tiff
            .find_tag_unsigned::<u32>(Tag::RowsPerStrip)
            .ok()?
            .unwrap_or(height)
            .clamp(1, height);
        let strips = height.div_ceil(rows_per_strip);
        let mut most = 0u64;
        for (index, (&offset, &length)) in offsets.iter().zip(&lengths).enumerate() {
            let size = match tile {
                Some(size) => size,
                None => {
                    let first = (index as u64 % u64::from(strips)) * u64::from(rows_per_strip);
                    let rows = u64::from(height).saturating_sub(first);
                    (width, rows.min(u64::from(rows_per_strip)) as u32)
                }
            };
            let chunk = chunk_bytes(bytes, offset, length)?;
            let stream = jpeg_stream(chunk, jpeg_tables.as_deref())?;
            let held = (stream.len() as u64).saturating_mul(1 + JPEG_METADATA_COPIES);
            if (bytes.len() as u64).saturating_add(held) > max_bytes {
                most = most.max(held);
                break;
            }
            let taken = jpeg_chunk_bytes(&stream, size, samples)?;
            most = most.max(taken);
        }
        most
    } else {
        let chunk_width = tile.map_or(width, |(width, _)| width);
        u64::from(chunk_width).saturating_mul(MAX_PIXEL_BYTES)
    };
    Some(TiffLayout {
        tables,
        chunk: CODEC_BYTES.saturating_add(chunk),
    })
}

/// Where the chunks of the first image are in the file, as the reader's directory names them.
struct TiffChunks {
    /// Whether the chunks are JPEG streams.
    jpeg: bool,
    /// The width and length of a tile; `None` for strips.
    tile: Option<(u32, u32)>,
    offsets: Vec<u64>,
    lengths: Vec<u64>,
    /// The JPEG tables put before each chunk, when the chunks are JPEG streams.
    jpeg_tables: Option<Vec<u8>>,
}

/// The chunks of the first image `tiff` opened. `None` for a codec that is not counted
/// ([`tiff_layout`]) and for a directory that names its chunks in a way the reader refuses.
fn tiff_chunks(tiff: &mut TiffReader<Cursor<&[u8]>>) -> Option<TiffChunks> {
    let compression = tiff
        .find_tag_unsigned::<u16>(Tag::Compression)
        .ok()?
        .unwrap_or(1);
    let jpeg = compression == CompressionMethod::ModernJPEG.to_u16();
    if !jpeg && !STREAMED.contains(&compression) {
        return None;
    }
    let tile_width = tiff.find_tag_unsigned::<u32>(Tag::TileWidth).ok()?;
    let tile_length = tiff.find_tag_unsigned::<u32>(Tag::TileLength).ok()?;
    let tile = match (tile_width, tile_length) {
        (Some(width), Some(length)) => Some((width, length)),
        (None, None) => None,
        _ => return None,
    };
    let (offsets, lengths) = match tile {
        Some(_) => (Tag::TileOffsets, Tag::TileByteCounts),
        None => (Tag::StripOffsets, Tag::StripByteCounts),
    };
    let offsets = tiff.get_tag_u64_vec(offsets).ok()?;
    let lengths = tiff.get_tag_u64_vec(lengths).ok()?;
    if offsets.len() != lengths.len() {
        return None;
    }
    let jpeg_tables = match tiff.find_tag(Tag::JPEGTables).ok()? {
        Some(value) if jpeg => Some(value.into_u8_vec().ok()?),
        _ => None,
    };
    Some(TiffChunks {
        jpeg,
        tile,
        offsets,
        lengths,
        jpeg_tables,
    })
}

/// The bytes of one chunk, as the reader reads them: from `offset`, `length` bytes or to the end.
fn chunk_bytes(bytes: &[u8], offset: u64, length: u64) -> Option<&[u8]> {
    let start = usize::try_from(offset).ok()?;
    let end = usize::try_from(offset.saturating_add(length))
        .unwrap_or(usize::MAX)
        .min(bytes.len());
    bytes.get(start..end)
}

/// The JPEG stream the reader has decoded for `chunk` (tiff 0.11.3 `decoder/image.rs` 572–586):
/// the chunk itself, or with JPEG tables the tables without their last two bytes followed by the
/// chunk without its first two. `None` when either is shorter than those two bytes.
fn jpeg_stream<'a>(chunk: &'a [u8], tables: Option<&[u8]>) -> Option<Cow<'a, [u8]>> {
    let Some(tables) = tables else {
        return Some(Cow::Borrowed(chunk));
    };
    let tables = tables.get(..tables.len().checked_sub(2)?)?;
    Some(Cow::Owned([tables, chunk.get(2..)?].concat()))
}

/// The bytes a JPEG chunk takes while its `stream` is decoded (tiff 0.11.3, zune-jpeg 0.5.15), or
/// `None` when its headers are not read ([`jpeg_header`]) or its frame is larger than `size` (the
/// chunk's width and height) or of other than `samples` components. Alive at once:
///
/// - the reader's copy of the stream (`decoder/image.rs` 585–586);
/// - what the decoder holds for the stream's metadata ([`JPEG_METADATA_COPIES`]);
/// - the decoder's output, as the reader has it made ([`JpegHeader::output`]);
/// - for a progressive frame, or one of several components whose scans may each hold one
///   component, the coefficients of the whole chunk, two bytes each, sides padded to the largest
///   block (`mcu_prog.rs` 99–106, `mcu.rs` 174–184);
/// - its row buffers ([`JPEG_ROW_BYTES`]; `mcu.rs` 164, 191, `mcu_prog.rs` 509, 530,
///   `components.rs` 191–197).
fn jpeg_chunk_bytes(stream: &[u8], size: (u32, u32), samples: u16) -> Option<u64> {
    let header = jpeg_header(stream)?;
    if header.width > size.0 || header.height > size.1 || header.components != samples {
        return None;
    }
    let width = u64::from(header.width);
    let height = u64::from(header.height);
    let components = u64::from(header.components);
    let copy = stream.len() as u64;
    let metadata = JPEG_METADATA_COPIES * copy;
    let coefficients = if header.progressive || components > 1 {
        components * (width + 31) * (height + 31) * 2
    } else {
        0
    };
    let rows = components * (width + 63) * JPEG_ROW_BYTES;
    Some(copy + metadata + header.output + coefficients + rows)
}

/// What the JPEG decoder reads from the headers of a stream, up to its first scan.
#[derive(Debug, PartialEq, Eq)]
struct JpegHeader {
    width: u32,
    height: u32,
    /// The components of the frame.
    components: u16,
    /// The bytes of the output the TIFF reader has the decoder make: a byte for each pixel and
    /// each component of the colour space the decoder read.
    output: u64,
    progressive: bool,
}

/// The headers of a JPEG `stream`, read by the decoder that decodes it, the way the TIFF reader
/// has it read them (tiff 0.11.3 `decoder/image.rs` 588–599: the default options, then the colour
/// space the headers gave as the output's). The frame and the output's size are so the ones the
/// decode uses (zune-jpeg 0.5.15 `decoder.rs` 215–219, 265–274); no pixel or coefficient buffer
/// is made here.
///
/// `None` when the decoder does not read the headers, and when the colour space it read has more
/// components than the frame: the decoder then goes on with a colour space of its own choice, and
/// for YCCK reads components the frame does not have (`misc.rs` 299–334, `mcu_prog.rs` 101–102).
/// As the decoder does, CMYK with a frame of three components is taken as RGB first (`misc.rs`
/// 209–211).
fn jpeg_header(stream: &[u8]) -> Option<JpegHeader> {
    let mut decoder = JpegDecoder::new(ZCursor::new(stream));
    decoder.decode_headers().ok()?;
    let colours = decoder.input_colorspace()?;
    let info = decoder.info()?;
    let components = usize::from(info.components);
    let read_as = if components == 3 && colours == ColorSpace::CMYK {
        ColorSpace::RGB
    } else {
        colours
    };
    if read_as.num_components() > components {
        return None;
    }
    let options = DecoderOptions::default().jpeg_set_out_colorspace(colours);
    decoder.set_options(options);
    Some(JpegHeader {
        width: u32::from(info.width),
        height: u32::from(info.height),
        components: u16::from(info.components),
        output: decoder.output_buffer_size()? as u64,
        progressive: info.sof.is_progressive(),
    })
}

/// The number of entries of the first directory of a TIFF (little or big endian, classic or big).
fn first_directory_entries(bytes: &[u8]) -> Option<u64> {
    let little = match bytes.get(..2)? {
        b"II" => true,
        b"MM" => false,
        _ => return None,
    };
    let read = |at: usize, size: usize| -> Option<u64> {
        let field = bytes.get(at..at.checked_add(size)?)?;
        let add = |value: u64, byte: &u8| (value << 8) | u64::from(*byte);
        Some(if little {
            field.iter().rev().fold(0, add)
        } else {
            field.iter().fold(0, add)
        })
    };
    match read(2, 2)? {
        42 => read(usize::try_from(read(4, 4)?).ok()?, 2),
        43 => read(usize::try_from(read(8, 8)?).ok()?, 8),
        _ => None,
    }
}

/// A decoder's allocation limit as a memory excess (with no size yet), anything else as unreadable.
fn unreadable_or_memory(error: ImageError) -> ImageDecodeError {
    match error {
        ImageError::Limits(limit) if limit.kind() == LimitErrorKind::InsufficientMemory => {
            ImageDecodeError::TooLarge {
                width: 0,
                height: 0,
                excess: ImageExcess::Memory,
            }
        }
        _ => ImageDecodeError::Unreadable,
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use image::codecs::tiff::TiffEncoder;
    use image::{ExtendedColorType, ImageEncoder};

    const LIMITS: ImageLimits = ImageLimits {
        max_side: 8192,
        max_pixels: 40_000_000,
        max_bytes: 512 * 1024 * 1024,
        max_output_pixels: 100 * 1024 * 1024 / 4,
    };

    fn tiff_rgb(width: u32, height: u32) -> Vec<u8> {
        let mut pixels = Vec::new();
        for i in 0..width * height {
            pixels.extend_from_slice(&[(i % 256) as u8, 100, 200]);
        }
        let mut out = Cursor::new(Vec::new());
        TiffEncoder::new(&mut out)
            .write_image(&pixels, width, height, ExtendedColorType::Rgb8)
            .unwrap();
        out.into_inner()
    }

    /// An uncompressed 8-bit grey TIFF whose header names `width` × `height`, cut after the header.
    fn tiff_header(width: u32, height: u32) -> Vec<u8> {
        tiff_header_compressed(width, height, 1)
    }

    /// [`tiff_header`] with the compression tag set to `compression`.
    fn tiff_header_compressed(width: u32, height: u32, compression: u32) -> Vec<u8> {
        let entries: [(u16, u16, u32); 9] = [
            (256, 4, width),
            (257, 4, height),
            (258, 3, 8),
            (259, 3, compression),
            (262, 3, 1),
            (273, 4, 8 + 2 + 9 * 12 + 4),
            (277, 3, 1),
            (278, 4, height),
            (279, 4, width.saturating_mul(height)),
        ];
        let mut out = b"II\x2a\x00\x08\x00\x00\x00".to_vec();
        out.extend_from_slice(&9u16.to_le_bytes());
        for (tag, kind, value) in entries {
            out.extend_from_slice(&tag.to_le_bytes());
            out.extend_from_slice(&kind.to_le_bytes());
            out.extend_from_slice(&1u32.to_le_bytes());
            if kind == 3 {
                out.extend_from_slice(&(value as u16).to_le_bytes());
                out.extend_from_slice(&[0, 0]);
            } else {
                out.extend_from_slice(&value.to_le_bytes());
            }
        }
        out.extend_from_slice(&0u32.to_le_bytes());
        out
    }

    /// A 16-bit RGBA TIFF of `width` × `height` pixels all of one colour, in one PackBits strip
    /// (runs of 128 bytes), so that a large image is a small file.
    fn tiff_rgba16_packed(width: u32, height: u32) -> Vec<u8> {
        let raw = u64::from(width) * u64::from(height) * 8;
        assert_eq!(raw % 128, 0);
        let runs = raw / 128;
        let data_at: u32 = 8 + 2 + 11 * 12 + 4 + 8;
        let entries: [(u16, u16, u32, u32); 11] = [
            (256, 4, 1, width),
            (257, 4, 1, height),
            // Four 16-bit samples, stored after the entries.
            (258, 3, 4, 8 + 2 + 11 * 12 + 4),
            (259, 3, 1, 32773),
            (262, 3, 1, 2),
            (273, 4, 1, data_at),
            (277, 3, 1, 4),
            (278, 4, 1, height),
            (279, 4, 1, (runs * 2) as u32),
            (284, 3, 1, 1),
            // The fourth sample is alpha, not premultiplied.
            (338, 3, 1, 2),
        ];
        let mut out = b"II\x2a\x00\x08\x00\x00\x00".to_vec();
        out.extend_from_slice(&11u16.to_le_bytes());
        for (tag, kind, count, value) in entries {
            out.extend_from_slice(&tag.to_le_bytes());
            out.extend_from_slice(&kind.to_le_bytes());
            out.extend_from_slice(&count.to_le_bytes());
            if kind == 3 && count == 1 {
                out.extend_from_slice(&(value as u16).to_le_bytes());
                out.extend_from_slice(&[0, 0]);
            } else {
                out.extend_from_slice(&value.to_le_bytes());
            }
        }
        out.extend_from_slice(&0u32.to_le_bytes());
        for _ in 0..4 {
            out.extend_from_slice(&16u16.to_le_bytes());
        }
        assert_eq!(out.len() as u32, data_at);
        // A run header of -127 repeats the next byte 128 times.
        for _ in 0..runs {
            out.extend_from_slice(&[0x81, 0x40]);
        }
        out
    }

    /// A 16 × 16 grey baseline JPEG, sample (x, y) about (16 x + y) mod 256 (375 bytes).
    const BASELINE_JPEG: &str = concat!(
        "ffd8ffe000104a46494600010100000100010000ffdb004300030202030202030303030403030405",
        "0805050404050a070706080c0a0c0c0b0a0b0b0d0e12100d0e110e0b0b1016101113141515150c0f",
        "171816141812141514ffc0000b080010001001011100ffc4001f0000010501010101010100000000",
        "000000000102030405060708090a0bffc400b5100002010303020403050504040000017d01020300",
        "041105122131410613516107227114328191a1082342b1c11552d1f02433627282090a161718191a",
        "25262728292a3435363738393a434445464748494a535455565758595a636465666768696a737475",
        "767778797a838485868788898a92939495969798999aa2a3a4a5a6a7a8a9aab2b3b4b5b6b7b8b9ba",
        "c2c3c4c5c6c7c8c9cad2d3d4d5d6d7d8d9dae1e2e3e4e5e6e7e8e9eaf1f2f3f4f5f6f7f8f9faffda",
        "0008010100003f00f923f66db6ff008f5e3d2bf55bf66db6ff008f5e3d2bf2ff00f66db6ff008f5e",
        "3d2bf557f66db6ff008f5e3d2bffd9",
    );

    /// The same image as a progressive JPEG, with tables between its scans (302 bytes).
    const PROGRESSIVE_JPEG: &str = concat!(
        "ffd8ffe000104a46494600010100000100010000ffdb004300030202030202030303030403030405",
        "0805050404050a070706080c0a0c0c0b0a0b0b0d0e12100d0e110e0b0b1016101113141515150c0f",
        "171816141812141514ffc2000b080010001001011100ffc400150001010000000000000000000000",
        "0000000807ffda000801010000000191aacbeabfffc4001610000300000000000000000000000000",
        "00000206ffda00080101000105029b526d49b526d4ffc40015100101000000000000000000000000",
        "00000002ffda0008010100063f0294a52fffc40014100100000000000000000000000000000020ff",
        "da0008010100013f2116dbffda0008010100000010efffc400151001010000000000000000000000",
        "0000005100ffda0008010100013f10110884422fffd9",
    );

    /// The 16 × 16 grey baseline JPEG of samples about 255 − ((16 x + y) mod 256) (374 bytes).
    const INVERTED_JPEG: &str = concat!(
        "ffd8ffe000104a46494600010100000100010000ffdb004300030202030202030303030403030405",
        "0805050404050a070706080c0a0c0c0b0a0b0b0d0e12100d0e110e0b0b1016101113141515150c0f",
        "171816141812141514ffc0000b080010001001011100ffc4001f0000010501010101010100000000",
        "000000000102030405060708090a0bffc400b5100002010303020403050504040000017d01020300",
        "041105122131410613516107227114328191a1082342b1c11552d1f02433627282090a161718191a",
        "25262728292a3435363738393a434445464748494a535455565758595a636465666768696a737475",
        "767778797a838485868788898a92939495969798999aa2a3a4a5a6a7a8a9aab2b3b4b5b6b7b8b9ba",
        "c2c3c4c5c6c7c8c9cad2d3d4d5d6d7d8d9dae1e2e3e4e5e6e7e8e9eaf1f2f3f4f5f6f7f8f9faffda",
        "0008010100003f00fad3f692b9ff008fae7d6bf2abf692b9ff008fae7d6bf503f692b9ff008fae7d",
        "6bf2a7f692b9ff008fae7d6bffd9",
    );

    fn hex(text: &str) -> Vec<u8> {
        (0..text.len())
            .step_by(2)
            .map(|at| u8::from_str_radix(&text[at..at + 2], 16).unwrap())
            .collect()
    }

    /// A little-endian TIFF: one directory of `entries` (tag in ascending order, type 3, 4 or 7,
    /// values), the values of more than four bytes after it, then `data`. The values of the
    /// offset tags (273, 324) are offsets into `data`.
    fn tiff_file(entries: &[(u16, u16, Vec<u32>)], data: &[u8]) -> Vec<u8> {
        let size = |kind: u16| match kind {
            3 => 2,
            7 => 1,
            _ => 4,
        };
        let directory = 8 + 2 + entries.len() * 12 + 4;
        let outside: usize = entries
            .iter()
            .map(|(_, kind, values)| values.len() * size(*kind))
            .filter(|&bytes| bytes > 4)
            .sum();
        let data_at = (directory + outside) as u32;
        let mut out = b"II\x2a\x00\x08\x00\x00\x00".to_vec();
        out.extend_from_slice(&(entries.len() as u16).to_le_bytes());
        let mut extra = Vec::new();
        for (tag, kind, values) in entries {
            let base = if matches!(tag, 273 | 324) { data_at } else { 0 };
            let mut field = Vec::new();
            for value in values {
                let value = value + base;
                match kind {
                    3 => field.extend_from_slice(&(value as u16).to_le_bytes()),
                    7 => field.push(value as u8),
                    _ => field.extend_from_slice(&value.to_le_bytes()),
                }
            }
            out.extend_from_slice(&tag.to_le_bytes());
            out.extend_from_slice(&kind.to_le_bytes());
            out.extend_from_slice(&(values.len() as u32).to_le_bytes());
            if field.len() <= 4 {
                field.resize(4, 0);
                out.extend_from_slice(&field);
            } else {
                out.extend_from_slice(&((directory + extra.len()) as u32).to_le_bytes());
                extra.extend_from_slice(&field);
            }
        }
        out.extend_from_slice(&0u32.to_le_bytes());
        out.extend_from_slice(&extra);
        assert_eq!(out.len() as u32, data_at);
        out.extend_from_slice(data);
        out
    }

    /// A grey TIFF of `width` × `height` whose JPEG chunks are `chunks`, one after the other:
    /// tiles of `tile` when given, otherwise strips of `rows`; with `tables` as its JPEG tables.
    fn tiff_jpeg(
        size: (u32, u32),
        tile: Option<(u32, u32)>,
        rows: u32,
        chunks: &[Vec<u8>],
        tables: Option<&[u8]>,
    ) -> Vec<u8> {
        let mut offsets = Vec::new();
        let mut lengths = Vec::new();
        let mut data = Vec::new();
        for chunk in chunks {
            offsets.push(data.len() as u32);
            lengths.push(chunk.len() as u32);
            data.extend_from_slice(chunk);
        }
        let mut entries = vec![
            (256, 4, vec![size.0]),
            (257, 4, vec![size.1]),
            (258, 3, vec![8]),
            (259, 3, vec![7]),
            (262, 3, vec![1]),
        ];
        match tile {
            Some((width, length)) => entries.extend([
                (277, 3, vec![1]),
                (322, 4, vec![width]),
                (323, 4, vec![length]),
                (324, 4, offsets),
                (325, 4, lengths),
            ]),
            None => entries.extend([
                (273, 4, offsets),
                (277, 3, vec![1]),
                (278, 4, vec![rows]),
                (279, 4, lengths),
            ]),
        }
        if let Some(tables) = tables {
            entries.push((347, 7, tables.iter().map(|&byte| u32::from(byte)).collect()));
        }
        tiff_file(&entries, &data)
    }

    /// A JPEG cut in two as a TIFF with JPEG tables holds it: its quantization and Huffman tables
    /// between a start and an end of image, and the rest after a start of image.
    fn jpeg_split(jpeg: &[u8]) -> (Vec<u8>, Vec<u8>) {
        let mut tables = vec![0xFF, 0xD8];
        let mut chunk = vec![0xFF, 0xD8];
        let mut at = 2;
        while jpeg[at + 1] != 0xDA {
            let length = usize::from(u16::from_be_bytes([jpeg[at + 2], jpeg[at + 3]]));
            let segment = &jpeg[at..at + 2 + length];
            if matches!(jpeg[at + 1], 0xDB | 0xC4) {
                tables.extend_from_slice(segment);
            } else {
                chunk.extend_from_slice(segment);
            }
            at += 2 + length;
        }
        chunk.extend_from_slice(&jpeg[at..]);
        tables.extend_from_slice(&[0xFF, 0xD9]);
        (tables, chunk)
    }

    /// `jpeg` with the height and width of its frame set to `height` and `width`.
    fn jpeg_naming(jpeg: &[u8], width: u16, height: u16) -> Vec<u8> {
        let mut out = jpeg.to_vec();
        let at = out
            .windows(2)
            .position(|pair| pair == [0xFF, 0xC0] || pair == [0xFF, 0xC2])
            .unwrap();
        out[at + 5..at + 7].copy_from_slice(&height.to_be_bytes());
        out[at + 7..at + 9].copy_from_slice(&width.to_be_bytes());
        out
    }

    /// What `needed_bytes` counts for `bytes` within [`LIMITS`].
    fn needed(bytes: &[u8]) -> u64 {
        let decoder = ImageReader::with_format(Cursor::new(bytes), ImageFormat::Tiff)
            .into_decoder()
            .unwrap();
        needed_bytes(&decoder, bytes, &LIMITS).unwrap()
    }

    /// The grey sample of `image` at (`x`, `y`), from its ARGB rows.
    fn grey_at(image: &DecodedImage, x: u32, y: u32) -> u8 {
        image.argb_rows(y, 1)[x as usize * 4 + 1]
    }

    #[test]
    fn a_small_tiff_gives_its_pixels_as_argb() {
        let image = image_decode(tiff_rgb(3, 2), AppImageFormat::Tiff, LIMITS).unwrap();
        assert_eq!((image.width(), image.height()), (3, 2));
        assert_eq!((image.source_width(), image.source_height()), (3, 2));
        let rows = image.argb_rows(0, 2);
        assert_eq!(rows.len(), 3 * 2 * 4);
        assert_eq!(&rows[0..4], &[255, 0, 100, 200]);
        assert_eq!(&rows[4..8], &[255, 1, 100, 200]);
        assert_eq!(&rows[20..24], &[255, 5, 100, 200]);
        // Rows past the bottom are left out.
        assert_eq!(image.argb_rows(1, 5).len(), 3 * 4);
        assert!(image.argb_rows(2, 1).is_empty());
    }

    #[test]
    fn a_side_past_the_limit_is_refused_before_its_pixels() {
        for (width, height) in [(8193, 1), (1, 8193)] {
            let error =
                decode(&tiff_header(width, height), AppImageFormat::Tiff, LIMITS).unwrap_err();
            assert_eq!(
                error,
                ImageDecodeError::TooLarge {
                    width,
                    height,
                    excess: ImageExcess::Side
                }
            );
        }
    }

    #[test]
    fn sides_within_the_limit_but_too_many_pixels_are_refused() {
        let error = decode(&tiff_header(6400, 6400), AppImageFormat::Tiff, LIMITS).unwrap_err();
        assert_eq!(
            error,
            ImageDecodeError::TooLarge {
                width: 6400,
                height: 6400,
                excess: ImageExcess::Pixels
            }
        );
    }

    #[test]
    fn the_pixel_count_does_not_wrap() {
        let wide = ImageLimits {
            max_side: u32::MAX,
            ..LIMITS
        };
        let error = decode(&tiff_header(65536, 65536), AppImageFormat::Tiff, wide).unwrap_err();
        assert_eq!(
            error,
            ImageDecodeError::TooLarge {
                width: 65536,
                height: 65536,
                excess: ImageExcess::Pixels
            }
        );
    }

    #[test]
    fn more_memory_than_the_limit_is_refused() {
        let small = ImageLimits {
            max_bytes: 1000,
            ..LIMITS
        };
        // 20 × 20 RGB: 1200 bytes to decode and 1600 more for RGBA.
        let error = decode(&tiff_rgb(20, 20), AppImageFormat::Tiff, small).unwrap_err();
        assert_eq!(
            error,
            ImageDecodeError::TooLarge {
                width: 20,
                height: 20,
                excess: ImageExcess::Memory
            }
        );
    }

    #[test]
    fn bytes_that_are_not_an_image_are_unreadable() {
        for bytes in [Vec::new(), vec![7u8; 64], tiff_header(10, 10)] {
            assert_eq!(
                decode(&bytes, AppImageFormat::Tiff, LIMITS).unwrap_err(),
                ImageDecodeError::Unreadable
            );
        }
        let mut cut = tiff_rgb(10, 10);
        cut.truncate(cut.len() / 2);
        assert!(decode(&cut, AppImageFormat::Tiff, LIMITS).is_err());
    }

    #[test]
    fn an_image_past_the_output_pixels_is_scaled_down_keeping_its_shape() {
        let small = ImageLimits {
            max_output_pixels: 60,
            ..LIMITS
        };
        let image = image_decode(tiff_rgb(20, 10), AppImageFormat::Tiff, small).unwrap();
        assert_eq!((image.source_width(), image.source_height()), (20, 10));
        // 20 × 10 scaled by the square root of 60 / 200: 10.95 × 5.48, rounded.
        assert_eq!((image.width(), image.height()), (11, 5));
        assert_eq!(image.argb_rows(0, 5).len(), 11 * 5 * 4);
        assert_eq!(image.argb_rows(0, 1)[0], 255);
    }

    #[test]
    fn a_tiff_whose_reader_buffer_and_output_pass_the_memory_limit_is_refused() {
        // 6000 × 6000 × 8 bytes: 288,000,000 for the reader's buffer and as much for the output,
        // alive together while the pixels are read, past 512 MiB; the file is 4.5 MB.
        let bytes = tiff_rgba16_packed(6000, 6000);
        assert!(bytes.len() < 5_000_000);
        let error = decode(&bytes, AppImageFormat::Tiff, LIMITS).unwrap_err();
        assert_eq!(
            error,
            ImageDecodeError::TooLarge {
                width: 6000,
                height: 6000,
                excess: ImageExcess::Memory
            }
        );
    }

    #[test]
    fn a_16_bit_tiff_within_the_memory_limit_is_decoded_to_8_bits() {
        let image = image_decode(tiff_rgba16_packed(64, 32), AppImageFormat::Tiff, LIMITS).unwrap();
        assert_eq!((image.width(), image.height()), (64, 32));
        // 0x4040 in 16 bits is 0x40 in 8; alpha is the same sample.
        assert_eq!(&image.argb_rows(0, 1)[0..4], &[0x40, 0x40, 0x40, 0x40]);
    }

    #[test]
    fn the_peak_counts_the_buffers_alive_together_at_each_step() {
        let mib = 1024 * 1024;
        let rgba16 = PeakInput {
            input: 10,
            pixels: 100 * mib,
            decoded: 800 * mib,
            rgba8: false,
            cmyk: None,
            tables: 0,
            chunk: mib + 16_000,
            scaled: Some(25 * mib),
        };
        // Reading: the reader's buffer, the output, the codec and a row of the chunk.
        assert_eq!(peak_bytes(&rgba16), 10 + 1600 * mib + mib + 16_000);
        // The reader's tables are alive while it reads.
        let tabled = PeakInput {
            tables: 5 * mib,
            ..rgba16
        };
        assert_eq!(peak_bytes(&tabled), 10 + 1605 * mib + mib + 16_000);
        let rgb8 = PeakInput {
            decoded: 300 * mib,
            ..rgba16
        };
        // Converting: the output and the RGBA copy.
        assert_eq!(peak_bytes(&rgb8), 10 + 300 * mib + 400 * mib);
        let rgba8 = PeakInput {
            decoded: 4 * mib,
            pixels: mib,
            rgba8: true,
            scaled: Some(3 * mib),
            chunk: mib,
            ..rgba16
        };
        // Reading again: no RGBA copy, and the scaled copy beside the image is smaller.
        assert_eq!(peak_bytes(&rgba8), 10 + 8 * mib + mib);
        let cmyk8 = PeakInput {
            decoded: 3 * mib,
            pixels: mib,
            cmyk: Some(4),
            scaled: None,
            chunk: mib,
            ..rgba16
        };
        // The CMYK buffer is larger than the RGB output.
        assert_eq!(peak_bytes(&cmyk8), 10 + 4 * mib + 3 * mib + mib);
    }

    #[test]
    fn a_tiff_whose_codec_is_not_counted_is_unreadable() {
        // 6 is the old JPEG; 50000 is ZSTD and 50001 WebP, not in this build.
        for compression in [6, 50000, 50001] {
            let bytes = tiff_header_compressed(10, 10, compression);
            let error = decode(&bytes, AppImageFormat::Tiff, LIMITS).unwrap_err();
            assert_eq!(error, ImageDecodeError::Unreadable);
        }
    }

    #[test]
    fn the_chunk_tables_count_toward_the_memory_limit() {
        // 1024 × 1024 RGBA in 4 × 4 tiles: 65,536 tiles, whose offsets and lengths the reader
        // holds while the pixels are read. No tile is in the file: the decode stops before.
        let tiles = 65_536;
        let entries = vec![
            (256, 4, vec![1024]),
            (257, 4, vec![1024]),
            (258, 3, vec![8, 8, 8, 8]),
            (259, 3, vec![1]),
            (262, 3, vec![2]),
            (277, 3, vec![4]),
            (322, 4, vec![4]),
            (323, 4, vec![4]),
            (324, 4, vec![0; tiles]),
            (325, 4, vec![64; tiles]),
            (338, 3, vec![2]),
        ];
        let bytes = tiff_file(&entries, &[]);
        let input = bytes.len() as u64;
        let image = 1024 * 1024 * 4;
        let mib = 1024 * 1024;
        // Before: the file, the reader's buffer and the output, the codec, a row of a tile.
        let without_tables = input + 2 * image + mib + 4 * 16;
        let tables = tiles as u64 * 16 + 11 * DIRECTORY_ENTRY_BYTES;
        assert_eq!(needed(&bytes), without_tables + tables);
        let small = ImageLimits {
            max_bytes: without_tables,
            ..LIMITS
        };
        assert_eq!(
            decode(&bytes, AppImageFormat::Tiff, small).unwrap_err(),
            ImageDecodeError::TooLarge {
                width: 1024,
                height: 1024,
                excess: ImageExcess::Memory
            }
        );
        let enough = ImageLimits {
            max_bytes: without_tables + tables,
            ..LIMITS
        };
        // Within the limit the decode goes on to the tiles, which are not there.
        let error = decode(&bytes, AppImageFormat::Tiff, enough).unwrap_err();
        assert_eq!(error, ImageDecodeError::Unreadable);
    }

    /// `jpeg` with `segment` put after its start of image.
    fn jpeg_marked(jpeg: &[u8], segment: &[u8]) -> Vec<u8> {
        [&jpeg[..2], segment, &jpeg[2..]].concat()
    }

    /// `jpeg` with `segment` put after its frame header.
    fn jpeg_marked_after_frame(jpeg: &[u8], segment: &[u8]) -> Vec<u8> {
        let at = jpeg
            .windows(2)
            .position(|pair| pair == [0xFF, 0xC0] || pair == [0xFF, 0xC2])
            .unwrap();
        let length = usize::from(u16::from_be_bytes([jpeg[at + 2], jpeg[at + 3]]));
        let end = at + 2 + length;
        [&jpeg[..end], segment, &jpeg[end..]].concat()
    }

    /// An Adobe segment naming the colour transform `transform` (0 CMYK, 1 YCbCr, 2 YCCK).
    fn adobe(transform: u8) -> Vec<u8> {
        let mut out = b"\xFF\xEE\x00\x0EAdobe\x00\x64\x00\x00\x00\x00".to_vec();
        out.push(transform);
        out
    }

    #[test]
    fn the_headers_of_a_jpeg_stream_are_read_by_its_decoder() {
        let baseline = hex(BASELINE_JPEG);
        let progressive = hex(PROGRESSIVE_JPEG);
        let grey = |progressive| JpegHeader {
            width: 16,
            height: 16,
            components: 1,
            output: 256,
            progressive,
        };
        assert_eq!(jpeg_header(&baseline), Some(grey(false)));
        assert_eq!(jpeg_header(&progressive), Some(grey(true)));
        // Put together as a TIFF holds it: the tables without their end, the chunk without its
        // start.
        let (tables, chunk) = jpeg_split(&baseline);
        let stream = jpeg_stream(&chunk, Some(&tables)).unwrap();
        assert_eq!(stream.len(), baseline.len());
        assert_eq!(jpeg_header(&stream), Some(grey(false)));
        assert_eq!(jpeg_stream(&chunk, None).unwrap(), chunk);
        assert_eq!(jpeg_stream(&chunk[..1], Some(&tables)), None);
        assert_eq!(jpeg_stream(&chunk, Some(&tables[..1])), None);
        // No frame before the scan, two frames, a cut stream, no start of image.
        assert_eq!(jpeg_header(&chunk[..2]), None);
        assert_eq!(jpeg_header(&tables), None);
        let sof = baseline
            .windows(2)
            .position(|pair| pair == [0xFF, 0xC0])
            .unwrap();
        let mut twice = baseline[..sof + 13].to_vec();
        twice.extend_from_slice(&baseline[sof..]);
        assert_eq!(jpeg_header(&twice), None);
        assert_eq!(jpeg_header(&baseline[..sof + 4]), None);
        assert_eq!(jpeg_header(&baseline[2..]), None);
        // Fill bytes before a marker are read through.
        assert_eq!(
            jpeg_header(&jpeg_marked(&baseline, &[0xFF])),
            Some(grey(false))
        );
        // A frame of a coding the decoder does not read, or of other than 8 bits.
        for (at, value) in [(1, 0xC3), (1, 0xC9), (4, 12)] {
            let mut other = baseline.clone();
            other[sof + at] = value;
            assert_eq!(jpeg_header(&other), None, "{value:x}");
        }
        // Three components are read as three colours.
        let mut three = baseline[..sof + 9].to_vec();
        three.extend_from_slice(&[3, 1, 0x11, 0, 2, 0x11, 0, 3, 0x11, 0]);
        three[sof + 3] = 17;
        three.extend_from_slice(&baseline[sof + 13..]);
        let read = jpeg_header(&three).unwrap();
        assert_eq!((read.components, read.output), (3, 16 * 16 * 3));
        // An Adobe segment names four colours; the frame of three components that follows keeps
        // them for the output the reader asks for.
        let read = jpeg_header(&jpeg_marked(&three, &adobe(0))).unwrap();
        assert_eq!((read.components, read.output), (3, 16 * 16 * 4));
        // A frame of one component after an Adobe segment is grey whatever the segment names.
        for transform in [0, 1, 2] {
            let marked = jpeg_marked(&baseline, &adobe(transform));
            assert_eq!(jpeg_header(&marked), Some(grey(false)), "{transform}");
        }
        // An Adobe segment after such a frame names more colours than the frame has components.
        for transform in [0, 1, 2] {
            let marked = jpeg_marked_after_frame(&baseline, &adobe(transform));
            assert_eq!(jpeg_header(&marked), None, "{transform}");
        }
    }

    #[test]
    fn a_short_segment_the_decoder_reads_past_gives_the_frame_the_decoder_uses() {
        let small = hex(BASELINE_JPEG);
        let large = jpeg_naming(&small, 16384, 16384);
        // The decoder reads five bytes of an APP0 segment of length 6, one past its end: the 0xFF
        // of the next marker. It then looks for a marker inside the next segment, a comment that
        // holds a whole stream of a large frame, and reads that frame; the small frame after the
        // comment is the one a reader that keeps to the lengths finds.
        let mut chunk = vec![0xFF, 0xD8, 0xFF, 0xE0, 0x00, 0x06, 0, 0, 0, 0, 0xFF, 0xFE];
        chunk.extend_from_slice(&((2 + large.len() - 2) as u16).to_be_bytes());
        chunk.extend_from_slice(&large[2..]);
        chunk.extend_from_slice(&small[2..]);
        let read = jpeg_header(&chunk).unwrap();
        assert_eq!((read.width, read.height), (16384, 16384));
        assert_eq!(jpeg_chunk_bytes(&chunk, (16, 16), 1), None);
        let bytes = tiff_jpeg((16, 16), None, 16, &[chunk], None);
        // Refused before any pixel: the layout is read before the decode makes its buffers.
        assert!(tiff_layout(&bytes, LIMITS.max_bytes).is_none());
        let error = decode(&bytes, AppImageFormat::Tiff, LIMITS).unwrap_err();
        assert_eq!(error, ImageDecodeError::Unreadable);
    }

    #[test]
    fn a_jpeg_chunk_counts_its_copy_output_coefficients_and_rows() {
        let progressive = hex(PROGRESSIVE_JPEG);
        // 302 bytes copied and six times for metadata, 16 × 16 output, coefficients of
        // (16 + 31)², rows of 16 + 63 columns.
        let expected = 7 * 302 + 256 + 47 * 47 * 2 + 79 * JPEG_ROW_BYTES;
        assert_eq!(jpeg_chunk_bytes(&progressive, (16, 16), 1), Some(expected));
        // A baseline frame of one component keeps no coefficients of the whole chunk.
        let baseline = hex(BASELINE_JPEG);
        let expected = 7 * 375 + 256 + 79 * JPEG_ROW_BYTES;
        assert_eq!(jpeg_chunk_bytes(&baseline, (16, 16), 1), Some(expected));
        // An Adobe segment before the frame of one component adds its 16 bytes and no colour.
        let marked = jpeg_marked(&baseline, &adobe(2));
        let expected = 7 * (375 + 16) + 256 + 79 * JPEG_ROW_BYTES;
        assert_eq!(jpeg_chunk_bytes(&marked, (16, 16), 1), Some(expected));
        // A frame past the chunk, or of other than the chunk's samples, is refused.
        assert_eq!(jpeg_chunk_bytes(&baseline, (16, 15), 1), None);
        assert_eq!(jpeg_chunk_bytes(&baseline, (15, 16), 1), None);
        assert_eq!(jpeg_chunk_bytes(&baseline, (16, 16), 3), None);
    }

    #[test]
    fn jpeg_compressed_tiffs_are_decoded() {
        let baseline = hex(BASELINE_JPEG);
        let progressive = hex(PROGRESSIVE_JPEG);
        let (tables, chunk) = jpeg_split(&baseline);
        let tiles = vec![chunk; 4];
        let tiled = tiff_jpeg((32, 32), Some((16, 16)), 0, &tiles, Some(&tables));
        let baseline = tiff_jpeg((16, 16), None, 16, &[baseline], None);
        let progressive = tiff_jpeg((16, 16), None, 16, &[progressive], None);
        let cases = [
            ("baseline strip", 16, baseline),
            ("progressive strip", 16, progressive),
            ("tiles with tables", 32, tiled),
        ];
        for (name, size, bytes) in cases {
            let image = image_decode(bytes, AppImageFormat::Tiff, LIMITS).unwrap();
            assert_eq!((image.width(), image.height()), (size, size), "{name}");
            // Sample (x, y) is about 16 x + y (lossy): (15, 0) near 240, (0, 15) near 15.
            assert!(grey_at(&image, 15, 0).abs_diff(240) <= 16, "{name}");
            assert!(grey_at(&image, 0, 15).abs_diff(15) <= 16, "{name}");
        }
    }

    #[test]
    fn a_jpeg_chunk_whose_frame_is_past_its_chunk_is_unreadable() {
        let baseline = hex(BASELINE_JPEG);
        for (width, height) in [(16, 4096), (4096, 16), (16, 17)] {
            let named = jpeg_naming(&baseline, width, height);
            let bytes = tiff_jpeg((16, 16), None, 16, &[named], None);
            let error = decode(&bytes, AppImageFormat::Tiff, LIMITS).unwrap_err();
            assert_eq!(error, ImageDecodeError::Unreadable, "{width} x {height}");
        }
        // The last strip has only the rows left: 16 rows in strips of 12 leave 4.
        let first = jpeg_naming(&baseline, 16, 12);
        let fits = [first.clone(), jpeg_naming(&baseline, 16, 4)];
        let fits = tiff_jpeg((16, 16), None, 12, &fits, None);
        assert!(tiff_layout(&fits, LIMITS.max_bytes).is_some());
        let past = [first.clone(), first];
        let past = tiff_jpeg((16, 16), None, 12, &past, None);
        assert!(tiff_layout(&past, LIMITS.max_bytes).is_none());
    }

    #[test]
    fn a_jpeg_chunk_the_decoder_would_read_otherwise_is_unreadable() {
        let small = hex(BASELINE_JPEG);
        let large = jpeg_naming(&small, 16384, 16384);
        // The decoder reads a length after a restart: the first bytes of the next segment,
        // 0xFFE0, which take it past the small frame to the large one, past the chunk.
        let mut restart = vec![0xFF, 0xD8, 0xFF, 0xD0];
        restart.extend_from_slice(&small[2..]);
        restart.resize(4 + 0xFFE0, 0);
        restart.extend_from_slice(&large[2..]);
        // The decoder drops a zero after 0xFF and reads the large frame next, past the chunk.
        let mut stuffed = vec![0xFF, 0xD8, 0xFF, 0x00];
        stuffed.extend_from_slice(&large[2..]);
        stuffed.resize(4 + 0xFFE0, 0);
        stuffed.extend_from_slice(&small[2..]);
        let marked = |marker: u8| {
            let mut out = vec![0xFF, 0xD8, 0xFF, marker];
            out.extend_from_slice(&small[2..]);
            out
        };
        let cases = [
            ("restart", restart),
            ("zero", stuffed),
            ("0x01", marked(0x01)),
            ("second start", marked(0xD8)),
        ];
        for (name, chunk) in cases {
            let bytes = tiff_jpeg((16, 16), None, 16, &[chunk], None);
            // Refused before any pixel: the layout is read before the decode makes its buffers.
            assert!(tiff_layout(&bytes, LIMITS.max_bytes).is_none(), "{name}");
            let error = decode(&bytes, AppImageFormat::Tiff, LIMITS).unwrap_err();
            assert_eq!(error, ImageDecodeError::Unreadable, "{name}");
        }
    }

    #[test]
    fn the_metadata_of_a_jpeg_chunk_counts_toward_the_memory_limit() {
        let baseline = hex(BASELINE_JPEG);
        // An ICC profile segment of 60,000 bytes after the start of image.
        let profile = 60_000;
        let mut icc = vec![0xFF, 0xD8, 0xFF, 0xE2];
        icc.extend_from_slice(&((2 + 14 + profile) as u16).to_be_bytes());
        icc.extend_from_slice(b"ICC_PROFILE\0\x01\x01");
        icc.resize(icc.len() + profile, 0x55);
        icc.extend_from_slice(&baseline[2..]);
        let plain = tiff_jpeg((16, 16), None, 16, &[baseline], None);
        let profiled = tiff_jpeg((16, 16), None, 16, &[icc], None);
        // The segment in the file, in the reader's copy, and six times for the decoder.
        let segment = (4 + 14 + profile) as u64;
        let expected = needed(&plain) + (2 + JPEG_METADATA_COPIES) * segment;
        assert_eq!(needed(&profiled), expected);
        let tight = ImageLimits {
            max_bytes: expected - 1,
            ..LIMITS
        };
        assert_eq!(
            decode(&profiled, AppImageFormat::Tiff, tight).unwrap_err(),
            ImageDecodeError::TooLarge {
                width: 16,
                height: 16,
                excess: ImageExcess::Memory
            }
        );
        let exact = ImageLimits {
            max_bytes: expected,
            ..LIMITS
        };
        assert!(decode(&profiled, AppImageFormat::Tiff, exact).is_ok());
    }

    #[test]
    fn many_short_metadata_segments_count_toward_the_memory_limit() {
        let baseline = hex(BASELINE_JPEG);
        // A thousand ICC profile segments of one byte of profile, 19 bytes each: the decoder
        // keeps a list entry for each.
        let segments = 1000;
        let mut icc = vec![0xFF, 0xD8];
        for _ in 0..segments {
            icc.extend_from_slice(b"\xFF\xE2\x00\x11ICC_PROFILE\0\x01\x01\x55");
        }
        icc.extend_from_slice(&baseline[2..]);
        let stream = icc.len() as u64;
        let plain = tiff_jpeg((16, 16), None, 16, &[baseline], None);
        let listed = tiff_jpeg((16, 16), None, 16, &[icc], None);
        // The segments in the file, in the reader's copy, and six times for the decoder.
        let expected = needed(&plain) + (2 + JPEG_METADATA_COPIES) * 19 * segments;
        assert_eq!(needed(&listed), expected);
        let refused = ImageDecodeError::TooLarge {
            width: 16,
            height: 16,
            excess: ImageExcess::Memory,
        };
        let within = |max_bytes| ImageLimits {
            max_bytes,
            ..LIMITS
        };
        let tight = decode(&listed, AppImageFormat::Tiff, within(expected - 1));
        assert_eq!(tight.unwrap_err(), refused);
        assert!(decode(&listed, AppImageFormat::Tiff, within(expected)).is_ok());
        // A stream that with the file is alone past the limit is refused for its memory before
        // its headers are read: here they are not a JPEG's.
        let broken = tiff_jpeg((16, 16), None, 16, &[vec![0x55; stream as usize]], None);
        let alone = broken.len() as u64 + (1 + JPEG_METADATA_COPIES) * stream;
        let small = decode(&broken, AppImageFormat::Tiff, within(alone - 1));
        assert_eq!(small.unwrap_err(), refused);
        let error = decode(&broken, AppImageFormat::Tiff, LIMITS).unwrap_err();
        assert_eq!(error, ImageDecodeError::Unreadable);
    }

    /// A 16 × 16 RGB TIFF of three planes, each a strip of one JPEG of one component.
    fn tiff_planar(planes: &[Vec<u8>; 3]) -> Vec<u8> {
        let mut offsets = Vec::new();
        let mut lengths = Vec::new();
        let mut data = Vec::new();
        for plane in planes {
            offsets.push(data.len() as u32);
            lengths.push(plane.len() as u32);
            data.extend_from_slice(plane);
        }
        let entries = vec![
            (256, 4, vec![16]),
            (257, 4, vec![16]),
            (258, 3, vec![8, 8, 8]),
            (259, 3, vec![7]),
            (262, 3, vec![2]),
            (273, 4, offsets),
            (277, 3, vec![3]),
            (278, 4, vec![16]),
            (279, 4, lengths),
            (284, 3, vec![2]),
        ];
        tiff_file(&entries, &data)
    }

    /// Checks the pixels of [`tiff_planar`] of a red and a blue plane of samples about 16 x + y
    /// and a green one of about 255 − (16 x + y).
    fn assert_planar_pixels(image: &DecodedImage) {
        assert_eq!((image.width(), image.height()), (16, 16));
        let near = |x: u32, y: u32, rgb: [u8; 3]| {
            let row = image.argb_rows(y, 1);
            let pixel = &row[x as usize * 4 + 1..x as usize * 4 + 4];
            for (sample, expected) in pixel.iter().zip(rgb) {
                assert!(sample.abs_diff(expected) <= 16, "({x}, {y}) {pixel:?}");
            }
        };
        near(15, 0, [240, 15, 240]);
        near(0, 15, [15, 240, 15]);
    }

    #[test]
    fn a_planar_rgb_jpeg_tiff_is_decoded() {
        let planes = [hex(BASELINE_JPEG), hex(INVERTED_JPEG), hex(BASELINE_JPEG)];
        let bytes = tiff_planar(&planes);
        let image = image_decode(bytes, AppImageFormat::Tiff, LIMITS).unwrap();
        assert_planar_pixels(&image);
    }

    #[test]
    fn a_plane_with_an_adobe_segment_before_its_frame_is_one_component() {
        let plain = [hex(BASELINE_JPEG), hex(INVERTED_JPEG), hex(BASELINE_JPEG)];
        let marked = plain.clone().map(|plane| jpeg_marked(&plane, &adobe(1)));
        let plain = tiff_planar(&plain);
        let marked = tiff_planar(&marked);
        // Each plane is 16 bytes longer, three times in the file; the largest chunk is 16 bytes
        // longer in the reader's copy and for the decoder's metadata. No colour is added.
        let expected = needed(&plain) + 3 * 16 + (1 + JPEG_METADATA_COPIES) * 16;
        assert_eq!(needed(&marked), expected);
        let image = image_decode(marked, AppImageFormat::Tiff, LIMITS).unwrap();
        assert_planar_pixels(&image);
    }

    #[test]
    fn a_chunk_whose_colours_are_more_than_its_components_is_unreadable() {
        // A progressive frame of one component, then an Adobe segment naming YCCK: the decoder
        // reads three components where the frame has one.
        let chunk = jpeg_marked_after_frame(&hex(PROGRESSIVE_JPEG), &adobe(2));
        assert_eq!(jpeg_header(&chunk), None);
        let bytes = tiff_jpeg((16, 16), None, 16, std::slice::from_ref(&chunk), None);
        assert!(tiff_layout(&bytes, LIMITS.max_bytes).is_none());
        let error = decode(&bytes, AppImageFormat::Tiff, LIMITS).unwrap_err();
        assert_eq!(error, ImageDecodeError::Unreadable);
        // Decoded the way the TIFF reader has it decoded, without that check: an error or a
        // panic, either given as unreadable bytes.
        let decoded = unwound(|| {
            let mut decoder = JpegDecoder::new(ZCursor::new(&chunk[..]));
            let unreadable = |_| ImageDecodeError::Unreadable;
            decoder.decode_headers().map_err(unreadable)?;
            let colours = decoder.input_colorspace().unwrap();
            decoder.set_options(DecoderOptions::default().jpeg_set_out_colorspace(colours));
            decoder.decode().map_err(unreadable)
        });
        assert_eq!(decoded, Err(ImageDecodeError::Unreadable));
    }

    #[test]
    fn a_panic_of_a_decoder_is_given_as_unreadable_bytes() {
        let caught = unwound(|| -> Result<(), ImageDecodeError> { panic!("a decoder's panic") });
        assert_eq!(caught, Err(ImageDecodeError::Unreadable));
    }

    #[test]
    fn a_jpeg_compressed_tiff_past_the_memory_limit_is_refused() {
        let bytes = tiff_jpeg((16, 16), None, 16, &[hex(BASELINE_JPEG)], None);
        let input = bytes.len() as u64;
        // Reading: the reader's buffer and the output (256 each), the tables (one strip, nine
        // directory entries), the codec, and the JPEG chunk ([`jpeg_chunk_bytes`]).
        let chunk = 7 * 375 + 256 + 79 * JPEG_ROW_BYTES;
        let tables = 16 + 9 * DIRECTORY_ENTRY_BYTES;
        let expected = input + 512 + tables + 1024 * 1024 + chunk;
        assert_eq!(needed(&bytes), expected);
        let tight = ImageLimits {
            max_bytes: expected - 1,
            ..LIMITS
        };
        assert_eq!(
            decode(&bytes, AppImageFormat::Tiff, tight).unwrap_err(),
            ImageDecodeError::TooLarge {
                width: 16,
                height: 16,
                excess: ImageExcess::Memory
            }
        );
        let exact = ImageLimits {
            max_bytes: expected,
            ..LIMITS
        };
        assert!(decode(&bytes, AppImageFormat::Tiff, exact).is_ok());
    }

    #[test]
    fn the_output_size_keeps_the_shape_within_the_pixels() {
        let max = 100 * 1024 * 1024 / 4;
        assert_eq!(output_size(5000, 5000, max), (5000, 5000));
        assert_eq!(output_size(8192, 1, max), (8192, 1));
        for (width, height) in [
            (6400u32, 6250u32),
            (8192, 4882),
            (5200, 5200),
            (8192, 8192),
            (5121, 5121),
        ] {
            let (w, h) = output_size(width, height, max);
            assert!(
                u64::from(w) * u64::from(h) <= max,
                "{width}x{height} -> {w}x{h}"
            );
            assert!(
                u64::from(w + 1) * u64::from(h + 1) > max,
                "{width}x{height} -> {w}x{h}"
            );
            let shape = f64::from(width) / f64::from(height);
            let kept = f64::from(w) / f64::from(h);
            assert!(
                (kept / shape - 1.0).abs() < 0.01 || h <= 2,
                "{width}x{height} -> {w}x{h}"
            );
        }
        assert_eq!(output_size(10, 10, 0), (1, 1));
        assert_eq!(output_size(1, 10, 3), (1, 3));
    }
}

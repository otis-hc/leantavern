//! Images from outside (a server's reply, an uploaded file, a card's avatar) are decoded here and
//! re-encoded as plain PNGs holding only IHDR, IDAT and IEND: no metadata survives, and what's
//! stored is this encoder's output, never the original file. The app is handed raw pixels
//! ([`pixels`]), so Android's own image decoders never see stored data.

use crate::error::{Error, Result};
use image::codecs::png::PngEncoder;
use image::imageops::FilterType;
use image::{DynamicImage, ExtendedColorType, ImageEncoder, ImageFormat, ImageReader, Limits};
use serde::Deserialize;
use std::cell::Cell;
use std::io::Cursor;
use std::panic::{AssertUnwindSafe, catch_unwind};

/// The largest encoded image taken in.
pub(crate) const MAX_ENCODED: usize = 16 << 20;
const MAX_SIDE: u32 = 8192;
const MAX_PIXELS: u64 = 24_000_000;
/// What a decoder may allocate: 8-bit RGBA at [`MAX_PIXELS`], so deeper images must be smaller.
/// Scaling and re-encoding copy the pixels too, and the process mustn't grow past what a phone
/// lets it keep.
const MAX_ALLOC: u64 = 4 * MAX_PIXELS;
/// Larger images are scaled down to this before they're stored.
const STORED_SIDE: u32 = 4096;
/// Thumbnails are squares, center-cropped, as the gallery and avatars show them.
const THUMB_SIDE: u32 = 256;
/// The most [`pixels`] hands out on its longer side.
pub(crate) const VIEW_SIDE: u32 = 2048;
/// The avatar size of character cards.
const AVATAR: (u32, u32) = (512, 768);

thread_local! {
    /// Set while an untrusted image is decoded on this thread ([`contained`]).
    static DECODING: Cell<bool> = const { Cell::new(false) };
}

/// Whether the panic in progress is an image decoder's, which [`contained`] turns into an error.
pub(crate) fn decoding() -> bool {
    DECODING.get()
}

/// An image made safe to keep and show.
pub(crate) struct Clean {
    pub(crate) png: Vec<u8>,
    pub(crate) thumb: Vec<u8>,
    pub(crate) width: u32,
    pub(crate) height: u32,
}

/// A rectangle in the source image's pixels.
#[derive(Debug, Clone, Copy, Deserialize)]
pub(crate) struct Crop {
    pub(crate) x: u32,
    pub(crate) y: u32,
    pub(crate) width: u32,
    pub(crate) height: u32,
}

/// Decodes an untrusted PNG, JPEG or WebP within the limits and re-encodes it.
pub(crate) fn sanitize(bytes: &[u8]) -> Result<Clean> {
    let mut image = decode(bytes)?;
    if image.width().max(image.height()) > STORED_SIDE {
        image = image.thumbnail(STORED_SIDE, STORED_SIDE);
    }
    clean(&image)
}

/// `crop` of a stored image, filled into the avatar size.
pub(crate) fn avatar(png: &[u8], crop: Crop) -> Result<Clean> {
    let image = decode(png)?;
    let inside = |at: u32, len: u32, side: u32| {
        len > 0 && at.checked_add(len).is_some_and(|end| end <= side)
    };
    if !inside(crop.x, crop.width, image.width()) || !inside(crop.y, crop.height, image.height()) {
        return Err(Error::Invalid("the crop is outside the image".into()));
    }
    let (width, height) = AVATAR;
    clean(
        &image
            .crop_imm(crop.x, crop.y, crop.width, crop.height)
            .resize_to_fill(width, height, FilterType::Lanczos3),
    )
}

/// A stored image as `[width: u32 BE][height: u32 BE][premultiplied RGBA8...]`, scaled down to
/// fit `max_side` (at most [`VIEW_SIDE`]): what an Android `Bitmap` copies in as is.
pub(crate) fn pixels(png: &[u8], max_side: u32) -> Result<Vec<u8>> {
    let mut image = decode(png)?;
    let side = max_side.clamp(1, VIEW_SIDE);
    if image.width().max(image.height()) > side {
        image = image.thumbnail(side, side);
    }
    let mut rgba = image.into_rgba8();
    for [r, g, b, a] in rgba.as_chunks_mut::<4>().0 {
        for c in [r, g, b] {
            *c = premultiply(*c, *a);
        }
    }
    let mut out = Vec::with_capacity(rgba.len().saturating_add(8));
    out.extend_from_slice(&rgba.width().to_be_bytes());
    out.extend_from_slice(&rgba.height().to_be_bytes());
    out.extend_from_slice(&rgba);
    Ok(out)
}

fn premultiply(c: u8, a: u8) -> u8 {
    let rounded = u16::from(c)
        .saturating_mul(u16::from(a))
        .saturating_add(127)
        / 255;
    u8::try_from(rounded).unwrap_or(u8::MAX)
}

/// The size is checked from the header before anything is decoded, so a small file claiming a
/// huge image is refused without allocating for it.
fn decode(bytes: &[u8]) -> Result<DynamicImage> {
    if bytes.len() > MAX_ENCODED {
        return Err(Error::Invalid("images are limited to 16 MiB".into()));
    }
    let format = image::guess_format(bytes).map_err(|_| Error::Invalid("not an image".into()))?;
    if !matches!(
        format,
        ImageFormat::Png | ImageFormat::Jpeg | ImageFormat::WebP
    ) {
        return Err(Error::Invalid(
            "only PNG, JPEG and WebP images are accepted".into(),
        ));
    }
    let reader = || ImageReader::with_format(Cursor::new(bytes), format);
    contained(|| {
        let (width, height) = reader().into_dimensions().map_err(|e| bad(&e))?;
        if width == 0
            || height == 0
            || width.max(height) > MAX_SIDE
            || u64::from(width).saturating_mul(u64::from(height)) > MAX_PIXELS
        {
            return Err(Error::Invalid(format!(
                "the image is too large ({width}×{height}): at most {MAX_SIDE} pixels a side and 24 megapixels"
            )));
        }
        let mut limits = Limits::default();
        limits.max_image_width = Some(MAX_SIDE);
        limits.max_image_height = Some(MAX_SIDE);
        limits.max_alloc = Some(MAX_ALLOC);
        let mut decoder = reader();
        decoder.limits(limits);
        decoder.decode().map_err(|e| bad(&e))
    })
}

/// Runs a decoder over untrusted bytes: a bug it hits there (a panic) refuses the file rather than
/// ending the process. What it built is dropped, so nothing half-made is used.
fn contained<T>(decode: impl FnOnce() -> Result<T>) -> Result<T> {
    DECODING.set(true);
    let result = catch_unwind(AssertUnwindSafe(decode));
    DECODING.set(false);
    result.unwrap_or_else(|_| Err(Error::Invalid("bad image: its decoder failed".into())))
}

fn bad(e: &image::ImageError) -> Error {
    Error::Invalid(format!("bad image: {e}"))
}

fn clean(image: &DynamicImage) -> Result<Clean> {
    let thumb = image.resize_to_fill(THUMB_SIDE, THUMB_SIDE, FilterType::Triangle);
    Ok(Clean {
        png: encode(image)?,
        thumb: encode(&thumb)?,
        width: image.width(),
        height: image.height(),
    })
}

/// RGB when every pixel is opaque, RGBA otherwise; nothing but the pixels is written.
fn encode(image: &DynamicImage) -> Result<Vec<u8>> {
    let rgba = image.to_rgba8();
    let (width, height) = rgba.dimensions();
    let opaque = rgba.pixels().all(|p| p.0[3] == u8::MAX);
    let mut png = Vec::new();
    let encoder = PngEncoder::new(&mut png);
    if opaque {
        let rgb = DynamicImage::ImageRgba8(rgba).into_rgb8();
        encoder.write_image(&rgb, width, height, ExtendedColorType::Rgb8)
    } else {
        encoder.write_image(&rgba, width, height, ExtendedColorType::Rgba8)
    }
    .map_err(|e| bad(&e))?;
    Ok(png)
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::transfer::{PNG_SIGNATURE, png_chunk, write_chunk};
    use image::codecs::jpeg::JpegEncoder;
    use image::{Rgba, RgbaImage};
    use rand::RngExt;

    fn random_image(rng: &mut impl rand::Rng) -> RgbaImage {
        let (w, h) = (rng.random_range(1..80), rng.random_range(1..80));
        RgbaImage::from_fn(w, h, |_, _| Rgba(rng.random()))
    }

    fn noise(rng: &mut impl rand::Rng) -> Vec<u8> {
        (0..rng.random_range(16..512))
            .map(|_| rng.random())
            .collect()
    }

    fn chunks(png: &[u8]) -> Vec<String> {
        assert!(png.starts_with(PNG_SIGNATURE));
        let mut at = PNG_SIGNATURE.len();
        let mut kinds = Vec::new();
        while let Some(chunk) = png_chunk(png, at).unwrap() {
            kinds.push(String::from_utf8_lossy(chunk.kind).into_owned());
            at = chunk.end;
        }
        kinds
    }

    /// `png` with each chunk passed through `edit`, which may write others before it.
    fn rewrite(png: &[u8], mut edit: impl FnMut(&[u8], &[u8], &mut Vec<u8>)) -> Vec<u8> {
        let mut out = PNG_SIGNATURE.to_vec();
        let mut at = PNG_SIGNATURE.len();
        while let Some(chunk) = png_chunk(png, at).unwrap() {
            edit(chunk.kind, chunk.data, &mut out);
            at = chunk.end;
        }
        out
    }

    #[test]
    fn nothing_but_pixels_survives() {
        let mut rng = rand::rng();
        let original = random_image(&mut rng);
        let (w, h) = original.dimensions();

        let mut png = Vec::new();
        let mut encoder = PngEncoder::new(&mut png);
        encoder.set_icc_profile(noise(&mut rng)).unwrap();
        encoder.set_exif_metadata(noise(&mut rng)).unwrap();
        encoder
            .write_image(&original, w, h, ExtendedColorType::Rgba8)
            .unwrap();
        let tagged = rewrite(&png, |kind, data, out| {
            if kind == b"IEND" {
                for extra in [*b"tEXt", *b"iTXt", *b"tIME", *b"caBX"] {
                    write_chunk(out, extra, &noise(&mut rand::rng())).unwrap();
                }
            }
            write_chunk(out, kind.try_into().unwrap(), data).unwrap();
        });
        assert!(chunks(&tagged).iter().any(|k| k == "eXIf"));

        let mut jpeg = Vec::new();
        let mut encoder = JpegEncoder::new_with_quality(&mut jpeg, 90);
        encoder.set_exif_metadata(noise(&mut rng)).unwrap();
        let rgb = DynamicImage::ImageRgba8(original.clone()).into_rgb8();
        encoder
            .write_image(&rgb, w, h, ExtendedColorType::Rgb8)
            .unwrap();
        // A C2PA manifest's segment (APP11) right after SOI.
        let manifest = noise(&mut rng);
        let length = u16::try_from(manifest.len() + 2).unwrap().to_be_bytes();
        let (soi, rest) = jpeg.split_at(2);
        let jpeg = [soi, &[0xFF, 0xEB], &length, &manifest, rest].concat();

        for (input, exact) in [(tagged, true), (jpeg, false)] {
            let clean = sanitize(&input).unwrap();
            for png in [&clean.png, &clean.thumb] {
                let kinds = chunks(png);
                assert_eq!(kinds.first().map(String::as_str), Some("IHDR"));
                assert_eq!(kinds.last().map(String::as_str), Some("IEND"));
                assert!(
                    kinds
                        .iter()
                        .all(|k| ["IHDR", "IDAT", "IEND"].contains(&k.as_str()))
                );
            }
            assert_eq!((clean.width, clean.height), (w, h));
            if exact {
                let decoded = image::load_from_memory(&clean.png).unwrap().into_rgba8();
                assert_eq!(decoded, original);
            }
            let shown = pixels(&clean.png, VIEW_SIDE).unwrap();
            let (size, rgba) = shown.split_at(8);
            assert_eq!(size, [w.to_be_bytes(), h.to_be_bytes()].concat());
            assert_eq!(rgba.len(), 4 * usize::try_from(w * h).unwrap());
        }
    }

    #[test]
    fn hostile_files_are_refused() {
        let mut rng = rand::rng();
        let image = random_image(&mut rng);
        let mut png = Vec::new();
        PngEncoder::new(&mut png)
            .write_image(
                &image,
                image.width(),
                image.height(),
                ExtendedColorType::Rgba8,
            )
            .unwrap();
        // Claims a size past the limits: too long a side, or too many pixels within them.
        let claimed = if rng.random() {
            (rng.random_range(MAX_SIDE + 1..1 << 20), 1)
        } else {
            (
                rng.random_range(5000..=MAX_SIDE),
                rng.random_range(5000..=MAX_SIDE),
            )
        };
        let bomb = rewrite(&png, |kind, data, out| {
            let data = if kind == b"IHDR" {
                let (width, height) = (claimed.0.to_be_bytes(), claimed.1.to_be_bytes());
                [width.as_slice(), &height, data.split_at(8).1].concat()
            } else {
                data.to_vec()
            };
            write_chunk(out, kind.try_into().unwrap(), &data).unwrap();
        });
        let truncated = png.split_at(png.len() / 2).0.to_vec();
        let gif = [b"GIF89a".as_slice(), &noise(&mut rng)].concat();

        for hostile in [noise(&mut rng), truncated, gif, bomb] {
            assert!(sanitize(&hostile).is_err());
        }
        let crashed = contained(|| -> Result<()> { panic!("decoder bug") });
        assert!(crashed.is_err() && !decoding());
    }

    #[test]
    fn an_avatar_is_cut_from_inside_the_image() {
        let mut rng = rand::rng();
        let image = random_image(&mut rng);
        let (w, h) = image.dimensions();
        let png = sanitize(&{
            let mut png = Vec::new();
            PngEncoder::new(&mut png)
                .write_image(&image, w, h, ExtendedColorType::Rgba8)
                .unwrap();
            png
        })
        .unwrap()
        .png;
        let x = rng.random_range(0..w);
        let y = rng.random_range(0..h);
        let inside = Crop {
            x,
            y,
            width: rng.random_range(1..=w - x),
            height: rng.random_range(1..=h - y),
        };
        let cut = avatar(&png, inside).unwrap();
        assert_eq!((cut.width, cut.height), AVATAR);

        let past = Crop {
            width: w - x + 1,
            ..inside
        };
        assert!(avatar(&png, past).is_err());
    }
}

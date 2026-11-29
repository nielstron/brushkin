"""Independent displayed-page references for ordinary corpus documents and mobile images."""

from __future__ import annotations

from collections.abc import Iterator
import gzip
from io import BytesIO
import math
from pathlib import Path
import re
import subprocess
from tempfile import TemporaryDirectory
import xml.etree.ElementTree as ET

import numpy as np
import tifffile
from PIL import Image, ImageCms, ImageOps

MAX_PIXELS = 40_000_000
MAX_DIM = 8192
MAX_PAGES = 30
SRGB = ImageCms.createProfile("sRGB")
TRANSPOSE = {
    2: Image.Transpose.FLIP_LEFT_RIGHT,
    3: Image.Transpose.ROTATE_180,
    4: Image.Transpose.FLIP_TOP_BOTTOM,
    5: Image.Transpose.TRANSPOSE,
    6: Image.Transpose.ROTATE_270,
    7: Image.Transpose.TRANSVERSE,
    8: Image.Transpose.ROTATE_90,
}


def srgb(im: Image.Image, icc: bytes | None = None) -> Image.Image:
    """Convert calibrated channels; retain alpha separately from color conversion."""
    icc = icc if icc is not None else im.info.get("icc_profile")
    rgba = im.convert("RGBA")
    if not icc:
        if im.mode == "LAB":
            # Avoid the coarse four-dimensional/three-dimensional optimization LUT.
            # LCMS exact PCS transfer preserves neutral endpoints and source chroma.
            lab = ImageCms.profileToProfile(
                im,
                ImageCms.createProfile("LAB"),
                SRGB,
                outputMode="RGB",
                flags=ImageCms.Flags.NOOPTIMIZE,
            )
            return lab.convert("RGBA")
        return rgba
    try:
        profile = ImageCms.ImageCmsProfile(BytesIO(icc))
    except (OSError, ValueError, ImageCms.PyCMSError):
        return rgba  # Unusable optional profile, raster still readable.
    space = profile.profile.xcolor_space.strip()
    mode = {"GRAY": "L", "RGB": "RGB", "CMYK": "CMYK", "Lab": "LAB"}.get(space)
    if mode is None or (space == "CMYK" and im.mode != "CMYK"):
        return rgba
    calibrated = ImageCms.profileToProfile(im.convert(mode), profile, SRGB, outputMode="RGB")
    calibrated.putalpha(rgba.getchannel("A"))
    return calibrated


def display_integer(arr, bits, signed):
    low = -(1 << (bits - 1)) if signed else 0
    peak = (1 << bits) - 1
    return np.rint(np.clip((arr.astype(np.float64) - low) / peak, 0, 1) * 255).astype("uint8")


def array_page(page):
    # Additional reference for valid TIFF sample encodings Pillow's reader cannot display.
    a = page.asarray(maxworkers=1)
    # Omitted tag 262 has no TIFF-defined default. This comparison uses the
    # libtiff convention for grayscale non-fax images, including floating point.
    photo = tifffile.PHOTOMETRIC(int(page.photometric)).name if 262 in page.tags else "MINISBLACK"
    bits = int(page.bitspersample)
    if page.planarconfig == 2 and a.ndim == 3:
        a = np.moveaxis(a, 0, -1)
    if a.dtype.kind == "f":
        channel = np.rint(np.clip(a, 0.0, 1.0) * 255).astype("uint8")
    elif a.dtype == np.uint8 and bits == 8:
        channel = a
    else:
        channel = display_integer(a, bits, a.dtype.kind == "i")
    if photo in {"MINISBLACK", "MINISWHITE"} and channel.ndim == 3:
        meaningful_alpha = next(
            (i + 1 for i, extra in enumerate(page.extrasamples) if int(extra) in (1, 2)), None
        )
        channel = (
            channel[..., [0, meaningful_alpha]] if meaningful_alpha is not None else channel[..., 0]
        )
    if photo == "MINISWHITE":
        channel = channel.copy()
        if channel.ndim == 3:
            channel[..., 0] = 255 - channel[..., 0]
        else:
            channel = 255 - channel
    if photo == "PALETTE":
        palette = np.asarray(page.colormap)
        channel = np.moveaxis((palette[:, a].astype("uint32") + 128) // 257, 0, -1).astype("uint8")
    if photo in {"CIELAB", "ICCLAB"}:
        if photo == "ICCLAB":
            channel = channel.copy()
            channel[..., 1:3] ^= 128
        return Image.frombytes(
            "LAB", (channel.shape[1], channel.shape[0]), channel[..., :3].tobytes()
        )
    if photo == "SEPARATED":
        return Image.frombytes(
            "CMYK", (channel.shape[1], channel.shape[0]), channel[..., :4].tobytes()
        )
    if photo not in {"RGB", "MINISWHITE", "MINISBLACK", "PALETTE"}:
        raise NotImplementedError(f"no independent rendering for TIFF {photo}")
    return Image.fromarray(channel)


def tiff_frames(path):
    with tifffile.TiffFile(path) as tf:
        pages = []
        for page in tf.pages:
            if int(page.subfiletype or 0) & 5:
                continue  # reduced image and transparency-mask directories are not document pages
            pages.append(page)
            if len(pages) == MAX_PAGES:
                break
        if not pages:
            raise ValueError("TIFF has no displayable pages")
        sizes = [(p.imagewidth, p.imagelength) for p in pages]
        cap = min(
            1.0,
            *(
                min(MAX_DIM / max(w, h), math.sqrt((MAX_PIXELS // len(pages)) / (w * h)))
                for w, h in sizes
            ),
        )
        for page, (w, h) in zip(pages, sizes):
            if w * h > 64_000_000:
                raise NotImplementedError(
                    "TIFF page exceeds independent host comparison memory budget"
                )
            icc = page.tags.get(34675)
            associated = (
                page.photometric == tifffile.PHOTOMETRIC.RGB
                and page.bitspersample == 16
                and page.extrasamples == (tifffile.EXTRASAMPLE.ASSOCALPHA,)
            )
            try:
                if associated or 262 not in page.tags:
                    raise NotImplementedError("interpret associated or underspecified raw samples")
                with Image.open(path) as pil:
                    pil.seek(page.index)
                    pil.load()  # Pillow applies tag 274 once, including reflected orientations.
                    if (
                        int(page.sampleformat) in (2, 3)
                        or pil.mode.startswith("I;16")
                        or pil.mode in ("I", "F")
                    ):
                        # Pillow's generic .convert() clamps integer data at 255, losing midtones.
                        raise NotImplementedError("normalize TIFF's declared sample range")
                    result = srgb(pil, icc.value if icc else None)
            except (OSError, SyntaxError, NotImplementedError, ValueError, KeyError):
                if associated:
                    values = page.asarray(maxworkers=1).astype(np.uint32)
                    if page.planarconfig == 2:
                        values = np.moveaxis(values, 0, -1)
                    # These samples are already premultiplied. Round the stored 16-bit
                    # channels directly to the 8-bit display surface before unassociation.
                    channels = (values + 128) // 257
                    alpha = channels[..., 3:]
                    channels[..., :3] = np.minimum(
                        255, (channels[..., :3] * 255 + alpha // 2) // np.maximum(1, alpha)
                    )
                    base = Image.fromarray(channels.astype(np.uint8))
                else:
                    base = array_page(page)
                orientation = int(page.tags[274].value) if 274 in page.tags else 1
                if orientation in TRANSPOSE:
                    base = base.transpose(TRANSPOSE[orientation])
                result = srgb(base, icc.value if icc else None)
            target_w, target_h = max(1, int(w * cap + 0.5)), max(1, int(h * cap + 0.5))
            factor = 1
            while (
                max(w // factor, h // factor) > max(target_w, target_h)
                or (w // factor) * (h // factor) > target_w * target_h
            ):
                factor += 1
            if factor > 1:
                ow, oh = max(1, result.width // factor), max(1, result.height // factor)
                result = result.crop((0, 0, ow * factor, oh * factor)).resize(
                    (ow, oh), Image.Resampling.BOX
                )
            yield result, None


def avif_frame(path):
    # libavif reports the primary item's irot/imir as a single orientation value.
    # Pillow getexif() synthesizes a value from XMP-only archival metadata as well,
    # even when the container has no display transform.
    with Image.open(path) as im:
        orientation = im._decoder.get_info()[5]
        upright = im.transpose(TRANSPOSE[orientation]) if orientation in TRANSPOSE else im
        return srgb(upright)


def heif_frame(path):
    # macOS ImageIO decodes HEVC/HEIF and honors its item transformations.
    with TemporaryDirectory() as directory:
        png = Path(directory) / "decoded.png"
        subprocess.run(
            ["sips", "-s", "format", "png", str(path), "--out", str(png)],
            check=True,
            capture_output=True,
            timeout=20,
        )
        with Image.open(png) as im:
            return srgb(ImageOps.exif_transpose(im))


def css_pixels(value):
    if not value or value.endswith("%"):
        return None
    m = re.fullmatch(r"\s*([-+.\dEe]+)(px|in|mm|cm|pt|pc)?\s*", value)
    if not m:
        return None
    return (
        float(m[1])
        * {None: 1, "px": 1, "in": 96, "mm": 96 / 25.4, "cm": 96 / 2.54, "pt": 96 / 72, "pc": 16}[
            m[2]
        ]
    )


def svg_frame(path):
    data = path.read_bytes()
    if data[:2] == b"\x1f\x8b":
        data = gzip.decompress(data)
    root = ET.fromstring(data)
    w, h = (css_pixels(root.get(dim)) for dim in ("width", "height"))
    if root.get("viewBox"):
        _, _, bw, bh = map(float, root.get("viewBox").replace(",", " ").split())
        if not w and not h:
            w, h = bw, bh
        elif not w:
            w = h * bw / bh
        elif not h:
            h = w * bh / bw
    if not w or not h:
        w, h = 512, 512
    scale = min(max(1.0, 1024 / max(w, h)), MAX_DIM / max(w, h), math.sqrt(MAX_PIXELS / (w * h)))
    ow, oh = max(1, int(w * scale + 0.5)), max(1, int(h * scale + 0.5))
    rendered = subprocess.run(
        ["rsvg-convert", "--width", str(ow), "--height", str(oh)],
        input=data,
        capture_output=True,
        check=True,
        timeout=20,
    )
    with Image.open(BytesIO(rendered.stdout)) as im:
        return im.convert("RGBA")


def pdf_frames(path):
    size_re = r"Page\s+\d+ size:\s+([.0-9]+) x ([.0-9]+) pts"
    info = subprocess.run(
        ["pdfinfo", "-f", "1", "-l", str(MAX_PAGES), str(path)],
        capture_output=True,
        text=True,
        check=True,
        timeout=12,
    )
    sizes = [
        (round(float(w) * 150 / 72), round(float(h) * 150 / 72))
        for w, h in re.findall(size_re, info.stdout)
    ]
    if not sizes:
        raise ValueError("no PDF pages reported by independent reader")
    cap = min(
        1.0,
        *(
            min(MAX_DIM / max(w, h), math.sqrt((MAX_PIXELS // len(sizes)) / (w * h)))
            for w, h in sizes
        ),
    )
    with TemporaryDirectory() as directory:
        prefix = Path(directory) / "page"
        for i, (w, h) in enumerate(sizes, 1):
            subprocess.run(
                [
                    "pdftoppm",
                    "-f",
                    str(i),
                    "-l",
                    str(i),
                    "-singlefile",
                    "-scale-to-x",
                    str(max(1, round(w * cap))),
                    "-scale-to-y",
                    str(max(1, round(h * cap))),
                    "-png",
                    str(path),
                    str(prefix),
                ],
                capture_output=True,
                check=True,
                timeout=20,
            )
            with Image.open(prefix.with_suffix(".png")) as im:
                yield im.convert("RGBA"), None


def frames(path, fmt) -> Iterator[tuple[Image.Image, None]]:
    path = Path(path)
    fmt = fmt.upper()
    if fmt in {"TIFF", "TIF", "BIGTIFF"}:
        yield from tiff_frames(path)
    elif fmt == "AVIF":
        yield avif_frame(path), None
    elif fmt in {"HEIF", "HEIC"}:
        yield heif_frame(path), None
    elif fmt in {"SVG", "SVGZ"}:
        yield svg_frame(path), None
    elif fmt == "PDF":
        yield from pdf_frames(path)
    else:
        raise NotImplementedError(f"no corpus document reference for {fmt}")

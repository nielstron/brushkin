"""Independent static PNG/JPEG display oracle. It never uses Android/Skia or Brushkin.

PNG/APNG uses the PNG default (IDAT) picture; Brushkin advertises animated GIF/WebP.
All orientation tags are applied after converting to straight 8-bit sRGB + alpha.
"""

from __future__ import annotations
import ctypes as C
import ctypes.util
from functools import lru_cache
from io import BytesIO
import itertools
from pathlib import Path
import struct
import subprocess
import warnings

import numpy as np
from PIL import Image, ImageCms
import png


def _orientation(im):
    try:
        orientation = im.getexif().get(274, 1)
        return orientation if isinstance(orientation, int) else 1
    except (OSError, TypeError, ValueError, IndexError, SyntaxError, struct.error):
        return 1


_OP = {
    2: Image.Transpose.FLIP_LEFT_RIGHT,
    3: Image.Transpose.ROTATE_180,
    4: Image.Transpose.FLIP_TOP_BOTTOM,
    5: Image.Transpose.TRANSPOSE,
    6: Image.Transpose.ROTATE_270,
    7: Image.Transpose.TRANSVERSE,
    8: Image.Transpose.ROTATE_90,
}


def _oriented(im, orientation):
    return im.transpose(_OP[orientation]) if orientation in _OP else im


def _png_source(path):
    """Expose the default IDAT image to both reference decoders, including for APNG.

    Animation control chunks never change the PNG fallback picture. Pillow's APNG
    parser may otherwise reject a usable fallback on an animation-sequence error.
    """
    path = Path(path)
    has_animation = False
    with path.open("rb") as f:
        signature = f.read(8)
        if signature != b"\x89PNG\r\n\x1a\n":
            raise ValueError("Invalid PNG signature")
        while len(header := f.read(8)) == 8:
            length, chunk = struct.unpack(">I4s", header)
            if chunk in (b"acTL", b"fcTL", b"fdAT"):
                has_animation = True
                break
            f.seek(length + 4, 1)
            if chunk == b"IEND":
                break
    if not has_animation:
        return lambda: path.open("rb")
    default = BytesIO()
    with path.open("rb") as f:
        default.write(f.read(8))
        while len(header := f.read(8)) == 8:
            length, chunk = struct.unpack(">I4s", header)
            if chunk in (b"acTL", b"fcTL", b"fdAT"):
                f.seek(length + 4, 1)
            else:
                default.write(header)
                payload = f.read(length + 4)
                if len(payload) != length + 4:
                    raise ValueError("Incomplete PNG chunk")
                default.write(payload)
            if chunk == b"IEND":
                break
    encoded = default.getvalue()
    return lambda: BytesIO(encoded)


def _png_info(source):
    # Pillow supplies iCCP (inflated with its metadata size limit), gAMA and cHRM.
    with source() as stream, Image.open(stream) as im:
        orientation = _orientation(im)
        return dict(im.info), orientation, im.size


@lru_cache(maxsize=1)
def _lcms():
    brew = Path("/opt/homebrew/lib/liblcms2.dylib")
    lib = C.CDLL(str(brew) if brew.exists() else ctypes.util.find_library("lcms2"))
    signatures = {
        "cmsOpenProfileFromMem": ([C.c_void_p, C.c_uint32], C.c_void_p),
        "cmsCreate_sRGBProfile": ([], C.c_void_p),
        "cmsGetColorSpace": ([C.c_void_p], C.c_uint32),
        "cmsCreateTransform": (
            [C.c_void_p, C.c_uint32, C.c_void_p, C.c_uint32, C.c_uint32, C.c_uint32],
            C.c_void_p,
        ),
        "cmsDoTransform": ([C.c_void_p, C.c_void_p, C.c_void_p, C.c_uint32], None),
        "cmsDeleteTransform": ([C.c_void_p], None),
        "cmsCloseProfile": ([C.c_void_p], C.c_int),
    }
    for name, (args, result) in signatures.items():
        func = getattr(lib, name)
        func.argtypes = args
        func.restype = result
    return lib


class _IccTransform:
    def __init__(self, icc, channels):
        self.lib = lib = _lcms()
        self.input = lib.cmsOpenProfileFromMem(icc, len(icc))
        self.output = lib.cmsCreate_sRGBProfile()
        self.transform = None
        if self.input and self.output:
            signature = int(lib.cmsGetColorSpace(self.input)).to_bytes(4, "big")
            expected = {1: b"GRAY", 3: b"RGB "}[channels]
            if expected == signature:
                # LCMS TYPE_*_16 uses host-endian unsigned normalized samples.
                infmt = ((3 if channels == 1 else 4) << 16) | (channels << 3) | 2
                outfmt = (4 << 16) | (3 << 3) | 1
                # Avoid a precomputed 3D lookup table over out-of-gamut primaries.
                # It yields up to six levels of interpolation error in nearly clipped shadows.
                self.transform = lib.cmsCreateTransform(
                    self.input, infmt, self.output, outfmt, 1, 0x0100
                )

    def close(self):
        if self.transform:
            self.lib.cmsDeleteTransform(self.transform)
        if self.input:
            self.lib.cmsCloseProfile(self.input)
        if self.output:
            self.lib.cmsCloseProfile(self.output)

    def rgb8(self, color, peak):
        if peak == 65535:
            src = np.ascontiguousarray(color, dtype=np.uint16)
        else:
            src = np.rint(color.astype(np.float32) * (65535 / peak)).astype(np.uint16)
        rgb = np.empty(src.shape[:2] + (3,), dtype=np.uint8)
        self.lib.cmsDoTransform(
            self.transform, src.ctypes.data, rgb.ctypes.data, src.shape[0] * src.shape[1]
        )
        return rgb


_SRGB_CHROMA = (0.3127, 0.3290, 0.6400, 0.3300, 0.3000, 0.6000, 0.1500, 0.0600)
_BRADFORD = np.array(
    [[0.8951, 0.2664, -0.1614], [-0.7502, 1.7135, 0.0367], [0.0389, -0.0685, 1.0296]]
)


def _primaries(chroma):
    coords = np.asarray(chroma, dtype=np.float64).reshape(4, 2)
    x, y = coords.T
    xyz = np.stack([x / y, np.ones(4), (1 - x - y) / y])
    white = xyz[:, 0]
    prim = xyz[:, 1:]
    return prim * np.linalg.solve(prim, white), white


def _to_srgb_matrix(chroma):
    if len(chroma) != 8 or np.allclose(chroma, _SRGB_CHROMA, atol=0.00005):
        return None
    src, ws = _primaries(chroma)
    dst, wd = _primaries(_SRGB_CHROMA)
    adaptation = np.linalg.solve(
        _BRADFORD, np.diag((_BRADFORD @ wd) / (_BRADFORD @ ws)) @ _BRADFORD
    )
    return np.linalg.solve(dst, adaptation @ src).T


def _linear(rgb):
    return np.where(rgb <= 0.04045, rgb / 12.92, ((rgb + 0.055) / 1.055) ** 2.4)


def _encode(rgb):
    rgb = np.clip(rgb, 0, 1)
    return np.where(rgb <= 0.0031308, 12.92 * rgb, 1.055 * rgb ** (1 / 2.4) - 0.055)


def _png(path):
    source = _png_source(path)
    info, orientation, size = _png_info(source)
    # A conventional 8-bit PNG without a profile/gamma can be handed directly to Pillow.
    with source() as stream:
        header = stream.read(33)
    depth = header[24]
    gray = header[25] in (0, 4)
    icc = info.get("icc_profile")
    gamma = info.get("gamma")
    chroma = tuple(info.get("chromaticity") or ())
    srgb = "srgb" in info
    matrix = None
    if chroma and not srgb and not icc and not gray:
        try:
            matrix = _to_srgb_matrix(chroma)
        except (ValueError, np.linalg.LinAlgError, FloatingPointError):
            warnings.warn("Discarded invalid optional PNG chromaticities.")
    if depth <= 8 and not icc and (srgb or not gamma) and matrix is None:
        with source() as stream, Image.open(stream) as im:
            return _oriented(im.convert("RGBA"), orientation)
    with source() as stream:
        reader = png.Reader(file=stream)
        width, height, rows, meta = reader.asDirect()
        if size != (width, height):
            raise ValueError("PNG codec dimensions disagree")
        peak = (1 << meta["bitdepth"]) - 1
        dtype = np.uint8 if meta["bitdepth"] <= 8 else np.uint16
        channels = 1 if meta["greyscale"] else 3
        result = np.empty((height, width, 4), dtype=np.uint8)
        transform = _IccTransform(icc, channels) if icc else None
        try:
            if transform and not transform.transform:
                warnings.warn("Discarded invalid or incompatible optional PNG ICC profile.")
            # Limit floating point temporaries to 256k pixels independent of height.
            strip = min(128, max(1, 262144 // width))
            rows = iter(rows)
            for y in range(0, height, strip):
                h = min(strip, height - y)
                lines = np.stack(
                    [np.asarray(row, dtype=dtype) for row in itertools.islice(rows, h)]
                )
                r = lines.reshape(h, width, meta["planes"])
                c = r[:, :, :channels]
                if transform and transform.transform:
                    converted = transform.rgb8(c, peak)
                elif (gamma and not srgb) or matrix is not None:
                    unit = c.astype(np.float64) / peak
                    linear = unit ** (1 / gamma) if gamma and not srgb else _linear(unit)
                    if matrix is not None:
                        linear = linear @ matrix
                    converted = np.rint(_encode(linear) * 255).astype(np.uint8)
                else:
                    converted = np.rint(c.astype(np.float64) * (255 / peak)).astype(np.uint8)
                result[y : y + h, :, :3] = converted
                if meta["alpha"]:
                    result[y : y + h, :, 3] = np.rint(
                        r[:, :, -1].astype(np.float64) * (255 / peak)
                    ).astype(np.uint8)
                else:
                    result[y : y + h, :, 3] = 255
            # Exhaust IDAT iteration: PyPNG validates decompression and row count at EOF.
            if next(rows, None) is not None:
                raise ValueError("Too many decoded PNG rows")
        finally:
            if transform:
                transform.close()
    return _oriented(Image.fromarray(result), orientation)


def _jpeg_header(path):
    """Get actual JPEG precision plus EXIF/ICC segments without relying on file name."""
    exif = None
    parts = {}
    count = 0
    bits = None
    with Path(path).open("rb") as f:
        if f.read(2) != b"\xff\xd8":
            raise ValueError("Missing JPEG SOI")
        while True:
            prefix = f.read(1)
            if prefix != b"\xff":
                break
            code = f.read(1)
            while code == b"\xff":
                code = f.read(1)
            if not code or code in (b"\xda", b"\xd9"):
                break
            marker = int.from_bytes(code)
            if marker == 0x01 or 0xD0 <= marker <= 0xD8:
                continue
            length = int.from_bytes(f.read(2)) - 2
            if length < 0:
                raise ValueError("Invalid JPEG marker length")
            payload = f.read(length)
            if len(payload) != length:
                raise ValueError("Incomplete JPEG marker")
            if marker in (
                0xC0,
                0xC1,
                0xC2,
                0xC3,
                0xC5,
                0xC6,
                0xC7,
                0xC9,
                0xCA,
                0xCB,
                0xCD,
                0xCE,
                0xCF,
            ):
                bits = payload[0]
            elif marker == 0xE1 and payload.startswith(b"Exif\x00\x00") and exif is None:
                exif = payload
            elif marker == 0xE2 and payload.startswith(b"ICC_PROFILE\x00") and len(payload) >= 14:
                parts[payload[12]] = payload[14:]
                count = payload[13]
    icc = (
        b"".join(parts[i] for i in range(1, count + 1))
        if count and set(parts) == set(range(1, count + 1))
        else None
    )
    return bits, exif, icc


def _jpeg(path):
    bits, exif, icc = _jpeg_header(path)
    if bits is not None and bits > 8:
        result = subprocess.run(["djpeg", "-rgb", "-pnm", str(path)], capture_output=True)
        if result.returncode not in (0, 2):
            raise OSError(result.stderr.decode(errors="replace").strip())
        signature, shape, maximum, data = result.stdout.split(b"\n", 3)
        if signature != b"P6":
            raise ValueError("Unexpected djpeg output mode")
        w, h = map(int, shape.split())
        peak = int(maximum)
        src = np.frombuffer(data, ">u2" if peak > 255 else np.uint8).reshape(h, w, 3)
        color = np.rint(src.astype(np.float64) * (255 / peak)).astype(np.uint8)
        if icc:
            xform = _IccTransform(icc, 3)
            try:
                if xform.transform:
                    color = xform.rgb8(src, peak)
            finally:
                xform.close()
        orientation = 1
        if exif:
            try:
                tags = Image.Exif()
                tags.load(exif)
                orientation = tags.get(274, 1)
            except (ValueError, OSError, IndexError, SyntaxError, struct.error):
                pass
        return _oriented(Image.fromarray(color).convert("RGBA"), orientation)
    with Image.open(path) as im:
        orientation = _orientation(im)
        if icc:
            try:
                rgb = ImageCms.profileToProfile(
                    im,
                    BytesIO(icc),
                    ImageCms.createProfile("sRGB"),
                    outputMode="RGB",
                    renderingIntent=1,
                    flags=ImageCms.Flags.NOOPTIMIZE,
                )
            except (ImageCms.PyCMSError, ValueError, OSError):
                warnings.warn("Discarded invalid or incompatible optional JPEG ICC profile.")
                rgb = im.convert("RGB")
        else:
            rgb = im.convert("RGB")
        return _oriented(rgb.convert("RGBA"), orientation)


def frames(path, fmt):
    fmt = str(fmt).strip(".").lower()
    if fmt in {"png", "apng"}:
        yield _png(path), None
    elif fmt in {"jpeg", "jpg", "mpo", "jfif"}:
        # Brushkin opens the primary JPEG in an MPO.
        yield _jpeg(path), None
    else:
        raise ValueError(f"color oracle has no {fmt} decoder")

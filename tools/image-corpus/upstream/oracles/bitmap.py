"""Independent reference for BMP/DIB, ICO/CUR and WAP monochrome bitmaps."""

from __future__ import annotations

import io
from pathlib import Path
import struct
import subprocess

from PIL import Image, ImageCms


def wbmp(path):
    with path.open("rb") as source:
        if source.read(2) != b"\x00\x00":
            raise ValueError("WBMP has no supported type-0 descriptor")

        def integer():
            n = 0
            for _ in range(5):
                v = source.read(1)
                if not v:
                    raise ValueError("Incomplete WBMP dimension")
                n = (n << 7) | (v[0] & 127)
                if v[0] < 128:
                    return n
            raise ValueError("Invalid WBMP dimension")

        w, h = integer(), integer()
        if not w or not h or w * h > 40_000_000:
            raise ValueError("WBMP exceeds reference limits")
        # WAP WAE Appendix A (May 1999), white=1, most significant bit first.
        return Image.frombytes("1", (w, h), source.read((w + 7) // 8 * h)).convert("RGBA")


def icon(path, fmt):
    # CUR hotspot fields, monochrome AND masks and partial BGRA alpha have
    # semantics distinct from the superficially similar ICO directory.
    with Image.open(path) as img:
        return img.convert("RGBA")


def frames(path, fmt, reference_dir):
    fmt = fmt.upper()
    if fmt == "WBMP":
        yield wbmp(path), None
        return
    if fmt in ("ICO", "CUR"):
        yield icon(path, fmt), None
        return
    try:
        from bmpsuite import reference
    except ImportError:
        reference = None
    supplied = reference(path, reference_dir) if reference else None
    if supplied is not None:
        yield supplied, None
        return
    try:
        with Image.open(path) as img:
            out = img.convert("RGBA")
            if img.info.get("icc_profile"):
                color = ImageCms.profileToProfile(
                    out.convert("RGB"),
                    ImageCms.ImageCmsProfile(io.BytesIO(img.info["icc_profile"])),
                    ImageCms.createProfile("sRGB"),
                    outputMode="RGB",
                )
                color.putalpha(out.getchannel("A"))
                out = color
            yield out, None
        return
    except (SyntaxError, OSError, ValueError) as first:
        if fmt == "DIB":
            raise
        if fmt != "BMP":
            raise
        try:
            proc = subprocess.run(
                [
                    "ffmpeg",
                    "-nostdin",
                    "-v",
                    "error",
                    "-filter_threads",
                    "1",
                    "-threads",
                    "1",
                    "-i",
                    str(path),
                    "-frames:v",
                    "1",
                    "-f",
                    "image2pipe",
                    "-c:v",
                    "png",
                    "-threads",
                    "1",
                    "pipe:1",
                ],
                capture_output=True,
                check=True,
                timeout=20,
            )
            with Image.open(io.BytesIO(proc.stdout)) as img:
                out = img.convert("RGBA")
        except (OSError, ValueError, subprocess.SubprocessError) as next_error:
            raise ValueError(f"Pillow and FFmpeg could not decode image ({first})") from next_error
        yield out, None

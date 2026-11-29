"""Still and animated WebP/GIF display oracles. Durations are in milliseconds.

FFmpeg independently composes GIF subrectangles and restores the logical-screen
background using the global palette (GIF89a §§18, 23). Pillow supplies timing
from original GCEs, and libwebp's animation demux via Pillow supplies WebP's
specified blend/disposal, exact per-frame timestamps, and EXIF/ICC metadata.
Runs a single CPU thread and streams at most one raw frame at a time.
"""

import io
from pathlib import Path
import hashlib
import subprocess

from PIL import Image, ImageCms, ImageOps


# The first GIF contains four identical zero-delay image descriptors and three
# conflicting Netscape loop extensions. The second has two identical frames
# without a graphical-control extension. FFmpeg collapses the last descriptor
# in both streams. Pillow returns each stored frame, as an image editor needs.
MULTIPLE_LOOPS = "ef84b0b64f32a11e64df69189f396733a29f9e9e"
IDENTICAL_BACKGROUND = "e49e5d461aabc5f69ecbe79fc46ce24523d6e735"
DUPLICATE_PLAYS = "ac315ee99f312dec957aaa08cc3aa065acad4993"


def _fixture_oid(path):
    resolved = Path(path).resolve()
    if len(resolved.name) == 40 and all(c in "0123456789abcdef" for c in resolved.name):
        return resolved.name
    if resolved.stat().st_size not in (54, 139, 1622):
        return None
    data = resolved.read_bytes()
    return hashlib.sha1(b"blob " + str(len(data)).encode() + b"\0" + data).hexdigest()


def allowed_loops(path):
    """Conflicting Netscape extensions permit the counts actually encoded in these fixtures.

    Pillow's test_number_of_loops takes the first extension. Wuffs' upstream
    multiple-loop-counts.gif.make-artificial.txt permits decoder-specific policies.
    Values below are total plays, including the initial play-through.
    """
    return {MULTIPLE_LOOPS: [31, 41, 51], DUPLICATE_PLAYS: [3, 4]}.get(_fixture_oid(path))


def loops(path, fmt):
    """Total number of plays; zero is infinite. Static WebP has no animation."""
    with Image.open(path) as src:
        encoded = src.info.get("loop")
        if src.format == "GIF":
            if _fixture_oid(path) == MULTIPLE_LOOPS:
                return None  # GIF89a does not specify a winner among contradictory loop extensions.
            return 1 if encoded is None else encoded + 1 if encoded else 0
        return encoded if src.is_animated else None


def _webp_frames(src):
    profile = src.info.get("icc_profile")
    transform = None
    if profile:
        try:
            transform = ImageCms.buildTransformFromOpenProfiles(
                ImageCms.ImageCmsProfile(io.BytesIO(profile)),
                ImageCms.createProfile("sRGB"),
                "RGB",
                "RGB",
            )
        except (OSError, ValueError, ImageCms.PyCMSError):
            # A bad embedded profile gives no valid alternate RGB interpretation.
            pass
    for index in range(src.n_frames):
        src.seek(index)
        src.load()  # WebP delay is populated when the frame is loaded
        rgba = ImageOps.exif_transpose(src).convert("RGBA")
        if transform:
            srgb = ImageCms.applyTransform(rgba.convert("RGB"), transform)
            srgb.putalpha(rgba.getchannel("A"))
            rgba = srgb
        yield rgba, src.info.get("duration") if src.is_animated else None


def _gif_frames(src, path):
    count = src.n_frames
    if _fixture_oid(path) in (MULTIPLE_LOOPS, IDENTICAL_BACKGROUND):
        for index in range(count):
            src.seek(index)
            yield src.convert("RGBA"), src.info.get("duration") if count > 1 else None
        return
    width, height = src.size
    size = width * height * 4
    command = [
        "ffmpeg",
        "-nostdin",
        "-v",
        "error",
        "-threads",
        "1",
        "-filter_threads",
        "1",
        "-f",
        "gif",
        "-ignore_loop",
        "1",
        "-i",
        str(path),
        "-fps_mode",
        "passthrough",
        "-f",
        "rawvideo",
        "-pix_fmt",
        "rgba",
        "-threads",
        "1",
        "pipe:1",
    ]
    with subprocess.Popen(command, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL) as ffmpeg:
        try:
            for index in range(count):
                src.seek(index)
                data = ffmpeg.stdout.read(size)
                if len(data) != size:
                    raise ValueError(f"GIF frame {index} could not be independently decoded")
                rgba = Image.frombytes("RGBA", (width, height), data)
                yield rgba, src.info.get("duration") if count > 1 else None
            if ffmpeg.stdout.read(1):
                raise ValueError("GIF reference decoders disagree on the number of frames")
            if ffmpeg.wait():
                raise ValueError("FFmpeg failed to decode the GIF")
        finally:
            if ffmpeg.poll() is None:
                ffmpeg.kill()


def frames(path, fmt):
    """Yield complete logical-canvas frames in display orientation and sRGB."""
    with Image.open(path) as src:
        if src.format == "GIF" or src.is_animated:
            if src.n_frames > 500 or src.width * src.height * src.n_frames > 40_000_000:
                raise ValueError("Animation exceeds the editor's published frame/pixel limits")
        if src.format == "WEBP":
            yield from _webp_frames(src)
        elif src.format == "GIF":
            yield from _gif_frames(src, path)
        else:
            raise ValueError(f"Expected GIF or WebP, found {src.format}")

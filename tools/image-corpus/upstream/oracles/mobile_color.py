"""Independent HEIF/AVIF displayed pixels with nearest-neighbor chroma reconstruction."""

from pathlib import Path
import os
import shutil
import subprocess
from tempfile import TemporaryDirectory

from PIL import Image


def nearest(path, fmt):
    """Decode the primary image, honoring its container transforms and color profile."""
    from documents import srgb

    with TemporaryDirectory() as workspace:
        output = Path(workspace) / "decoded.png"
        if fmt.upper() == "AVIF":
            # libavif 1.4 avifdec bakes the container's irot/imir into PNG pixels.
            # Optional XMP/EXIF is carried over for metadata purposes. Transposing that
            # output again would incorrectly double-rotate the displayed raster.
            args = [
                "avifdec",
                "-j",
                "1",
                "-d",
                "8",
                "--no-strict",
                "--png-compress",
                "0",
                "-u",
                "nearest",
            ]
        elif fmt.upper() in ("HEIF", "HEIC"):
            args = [
                "heif-convert",
                "--codec-threads",
                "1",
                "--tile-threads",
                "1",
                "--png-compression-level",
                "0",
                "-C",
                "nn",
            ]
        else:
            raise ValueError(fmt)
        tool = args[0]
        variable = tool.upper().replace("-", "_")
        resolved = os.environ.get(variable) or shutil.which(tool)
        if not resolved:
            raise FileNotFoundError(
                f"Optional nearest-chroma reference requires {tool} on PATH or {variable}"
            )
        args[0] = resolved
        subprocess.run([*args, str(path), str(output)], capture_output=True, check=True, timeout=20)
        with Image.open(output) as im:
            return srgb(im)

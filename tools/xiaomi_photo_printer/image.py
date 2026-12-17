"""Image preparation helpers.

The printer's print area is **1040 x 1560 px** (2:3, ~520 dpi).  It will
*center-crop* anything larger instead of scaling it down, so the safest thing
is to resize/crop to exactly that size before sending.  Requires Pillow.
"""

from __future__ import annotations

import io

PRINT_WIDTH = 1040
PRINT_HEIGHT = 1560


def prepare_jpeg(image, width: int = PRINT_WIDTH, height: int = PRINT_HEIGHT,
                 fit: str = "cover", quality: int = 90,
                 background=(255, 255, 255)) -> bytes:
    """Return JPEG bytes resized to ``width`` x ``height``.

    ``image`` may be a path, raw bytes, or a ``PIL.Image.Image``.

    ``fit``:
        * ``"cover"``   – scale to fill, then center-crop (no borders, may crop).
        * ``"contain"`` – scale to fit, pad with ``background`` (no crop).
    """
    from PIL import Image

    if isinstance(image, Image.Image):
        im = image.convert("RGB")
    elif isinstance(image, (bytes, bytearray)):
        im = Image.open(io.BytesIO(bytes(image))).convert("RGB")
    else:
        im = Image.open(image).convert("RGB")

    sw, sh = im.size
    if fit == "cover":
        scale = max(width / sw, height / sh)
        nw, nh = round(sw * scale), round(sh * scale)
        im = im.resize((nw, nh), Image.LANCZOS)
        left, top = (nw - width) // 2, (nh - height) // 2
        im = im.crop((left, top, left + width, top + height))
    elif fit == "contain":
        scale = min(width / sw, height / sh)
        nw, nh = round(sw * scale), round(sh * scale)
        im = im.resize((nw, nh), Image.LANCZOS)
        canvas = Image.new("RGB", (width, height), background)
        canvas.paste(im, ((width - nw) // 2, (height - nh) // 2))
        im = canvas
    else:
        raise ValueError("fit must be 'cover' or 'contain'")

    out = io.BytesIO()
    im.save(out, format="JPEG", quality=quality)
    return out.getvalue()

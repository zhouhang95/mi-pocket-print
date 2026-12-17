"""
xiaomi-photo-printer
====================

Unofficial, app-free Python driver for the **Xiaomi Portable Photo Printer Pro**
(Mijia Pocket Photo Printer Pro, model ``xiaomi.printer.ricotg`` / "ricotta",
manufactured by Hannto).

Print images straight from Python over Bluetooth — no Mi Home app, no cloud
account, no device token required.

    from xiaomi_photo_printer import PhotoPrinter

    with PhotoPrinter("COM6") as p:      # a Bluetooth SPP serial port
        p.print_image("photo.jpg")

See README.md for the full reverse-engineered protocol.
"""

from .client import (
    PhotoPrinter,
    PrinterError,
    HandshakeError,
    list_ports,
    PHOTO_PRINT_JOB,
    ID_CARD_PRINT_JOB,
    ID_PHOTO_PRINT_JOB,
    DOCUMENT_PRINT_JOB,
    SPP_UUID,
)
from .image import prepare_jpeg, PRINT_WIDTH, PRINT_HEIGHT

__version__ = "0.1.0"

__all__ = [
    "PhotoPrinter",
    "PrinterError",
    "HandshakeError",
    "list_ports",
    "prepare_jpeg",
    "PRINT_WIDTH",
    "PRINT_HEIGHT",
    "PHOTO_PRINT_JOB",
    "ID_CARD_PRINT_JOB",
    "ID_PHOTO_PRINT_JOB",
    "DOCUMENT_PRINT_JOB",
    "SPP_UUID",
    "__version__",
]

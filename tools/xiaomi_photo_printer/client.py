"""High-level client for the Xiaomi Portable Photo Printer Pro."""

from __future__ import annotations

import json
import struct
import time

from . import protocol as P

# JOB_TYPE values (from the plugin)
PHOTO_PRINT_JOB = 0
ID_CARD_PRINT_JOB = 1
ID_PHOTO_PRINT_JOB = 2
DOCUMENT_PRINT_JOB = 3

# file transfer tuning (matches the official app)
BODY_MESSAGE_LENGTH = 988          # raw bytes per chunk
MAX_FRAMES_PER_WRITE = 3           # frames coalesced into one serial write
SPP_UUID = "00001101-0000-1000-8000-00805F9B34FB"


def list_ports(mac: str | None = None):
    """List Bluetooth serial (SPP) ports, newest OS API permitting.

    Returns a list of ``(device, description, hwid)`` tuples for ports that look
    like a Bluetooth SPP link. Pass ``mac`` (e.g. ``"F0:13:C1:5D:E8:C6"``) to
    keep only the port belonging to that device.

        from xiaomi_photo_printer import list_ports
        list_ports()                          # every Bluetooth SPP port
        list_ports(mac="F0:13:C1:5D:E8:C6")   # just this printer
    """
    from serial.tools import list_ports as _lp
    want = mac.replace(":", "").replace("-", "").upper() if mac else None
    out = []
    for p in _lp.comports():
        hwid = (p.hwid or "").upper()
        if "00001101" not in hwid and "BTHENUM" not in hwid and "BLUETOOTH" not in hwid:
            continue
        if want and want not in hwid.replace(":", "").replace("&", ""):
            continue
        out.append((p.device, p.description, p.hwid))
    return out


class PrinterError(Exception):
    pass


class HandshakeError(PrinterError):
    pass


class PhotoPrinter:
    """Connect to the printer over a Bluetooth SPP serial port and print images.

    Example::

        with PhotoPrinter("COM6") as p:
            p.print_image("photo.jpg")
    """

    def __init__(self, port: str, baud: int = 115200, read_timeout: float = 8.0,
                 debug: bool = False):
        self.port = port
        self.baud = baud
        self.read_timeout = read_timeout
        self.debug = debug
        self._ser = None
        self.key: bytes | None = None
        self._sn = 0

    # ----------------------------------------------------------- lifecycle ---
    def connect(self):
        """Open the serial port and perform the DH handshake."""
        import serial
        self._ser = serial.Serial(self.port, self.baud, timeout=self.read_timeout)
        self._handshake()
        return self

    def close(self):
        if self._ser is not None:
            try:
                self._ser.close()
            finally:
                self._ser = None

    def __enter__(self):
        return self.connect()

    def __exit__(self, *exc):
        self.close()

    # ------------------------------------------------------------ internals ---
    def _log(self, *a):
        if self.debug:
            print("[printer]", *a)

    def _next_sn(self) -> int:
        self._sn += 1
        return self._sn

    def _write(self, data: bytes):
        self._ser.write(data)

    def _read_frame(self) -> dict:
        """Read exactly one frame from the stream (length-driven)."""
        ser = self._ser
        # sync to a frame start: 0x7E followed by VERSION (0x64)
        while True:
            b = ser.read(1)
            if not b:
                raise TimeoutError("read timeout")
            if b == b"\x7e":
                nb = ser.read(1)
                if nb == b"\x64":
                    header = b"\x7e\x64" + ser.read(18)
                    break
        if len(header) < 20:
            raise IOError("truncated header")
        msg_attr = int.from_bytes(header[18:20], "little")
        body_len = msg_attr % 1024 if msg_attr < 8192 else (msg_attr - 8192) % 1024
        rest = ser.read(body_len + 2)
        return P.parse_frame(header + rest)

    def _read_until(self, channel_id: int, interactive: int | None = None,
                    timeout: float = 10.0) -> dict:
        t0 = time.time()
        while time.time() - t0 < timeout:
            f = self._read_frame()
            if f["channel_id"] != channel_id:
                continue
            if interactive is not None and f["interactive"] != interactive:
                continue
            return f
        raise TimeoutError("expected frame not received")

    # ------------------------------------------------------------ handshake ---
    def _handshake(self, timeout: float = 12.0):
        sn = self._next_sn()
        self._write(P.build_hello(sn))
        srv = self._read_until(P.CHANNEL_AUTH_ID, P.INTERACTIVE_SERVER_HELLO_DH, timeout)
        if len(srv["body"]) < 36:
            raise HandshakeError("bad server hello (len=%d)" % len(srv["body"]))
        frame, key, info = P.compute_confirm(srv["body"][:36], self._next_sn())
        self.key = key
        self._log("DH g=%d p=0x%X" % (info["g"], info["p"]), "key=" + key.hex())
        self._write(frame)
        conf = self._read_until(P.CHANNEL_AUTH_ID, P.INTERACTIVE_SERVER_CONFIRM_DH, timeout)
        msg = conf["body"].rstrip(b"\x00").decode("latin1").lower()
        if not msg.startswith("ok"):
            raise HandshakeError("printer rejected handshake: %r" % msg)
        self._log("handshake ok")

    # -------------------------------------------------------------- command ---
    def command(self, method: str, params: dict, timeout: float = 15.0) -> dict:
        """Send an encrypted JSON command on the data channel and await reply."""
        if self.key is None:
            raise PrinterError("not connected (call connect())")
        sn = self._next_sn()
        payload = json.dumps({"method": method, "id": sn, "params": params},
                             separators=(",", ":")).encode("utf-8")
        enc = P.encrypt_ecb(self.key, payload)
        frame = P.build_frame(P.CHANNEL_DATA_ENCRYPT_ID, P.INTERACTIVE_REQUEST,
                              P.ENCODING_JSON, sn, sn, P.ENCRYPT_ECB, enc)
        self._write(frame)
        t0 = time.time()
        while time.time() - t0 < timeout:
            f = self._read_frame()
            if f["channel_id"] != P.CHANNEL_DATA_ENCRYPT_ID:
                continue
            dec = P.decrypt_ecb(self.key, f["body"], strip_zeros=True)
            try:
                res = json.loads(dec.decode("utf-8"))
            except ValueError:
                continue
            if res.get("id") in (sn, None):
                return res
        raise TimeoutError("no response to %s" % method)

    def job_info(self, job_id: int) -> dict:
        return self.command("job_info", {"job_id": job_id})

    # ----------------------------------------------------------- file send ---
    def _send_file(self, file_bytes: bytes, job_id: int, on_progress=None):
        total = (len(file_bytes) + BODY_MESSAGE_LENGTH - 1) // BODY_MESSAGE_LENGTH
        buf = bytearray()
        saved = 0
        for j in range(total):
            chunk = file_bytes[j * BODY_MESSAGE_LENGTH:(j + 1) * BODY_MESSAGE_LENGTH]
            body = struct.pack("<I", job_id & 0xFFFFFFFF) + chunk   # jobId(4 LE) + data
            enc = P.encrypt_ecb(self.key, body)
            frame = P.build_frame(P.CHANNEL_FILE_ENCRYPT_ID, P.INTERACTIVE_REQUEST,
                                  P.ENCODING_HEX, self._next_sn(), self._sn,
                                  P.ENCRYPT_ECB, enc, pkg_total=total, pkg_num=j + 1)
            buf += frame
            saved += 1
            if saved >= MAX_FRAMES_PER_WRITE or j == total - 1:
                self._write(bytes(buf))
                buf.clear()
                saved = 0
            if on_progress and (j + 1) % 50 == 0:
                on_progress(j + 1, total)
        if on_progress:
            on_progress(total, total)

    # -------------------------------------------------------------- printing --
    def print_jpeg(self, jpeg_bytes: bytes, copies: int = 1,
                   job_type: int = PHOTO_PRINT_JOB, channel: int = 576,
                   on_progress=None) -> int:
        """Print already-prepared JPEG bytes.  Returns the job id."""
        res = self.command("print_job", {
            "file_size": len(jpeg_bytes), "copies": copies,
            "job_type": job_type, "channel": channel,
        })
        if "result" not in res or "job_id" not in res["result"]:
            raise PrinterError("print_job failed: %s" % res)
        job_id = res["result"]["job_id"]
        self._log("job_id =", job_id)
        self._send_file(jpeg_bytes, job_id, on_progress=on_progress)
        return job_id

    def print_image(self, image, copies: int = 1, fit: str = "cover",
                    job_type: int = PHOTO_PRINT_JOB, quality: int = 90,
                    on_progress=None) -> int:
        """Resize ``image`` (path / bytes / PIL.Image) to 1040x1560 and print it."""
        from .image import prepare_jpeg
        jpeg = prepare_jpeg(image, fit=fit, quality=quality)
        return self.print_jpeg(jpeg, copies=copies, job_type=job_type,
                               on_progress=on_progress)

    def wait_until_done(self, job_id: int, timeout: float = 180.0,
                        poll: float = 2.0) -> dict:
        """Poll ``job_info`` until the job leaves the 'downloading'/'printing'
        states.  Returns the final job-info dict."""
        t0 = time.time()
        last = {}
        while time.time() - t0 < timeout:
            info = self.job_info(job_id)
            jobs = info.get("result") or []
            job = next((j for j in jobs if j.get("job_id") == job_id), None)
            if job:
                last = job
                state = job.get("job_state", "")
                self._log("state:", state)
                if state not in ("downloading", "printing", "queued", "waiting"):
                    return job
            time.sleep(poll)
        return last

#!/usr/bin/env python
"""
Official AOSP btsnooz.py — extracts btsnoop content from Android bugreports
and generates a valid btsnoop log file viewable in Wireshark.

Source: platform/packages/modules/Bluetooth/system/tools/scripts/btsnooz.py
btsnooz format: base64 { file_header deflate { repeated { record_header record_data } } }

Usage:
    python3 btsnooz.py bugreport.txt > hci.log
    # or pipe the extracted section:
    sed -n '/BEGIN:BTSNOOP_LOG_SUMMARY/,/END:BTSNOOP_LOG_SUMMARY/p' bugreport.txt \
        | grep -av BTSNOOP_LOG_SUMMARY | python3 btsnooz.py > hci.log
"""
import base64
import fileinput
import struct
import sys
import zlib
import subprocess

TYPE_IN_EVT = 0x10
TYPE_IN_ACL = 0x11
TYPE_IN_SCO = 0x12
TYPE_IN_ISO = 0x17
TYPE_OUT_CMD = 0x20
TYPE_OUT_ACL = 0x21
TYPE_OUT_SCO = 0x22
TYPE_OUT_ISO = 0x2d


def type_to_direction(t):
    if t in [TYPE_IN_EVT, TYPE_IN_ACL, TYPE_IN_SCO, TYPE_IN_ISO]:
        return 1
    return 0


def type_to_hci(t):
    if t == TYPE_OUT_CMD:
        return b'\x01'
    if t == TYPE_IN_ACL or t == TYPE_OUT_ACL:
        return b'\x02'
    if t == TYPE_IN_SCO or t == TYPE_OUT_SCO:
        return b'\x03'
    if t == TYPE_IN_EVT:
        return b'\x04'
    if t == TYPE_IN_ISO or t == TYPE_OUT_ISO:
        return b'\x05'
    raise RuntimeError("type_to_hci: unknown type (0x{:02x})".format(t))


def decode_snoop(snoop):
    version, last_timestamp_ms = struct.unpack_from('=bQ', snoop)
    if version != 1 and version != 2:
        sys.stderr.write('Unsupported btsnoop version: %s\n' % version)
        sys.exit(1)
    decompressed = zlib.decompress(snoop[9:])
    # linktype 1002 = H4 with extended header; 0x03ea = 1002
    sys.stdout.buffer.write(b'btsnoop\x00\x00\x00\x00\x01\x00\x00\x03\xea')
    if version == 1:
        decode_snoop_v1(decompressed, last_timestamp_ms)
    elif version == 2:
        decode_snoop_v2(decompressed, last_timestamp_ms)


def decode_snoop_v1(decompressed, last_timestamp_ms):
    first_timestamp_ms = last_timestamp_ms + 0x00dcdb30f2f80000
    offset = 0
    while offset < len(decompressed):
        length, delta_time_ms, t = struct.unpack_from('=HIb', decompressed, offset)
        offset += 7 + length - 1
        first_timestamp_ms -= delta_time_ms
    offset = 0
    while offset < len(decompressed):
        length, delta_time_ms, t = struct.unpack_from('=HIb', decompressed, offset)
        first_timestamp_ms += delta_time_ms
        offset += 7
        sys.stdout.buffer.write(struct.pack('>II', length, length))
        sys.stdout.buffer.write(struct.pack('>II', type_to_direction(t), 0))
        sys.stdout.buffer.write(struct.pack('>II', (first_timestamp_ms >> 32), (first_timestamp_ms & 0xFFFFFFFF)))
        sys.stdout.buffer.write(type_to_hci(t))
        sys.stdout.buffer.write(decompressed[offset:offset + length - 1])
        offset += length - 1


def decode_snoop_v2(decompressed, last_timestamp_ms):
    first_timestamp_ms = last_timestamp_ms + 0x00dcdb30f2f80000
    offset = 0
    while offset < len(decompressed):
        length, packet_length, delta_time_ms, snoop_type = struct.unpack_from('=HHIb', decompressed, offset)
        offset += 9 + length - 1
        first_timestamp_ms -= delta_time_ms
    offset = 0
    while offset < len(decompressed):
        length, packet_length, delta_time_ms, snoop_type = struct.unpack_from('=HHIb', decompressed, offset)
        first_timestamp_ms += delta_time_ms
        offset += 9
        sys.stdout.buffer.write(struct.pack('>II', packet_length, length))
        sys.stdout.buffer.write(struct.pack('>II', type_to_direction(snoop_type), 0))
        sys.stdout.buffer.write(struct.pack('>II', (first_timestamp_ms >> 32), (first_timestamp_ms & 0xFFFFFFFF)))
        sys.stdout.buffer.write(type_to_hci(snoop_type))
        sys.stdout.buffer.write(decompressed[offset:offset + length - 1])
        offset += length - 1


def main():
    if len(sys.argv) > 2:
        sys.stderr.write('Usage: %s [bugreport]\n' % sys.argv[0])
        sys.exit(1)

    if not sys.stdin.isatty():
        base64_string = ""
        try:
            for line in sys.stdin.readlines():
                base64_string += line.strip()
            decode_snoop(base64.standard_b64decode(base64_string))
            sys.exit(0)
        except Exception as e:
            sys.stderr.write('Failed uudecoding...ensure input is a valid uuencoded stream.\n')
            sys.stderr.write(str(e))
            sys.exit(1)

    iterator = fileinput.input()
    found = False
    base64_string = ""
    try:
        for line in iterator:
            if found:
                if line.find('--- END:BTSNOOP_LOG_SUMMARY') != -1:
                    decode_snoop(base64.standard_b64decode(base64_string))
                    sys.exit(0)
                base64_string += line.strip()
            if line.find('--- BEGIN:BTSNOOP_LOG_SUMMARY') != -1:
                found = True
    except UnicodeDecodeError:
        p = subprocess.Popen(["egrep", "-a", "BTSNOOP_LOG_SUMMARY", sys.argv[1]], stdout=subprocess.PIPE)
        p.wait()
        if p.returncode == 0:
            sys.stderr.write('Failed to parse uuencoded btsnoop data from bugreport.\n')
            sys.exit(1)

    if not found:
        sys.stderr.write('No btsnoop section found in bugreport.\n')
        sys.exit(1)


if __name__ == '__main__':
    main()

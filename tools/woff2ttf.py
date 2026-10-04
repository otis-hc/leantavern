#!/usr/bin/env python3
"""Converts a WOFF 1.0 font to TrueType/OpenType (Android can't load WOFF): woff2ttf.py in.woff out.ttf"""
import struct
import sys
import zlib

data = open(sys.argv[1], "rb").read()
sig, flavor, _, num_tables = struct.unpack(">4sIIH", data[:14])
if sig != b"wOFF":
    sys.exit("not a WOFF 1.0 file")
tables = []
for i in range(num_tables):
    tag, off, comp_len, orig_len, checksum = struct.unpack(">4sIIII", data[44 + 20 * i:64 + 20 * i])
    raw = data[off:off + comp_len]
    tables.append((tag, checksum, raw if comp_len == orig_len else zlib.decompress(raw)))

entry_selector = num_tables.bit_length() - 1
search_range = 16 * (1 << entry_selector)
out = bytearray(struct.pack(">IHHHH", flavor, num_tables, search_range, entry_selector,
                            num_tables * 16 - search_range))
offset = 12 + 16 * num_tables
body = bytearray()
for tag, checksum, table in tables:
    out += struct.pack(">4sIII", tag, checksum, offset + len(body), len(table))
    body += table + b"\0" * (-len(table) % 4)
open(sys.argv[2], "wb").write(out + body)

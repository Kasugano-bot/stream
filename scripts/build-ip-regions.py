#!/usr/bin/env python3
"""Build the offline IP index from the two pinned ip2region text files, outside CI."""
import hashlib
from pathlib import Path
import socket
import struct
import sys
import zlib

# https://github.com/lionsoul2014/ip2region/tree/6a53f6acfca7c3a5bdaa953cd1745fc7dc6b920f/data
SOURCES = (
    (4, "ipv4_source.txt", "df63b386666953f91e4564693cb005b07ad82227bb29c2877753f2075081e63a"),
    (16, "ipv6_source.txt", "50148eba535b7d20a497c2cb84eba794257cdbad0351e9b744c13a5a2136bef3"),
)
ASSETS = Path(__file__).resolve().parents[1] / "app/src/main/assets"


def ranges(source_dir, width, name, digest):
    path = source_dir / name
    family = socket.AF_INET if width == 4 else socket.AF_INET6
    previous_end = -1
    checksum = hashlib.sha256()
    with path.open("rb") as source:
        for line in source:
            checksum.update(line)
            left, right, _, state, city, isp, iso = line.decode().strip().split("|")
            addr = socket.inet_pton(family, left)
            start = int.from_bytes(addr, "big")
            end = int.from_bytes(socket.inet_pton(family, right), "big")
            if previous_end == -1 and start > 0:
                yield bytes(width), b"|||"
                previous_end = start - 1
            if start != previous_end + 1 or end < start:
                raise ValueError(f"Non-contiguous address range at {left}")
            previous_end = end
            fields = (iso, state, city, isp)
            yield addr, "|".join("" if x in ("0", "Reserved") else x for x in fields).encode()
    if checksum.hexdigest() != digest or previous_end != (1 << (width * 8)) - 1:
        raise ValueError(f"Invalid or unpinned source {name}")


def range_blocks(entries, width, ids):
    for start in range(0, len(entries), 4096):
        block = entries[start:start + 4096]
        prev = bytes(width)
        keys, indexes = bytearray(), bytearray()
        for addr, label in block:
            # Store just the changed middle bytes between a common prefix and trailing zeroes.
            prefix = 0
            while prefix < width - 1 and prev[prefix] == addr[prefix]:
                prefix += 1
            stop = max(prefix + 1, len(addr.rstrip(b"\x00")))
            keys.append((prefix << 4) | (stop - prefix - 1))
            keys.extend(addr[prefix:stop])
            prev = addr
            indexes.extend(ids[label].to_bytes(3, "big"))
        raw = struct.pack(">H", len(block)) + keys + indexes
        yield block[0][0], zlib.compress(raw, 9)


def pack(source_dir):
    entries = [list(ranges(source_dir, *spec)) for spec in SOURCES]
    labels = sorted({label for family in entries for _, label in family})
    ids = {label: idx for idx, label in enumerate(labels)}
    tables = [list(range_blocks(family, width, ids))
              for family, (width, _, _) in zip(entries, SOURCES)]
    tables.append([(b"", zlib.compress(b"\n".join(labels[i:i + 256]), 9))
                   for i in range(0, len(labels), 256)])
    header = struct.pack(">4sIII", b"PSI1", *(len(t) for t in tables))
    offset = len(header) + sum(len(k) + 8 for table in tables for k, _ in table)
    directory = bytearray()
    payload = bytearray()
    for table in tables:
        for key, block in table:
            directory.extend(key + struct.pack(">II", offset + len(payload), len(block)))
            payload.extend(block)
    return header + directory + payload


if __name__ == "__main__":
    if len(sys.argv) != 2:
        sys.exit("usage: python3 scripts/build-ip-regions.py /path/to/ip2region/data")
    buf = pack(Path(sys.argv[1]))
    ASSETS.mkdir(parents=True, exist_ok=True)
    (ASSETS / "regions.psip").write_bytes(buf)
    print(len(buf), "bytes", hashlib.sha256(buf).hexdigest())

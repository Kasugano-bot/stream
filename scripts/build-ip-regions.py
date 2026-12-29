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
ASSETS = Path(__file__).resolve().parents[1] / "app/src/phone/assets"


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


def compress(raw):
    if len(raw) > 128 * 1024:
        raise ValueError("Block exceeds the reader's expansion limit")
    return struct.pack(">I", len(raw)) + zlib.compress(raw, 9)


def range_blocks(entries, ids):
    for start in range(0, len(entries), 4096):
        block = entries[start:start + 4096]
        # The directory already holds the first address. Encode the remaining
        # positive deltas without leading/trailing zero bytes (up to 128 bits).
        prev = int.from_bytes(block[0][0], "big")
        keys = bytearray(struct.pack(">H", len(block)))
        for addr, _ in block[1:]:
            current = int.from_bytes(addr, "big")
            delta = current - prev
            if delta <= 0:
                raise ValueError("Range keys must be strictly ascending")
            zeros = ((delta & -delta).bit_length() - 1) // 8
            significant = delta >> (zeros * 8)
            length = (significant.bit_length() + 7) // 8
            keys.append((zeros << 4) | (length - 1))
            keys.extend(significant.to_bytes(length, "big"))
            prev = current
        # Two fixed-width columns let the reader skip straight to either ID.
        for column in (0, 1):
            keys.extend(b"".join(ids[label][column] for _, label in block))
        yield block[0][0], compress(keys)


def pack(entries):
    labels = {label: label.rsplit(b"|", 1) for family in entries for _, label in family}
    dictionaries = [sorted({pair[i] for pair in labels.values()}) for i in (0, 1)]
    if any(len(names) > 65536 for names in dictionaries):
        raise ValueError("PSI2 supports at most 65536 distinct places and 65536 networks")
    columns = [{name: i.to_bytes(2, "big") for i, name in enumerate(names)} for names in dictionaries]
    ids = {label: (columns[0][place], columns[1][network]) for label, (place, network) in labels.items()}
    tables = [list(range_blocks(family, ids)) for family in entries]
    for names in dictionaries:
        tables.append([(b"", compress(b"\n".join(names[i:i + 512]) + b"\n"))
                       for i in range(0, len(names), 512)])
    header = struct.pack(">4sIIII", b"PSI2", *(len(t) for t in tables))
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
    buf = pack([list(ranges(Path(sys.argv[1]), *spec)) for spec in SOURCES])
    ASSETS.mkdir(parents=True, exist_ok=True)
    (ASSETS / "regions.psip").write_bytes(buf)
    print(len(buf), "bytes", hashlib.sha256(buf).hexdigest())

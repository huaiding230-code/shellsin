#!/usr/bin/env python3
"""Build and verify the compact exact-match special-number index."""

import argparse
import re
import sqlite3
import struct
import sys
from pathlib import Path

MAGIC = b"SN01"
HEADER_SIZE = 12
KEY_WIDTH = 20
INDEX_RECORD_SIZE = KEY_WIDTH + 4


def normalize(value: str) -> str:
    source = (value or "").strip()
    if source.startswith("+86"):
        source = source[3:]
    elif source.startswith("0086"):
        source = source[4:]

    digits = re.sub(r"[^0-9]", "", source)
    if digits.startswith("0086") and len(digits) > 12:
        digits = digits[4:]
    elif digits.startswith("86") and len(digits) > 11:
        digits = digits[2:]
    if not digits or len(digits) > KEY_WIDTH:
        raise ValueError(f"Unsupported number in source database: {value!r}")
    return digits


def load_records(database: Path):
    connection = sqlite3.connect(f"file:{database}?mode=ro", uri=True)
    try:
        rows = connection.execute(
            "SELECT number, name FROM phone_number "
            "WHERE number IS NOT NULL AND name IS NOT NULL"
        ).fetchall()
    finally:
        connection.close()

    records = {}
    collisions = 0

    def add(key, label, priority):
        nonlocal collisions
        old = records.get(key)
        if old is None or priority < old[0]:
            records[key] = (priority, label)
        elif priority == old[0] and label != old[1]:
            collisions += 1
            # Keep deterministic output; exact source keys outrank generated aliases.
            records[key] = (priority, min(label, old[1]))

    for raw_number, raw_name in rows:
        label = str(raw_name).strip()
        if not label:
            continue
        key = normalize(str(raw_number))
        add(key, label, 0)

        # The source contains domestic 0-prefixed landlines. Also index their
        # +86 international form, which has no domestic trunk prefix.
        if key.startswith("0") and len(key) >= 9:
            add(key[1:], label, 1)

    ordered = sorted((key, value[1]) for key, value in records.items())
    return rows, ordered, collisions


def build(source: Path, destination: Path):
    rows, records, collisions = load_records(source)
    index_offset = HEADER_SIZE
    data_offset = index_offset + len(records) * INDEX_RECORD_SIZE

    index = bytearray()
    payload = bytearray()
    for number, label in records:
        encoded = label.encode("utf-8")
        if b"\0" in encoded or len(encoded) >= 256:
            raise ValueError(f"Invalid label for {number}: {label!r}")
        key = number.encode("ascii").ljust(KEY_WIDTH, b"\0")
        index.extend(key)
        index.extend(struct.pack("<I", data_offset + len(payload)))
        payload.extend(encoded)
        payload.append(0)

    output = MAGIC + struct.pack("<II", index_offset, len(records)) + index + payload
    destination.parent.mkdir(parents=True, exist_ok=True)
    destination.write_bytes(output)
    verify(destination)

    # Short service codes may be encountered in E.164 display form.
    for formatted, expected_number in (
        ("+86 10086", "10086"),
        ("+86 12530", "12530"),
        ("0086 10086", "10086"),
        ("0086 12530", "12530"),
    ):
        if normalize(formatted) != expected_number:
            raise ValueError(f"International short-code normalization failed: {formatted}")

    expected = {
        "12530": "中国移动(彩铃服务)",
        "10086": "中国移动",
        "95588": "工商银行",
        "95533": "建设银行",
        "95599": "农业银行",
    }
    for number, label in expected.items():
        actual = lookup(destination.read_bytes(), number)
        if actual != label:
            raise ValueError(f"Validation failed for {number}: {actual!r} != {label!r}")

    print(
        f"Built {len(records)} special-number entries from {len(rows)} source rows "
        f"({collisions} same-priority label collisions); {len(output)} bytes."
    )


def lookup(data: bytes, number: str):
    _, index_offset, count = struct.unpack_from("<4sII", data, 0)
    low, high = 0, count - 1
    query = number.encode("ascii")
    while low <= high:
        middle = low + (high - low) // 2
        position = index_offset + middle * INDEX_RECORD_SIZE
        stored = data[position:position + KEY_WIDTH].split(b"\0", 1)[0]
        if query < stored:
            high = middle - 1
        elif query > stored:
            low = middle + 1
        else:
            offset = struct.unpack_from("<I", data, position + KEY_WIDTH)[0]
            end = data.find(b"\0", offset)
            if end < 0:
                raise ValueError("Unterminated label")
            return data[offset:end].decode("utf-8")
    return None


def verify(path: Path):
    data = path.read_bytes()
    if len(data) < HEADER_SIZE:
        raise ValueError("Special-number index is truncated")
    magic, index_offset, count = struct.unpack_from("<4sII", data, 0)
    if magic != MAGIC or index_offset != HEADER_SIZE or count <= 0:
        raise ValueError("Invalid special-number index header")
    data_start = index_offset + count * INDEX_RECORD_SIZE
    if data_start >= len(data):
        raise ValueError("Invalid special-number index boundaries")

    previous = None
    for i in range(count):
        position = index_offset + i * INDEX_RECORD_SIZE
        key_bytes = data[position:position + KEY_WIDTH]
        key = key_bytes.split(b"\0", 1)[0]
        if not key or any(c < 48 or c > 57 for c in key):
            raise ValueError(f"Invalid index key at record {i}")
        if previous is not None and key <= previous:
            raise ValueError("Special-number keys are not strictly sorted")
        previous = key

        label_offset = struct.unpack_from("<I", data, position + KEY_WIDTH)[0]
        if label_offset < data_start or label_offset >= len(data):
            raise ValueError(f"Invalid label offset at record {i}")
        label_end = data.find(b"\0", label_offset)
        if label_end < 0 or label_end - label_offset >= 256:
            raise ValueError(f"Invalid label at record {i}")
        data[label_offset:label_end].decode("utf-8")

    for number in ("12530", "10086", "95588", "95533", "95599"):
        if not lookup(data, number):
            raise ValueError(f"Missing required special-number entry: {number}")


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--verify", type=Path, help="Verify an already-built index")
    parser.add_argument("source", type=Path, nargs="?", help="SQLite source DB")
    parser.add_argument("destination", type=Path, nargs="?", help="Output compact index")
    args = parser.parse_args()
    if args.verify:
        verify(args.verify)
    elif args.source and args.destination:
        build(args.source, args.destination)
    else:
        parser.error("provide SOURCE DESTINATION or --verify FILE")

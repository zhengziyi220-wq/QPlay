#!/usr/bin/env python3
"""Decode plain QP2 diagnostic QR text locally (QPlay fork).
Pass the codes as arguments, or --file path containing one code per line.
No URLs, network requests or persistent session data are used.
"""
import argparse
import base64
import hashlib
import re
import sys
import zlib

MAX_REPORT_BYTES = 48 * 1024
MAX_CHUNK_CHARS = 1800
MAX_CHUNKS = 8
CHUNK_RE = re.compile(r"QP2:([A-F0-9]{64}):([1-8]):([0-7]):([A-Z2-7]{1,1800})")


def decode(texts):
    chunks = {}
    identity = total = None
    for item in texts:
        if not item.strip():
            continue
        m = CHUNK_RE.fullmatch(item.strip())
        if not m:
            raise ValueError("Invalid QP2 chunk")
        digest, n, idx, payload = m.groups()
        n, idx = int(n), int(idx)
        if idx >= n or (idx < n - 1 and len(payload) != MAX_CHUNK_CHARS):
            raise ValueError("Invalid chunk index or length")
        if total is None:
            identity, total = digest, n
        if digest != identity or n != total:
            raise ValueError("Different reports cannot be combined")
        if idx in chunks and chunks[idx] != payload:
            raise ValueError("Conflicting duplicate chunk")
        chunks[idx] = payload
    if total is None or len(chunks) != total:
        raise ValueError("Incomplete QP2 report")
    joined = "".join(chunks[i] for i in range(total))
    raw = base64.b32decode(joined + "=" * (-len(joined) % 8))
    if base64.b32encode(raw).decode("ascii").rstrip("=") != joined:
        raise ValueError("Noncanonical Base32")
    if hashlib.sha256(raw).hexdigest().upper() != identity:
        raise ValueError("Report checksum mismatch")
    inflater = zlib.decompressobj(-15)
    report = inflater.decompress(raw, MAX_REPORT_BYTES + 1)
    if len(report) > MAX_REPORT_BYTES or inflater.unconsumed_tail or inflater.unused_data or not inflater.eof:
        raise ValueError("Oversized or invalid compressed report")
    return report.decode("utf-8")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("codes", nargs="*")
    parser.add_argument("--file", help="Read one code per line from local file")
    args = parser.parse_args()
    items = args.codes
    try:
        if args.file:
            with open(args.file, encoding="utf-8") as source:
                raw = source.read(32 * 1024 + 1)
            if len(raw) > 32 * 1024:
                raise ValueError("Input file too large")
            items += raw.splitlines()
        print(decode(items))
    except (ValueError, OSError, zlib.error) as exc:
        parser.exit(1, "Decode failed: %s\n" % exc)


if __name__ == "__main__":
    main()

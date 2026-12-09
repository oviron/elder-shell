#!/usr/bin/env python3
"""Generate Ed25519 keys or print the X-Signature for exact JSON file bytes."""

import argparse
import base64
import json
import os
from pathlib import Path
import subprocess
import sys


def generate_key(path: Path) -> None:
    fd = os.open(path, os.O_CREAT | os.O_EXCL | os.O_WRONLY, 0o600)
    try:
        with os.fdopen(fd, "wb") as output:
            subprocess.run(["openssl", "genpkey", "-algorithm", "Ed25519"], stdout=output, check=True)
        public = subprocess.check_output(
            ["openssl", "pkey", "-in", str(path), "-pubout", "-outform", "DER"]
        )
    except Exception:
        path.unlink()
        raise
    print(base64.b64encode(public).decode("ascii"))


def sign(key: Path, payload: Path) -> None:
    with payload.open(encoding="utf-8") as source:
        if not isinstance(json.load(source), dict):
            raise ValueError("Expected a JSON object")
    signature = subprocess.check_output(
        ["openssl", "pkeyutl", "-sign", "-rawin", "-inkey", str(key), "-in", str(payload)]
    )
    if len(signature) != 64:
        raise ValueError("Expected an Ed25519 private key")
    print(base64.b64encode(signature).decode("ascii"))


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest="command", required=True)
    generate = commands.add_parser("generate-key")
    generate.add_argument("key", type=Path)
    signing = commands.add_parser("sign")
    signing.add_argument("key", type=Path)
    signing.add_argument("payload", type=Path)
    options = parser.parse_args()
    try:
        if options.command == "generate-key":
            generate_key(options.key)
        else:
            sign(options.key, options.payload)
    except (OSError, ValueError, subprocess.CalledProcessError) as error:
        print(f"Signing tool: {error}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())

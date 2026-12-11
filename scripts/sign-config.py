#!/usr/bin/env python3
"""Ed25519 keys and signatures for elder-shell configs, and admin PIN hashes.

Commands:
  generate-key KEY            create a PKCS#8 PEM private key (mode 0600) and print the
                              Base64 DER SubjectPublicKeyInfo for -PelderConfigPublicKey
  sign KEY PAYLOAD            validate a config.json, update.json or commands.json and print the
                              Base64 X-Signature over the exact file bytes (the app verifies the
                              raw HTTP body)
  hash-pin [--iterations N]   read a PIN without echo and print adminPinHash in the format
                              pbkdf2-sha256$<iterations>$<base64 salt>$<base64 hash>

Uses the `cryptography` package when available and falls back to OpenSSL 3+ (LibreSSL, e.g.
/usr/bin/openssl on macOS, lacks `pkeyutl -rawin` and is rejected).
"""

import argparse
import base64
import getpass
import hashlib
import json
import os
import re
import secrets
import shutil
import subprocess
import sys
from pathlib import Path

try:  # Optional dependency; OpenSSL 3 is the fallback.
    from cryptography.hazmat.primitives import serialization
    from cryptography.hazmat.primitives.asymmetric.ed25519 import Ed25519PrivateKey
except ImportError:  # pragma: no cover - depends on the environment
    serialization = None
    Ed25519PrivateKey = None

# Mirrors validateConfig() / verifyPin() in app/src/main/java/io/github/oviron/eldershell/Configuration.kt.
TILE_TYPES = {
    "LAUNCH_APP", "DIALER", "CAMERA", "CALCULATOR",
    "BUILT_IN_PHOTOS", "BUILT_IN_MAGNIFIER", "EMERGENCY_DIAL", "WAIT_FOR_CALL_TOGGLE",
}
PHONE = re.compile(r"\+[1-9][0-9]{6,14}")
LABEL_MAX = 24
MAX_GRID_ROWS = 4
TILE_ID = re.compile(r"[a-zA-Z0-9_-]{1,48}")
PIN_ITERATIONS_MIN = 100_000
PIN_ITERATIONS_MAX = 1_000_000
PIN_ITERATIONS_DEFAULT = 200_000
PIN_SALT_BYTES = 16
ED25519_SIGNATURE_BYTES = 64


class ToolError(Exception):
    """Expected failure with a user-facing message."""


def openssl3() -> str:
    path = shutil.which("openssl")
    if path is None:
        raise ToolError("install the Python 'cryptography' package or OpenSSL 3+")
    version = subprocess.run([path, "version"], capture_output=True, text=True, check=True).stdout.strip()
    match = re.match(r"OpenSSL (\d+)\.", version)
    if not match or int(match.group(1)) < 3:
        raise ToolError(f"OpenSSL 3+ is required for Ed25519 raw signing, found: {version}")
    return path


def reject_constant(name: str):
    raise ValueError(f"non-standard JSON constant {name}")


def unique_object(pairs):
    result = {}
    for key, value in pairs:
        if key in result:
            raise ValueError(f"duplicate JSON key {key!r}")
        result[key] = value
    return result


def validate_config(raw: bytes) -> dict:
    """Basic schema checks so that a config the app would reject is never signed."""
    try:
        config = json.loads(raw.decode("utf-8"), object_pairs_hook=unique_object, parse_constant=reject_constant)
    except (UnicodeDecodeError, ValueError) as error:
        raise ToolError(f"payload is not valid UTF-8 JSON: {error}") from error
    if not isinstance(config, dict):
        raise ToolError("payload must be a JSON object")
    version = config.get("version")
    if not isinstance(version, int) or isinstance(version, bool) or version < 0:
        raise ToolError("'version' must be a non-negative integer")
    columns = config.get("ui", {}).get("columns", 2)
    if columns not in (2, 3):
        raise ToolError("'ui.columns' must be 2 or 3")
    ids = set()

    def check_id(kind: str, index: int, item) -> str:
        if not isinstance(item, dict):
            raise ToolError(f"{kind} #{index} must be an object")
        item_id = item.get("id")
        if not isinstance(item_id, str) or not TILE_ID.fullmatch(item_id):
            raise ToolError(f"{kind} #{index}: invalid 'id'")
        if item_id in ids:
            raise ToolError(f"{kind} #{index}: duplicate id {item_id!r}")
        ids.add(item_id)
        return item_id

    def check_text(kind: str, item_id: str, value) -> None:
        if not isinstance(value, str) or not value.strip() or len(value) > LABEL_MAX:
            raise ToolError(f"{kind} {item_id!r}: text must be 1-{LABEL_MAX} characters")

    contacts = config.get("contacts", [])
    if not isinstance(contacts, list) or len(contacts) > 4:
        raise ToolError("'contacts' must be a list of at most 4 contacts")
    for index, contact in enumerate(contacts):
        contact_id = check_id("contact", index, contact)
        check_text("contact", contact_id, contact.get("name"))
        if not isinstance(contact.get("phone"), str) or not PHONE.fullmatch(contact["phone"]):
            raise ToolError(f"contact {contact_id!r}: 'phone' must be in +E.164 form")

    sections = {}
    for name in ("apps", "moreApps"):
        tiles = config.get(name, [])
        if not isinstance(tiles, list):
            raise ToolError(f"'{name}' must be a list")
        for index, tile in enumerate(tiles):
            tile_id = check_id(name, index, tile)
            if tile.get("type") not in TILE_TYPES:
                raise ToolError(f"tile {tile_id!r}: unknown type {tile.get('type')!r}")
            check_text("tile", tile_id, tile.get("label"))
        sections[name] = tiles
    slots = columns * MAX_GRID_ROWS
    if len(sections["apps"]) + (1 if sections["moreApps"] else 0) > slots or len(sections["moreApps"]) > slots:
        raise ToolError(f"'apps' (plus the 'Ещё' folder) and 'moreApps' must fit {slots} grid slots")
    all_tiles = sections["apps"] + sections["moreApps"]
    if not contacts and not any(tile["type"] in ("DIALER", "EMERGENCY_DIAL") for tile in all_tiles):
        raise ToolError("a contact, a DIALER or an EMERGENCY_DIAL tile is required")
    pin_hash = config.get("adminPinHash", "")
    if pin_hash and not pin_hash.startswith("pbkdf2-sha256$"):
        raise ToolError("'adminPinHash' must be produced by the hash-pin command")
    return config


def generate_key(path: Path) -> None:
    fd = os.open(path, os.O_CREAT | os.O_EXCL | os.O_WRONLY, 0o600)
    try:
        with os.fdopen(fd, "wb") as output:
            if Ed25519PrivateKey is not None:
                key = Ed25519PrivateKey.generate()
                output.write(key.private_bytes(
                    serialization.Encoding.PEM, serialization.PrivateFormat.PKCS8, serialization.NoEncryption()))
                public = key.public_key().public_bytes(
                    serialization.Encoding.DER, serialization.PublicFormat.SubjectPublicKeyInfo)
            else:
                openssl = openssl3()
                subprocess.run([openssl, "genpkey", "-algorithm", "Ed25519"], stdout=output, check=True)
                output.flush()
                public = subprocess.check_output([openssl, "pkey", "-in", str(path), "-pubout", "-outform", "DER"])
    except BaseException:
        path.unlink(missing_ok=True)
        raise
    print(base64.b64encode(public).decode("ascii"))


def validate_update_manifest(payload: bytes) -> dict:
    try:
        manifest = json.loads(payload.decode("utf-8"), object_pairs_hook=unique_object, parse_constant=reject_constant)
    except (UnicodeDecodeError, ValueError) as error:
        raise ToolError(f"invalid JSON: {error}") from error
    if not isinstance(manifest, dict):
        raise ToolError("update manifest must be a JSON object")
    version = manifest.get("manifestVersion")
    if isinstance(version, bool) or not isinstance(version, int) or version < 0:
        raise ToolError("'manifestVersion' must be a non-negative integer")
    packages = manifest.get("packages")
    if not isinstance(packages, list) or not packages:
        raise ToolError("'packages' must be a non-empty list")
    for index, pkg in enumerate(packages):
        if not isinstance(pkg, dict) or not isinstance(pkg.get("packageName"), str) or not pkg["packageName"]:
            raise ToolError(f"package #{index}: missing 'packageName'")
        vc = pkg.get("versionCode")
        if isinstance(vc, bool) or not isinstance(vc, int) or vc <= 0:
            raise ToolError(f"package #{index}: 'versionCode' must be a positive integer")
        files = pkg.get("files")
        if not isinstance(files, list) or not files:
            raise ToolError(f"package #{index}: 'files' must be a non-empty list")
    return manifest


COMMAND_TYPES = {"REBOOT", "MAINTENANCE", "SUPPORT_START", "SUPPORT_STOP", "MESSAGE", "SYNC"}


def validate_commands(batch: dict) -> dict:
    """Mirrors validateCommand()/commandsToRun() in RemoteControl.kt (structure and order only)."""
    commands = batch.get("commands")
    if not isinstance(commands, list) or len(commands) > 32:
        raise ToolError("'commands' must be a list of at most 32 commands")
    previous = 0
    for index, command in enumerate(commands):
        if not isinstance(command, dict) or command.get("type") not in COMMAND_TYPES:
            raise ToolError(f"command #{index}: unknown type")
        seq = command.get("seq")
        if isinstance(seq, bool) or not isinstance(seq, int) or seq <= previous:
            raise ToolError(f"command #{index}: 'seq' must be a positive integer, increasing")
        previous = seq
        if not isinstance(command.get("expiresAtEpochMs"), int):
            raise ToolError(f"command #{index}: 'expiresAtEpochMs' is required")
    return batch


def validate_payload(payload: bytes) -> dict:
    try:
        obj = json.loads(payload.decode("utf-8"), object_pairs_hook=unique_object, parse_constant=reject_constant)
    except (UnicodeDecodeError, ValueError) as error:
        raise ToolError(f"invalid JSON: {error}") from error
    if isinstance(obj, dict) and "manifestVersion" in obj and "packages" in obj:
        return validate_update_manifest(payload)
    if isinstance(obj, dict) and set(obj) == {"commands"}:
        return validate_commands(obj)
    return validate_config(payload)


def sign(key_path: Path, payload_path: Path) -> None:
    payload = payload_path.read_bytes()
    validate_payload(payload)
    if Ed25519PrivateKey is not None:
        key = serialization.load_pem_private_key(key_path.read_bytes(), password=None)
        if not isinstance(key, Ed25519PrivateKey):
            raise ToolError("expected an Ed25519 private key")
        signature = key.sign(payload)
    else:
        signature = subprocess.check_output(
            [openssl3(), "pkeyutl", "-sign", "-rawin", "-inkey", str(key_path), "-in", str(payload_path)])
    if len(signature) != ED25519_SIGNATURE_BYTES:
        raise ToolError("expected an Ed25519 private key")
    print(base64.b64encode(signature).decode("ascii"))


def encode_pin_hash(pin: str, iterations: int, salt: bytes) -> str:
    """Same derivation as verifyPin(): PBKDF2-HMAC-SHA256, 256-bit output, standard Base64."""
    if not re.fullmatch(r"[0-9]{4,16}", pin):
        raise ToolError("PIN must be 4 to 16 digits")
    if not PIN_ITERATIONS_MIN <= iterations <= PIN_ITERATIONS_MAX:
        raise ToolError(f"iterations must be within {PIN_ITERATIONS_MIN}..{PIN_ITERATIONS_MAX}")
    if not 16 <= len(salt) <= 64:
        raise ToolError("salt must be 16 to 64 bytes")
    digest = hashlib.pbkdf2_hmac("sha256", pin.encode("utf-8"), salt, iterations, dklen=32)
    encode = lambda value: base64.b64encode(value).decode("ascii")  # noqa: E731
    return f"pbkdf2-sha256${iterations}${encode(salt)}${encode(digest)}"


def hash_pin(iterations: int) -> None:
    if not sys.stdin.isatty():
        raise ToolError("hash-pin reads the PIN from a terminal; refusing piped input")
    pin = getpass.getpass("Admin PIN (4-16 digits): ")
    if pin != getpass.getpass("Repeat PIN: "):
        raise ToolError("PINs do not match")
    print(encode_pin_hash(pin, iterations, secrets.token_bytes(PIN_SALT_BYTES)))


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    commands = parser.add_subparsers(dest="command", required=True)
    generate = commands.add_parser("generate-key", help="create a new Ed25519 signing key")
    generate.add_argument("key", type=Path)
    signing = commands.add_parser("sign", help="validate and sign a config, update manifest or command file")
    signing.add_argument("key", type=Path)
    signing.add_argument("payload", type=Path)
    pin = commands.add_parser("hash-pin", help="print an adminPinHash value")
    pin.add_argument("--iterations", type=int, default=PIN_ITERATIONS_DEFAULT)
    options = parser.parse_args()
    try:
        if options.command == "generate-key":
            generate_key(options.key)
        elif options.command == "sign":
            sign(options.key, options.payload)
        else:
            hash_pin(options.iterations)
    except (OSError, ValueError, ToolError, subprocess.CalledProcessError) as error:
        print(f"sign-config: {error}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())

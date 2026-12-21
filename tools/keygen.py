#!/usr/bin/env python3
"""Generate offline MediaDownloader Pro license keys.

Key format: MDPRO1-<payloadBase64Url>.<signatureBase64Url>

The payload is signed with Ed25519. Keep the private key OUTSIDE Git
(for example in ~/.mediadownloader-license/private_key.pem), and pass its
path with --private-key or the MDPRO_LICENSE_PRIVATE_KEY environment variable.
Never commit, share, or paste the private key into the app.
"""

from __future__ import annotations

import argparse
import base64
import json
import os
import re
import sys
import time
from pathlib import Path

try:
    from cryptography.hazmat.primitives import serialization
    from cryptography.hazmat.primitives.asymmetric.ed25519 import Ed25519PrivateKey
except ImportError as exc:  # pragma: no cover
    print(
        "Missing dependency: install it with 'python -m pip install cryptography'",
        file=sys.stderr,
    )
    raise SystemExit(2) from exc

PREFIX = "MDPRO1-"
DEFAULT_PACKAGE = "com.mediadownloader"
DEVICE_HASH_RE = re.compile(r"^[0-9a-fA-F]{8,64}$")
HEX_SEED_RE = re.compile(r"^[0-9a-fA-F]{64}$")


def base64url_encode(data: bytes) -> str:
    return base64.urlsafe_b64encode(data).rstrip(b"=").decode("ascii")


def load_private_key(value: str | None) -> Ed25519PrivateKey:
    source = value or os.environ.get("MDPRO_LICENSE_PRIVATE_KEY")
    if not source:
        raise SystemExit(
            "Private key not provided. Use --private-key PATH or set "
            "MDPRO_LICENSE_PRIVATE_KEY. Keep the key outside Git."
        )
    source = source.strip()
    if "BEGIN" in source:
        key_bytes = source.encode("utf-8")
    else:
        path = Path(source).expanduser()
        if path.is_file():
            key_bytes = path.read_bytes()
        elif HEX_SEED_RE.fullmatch(source):
            return Ed25519PrivateKey.from_private_bytes(bytes.fromhex(source))
        else:
            raise SystemExit(f"Private key file not found: {path}")
    try:
        key = serialization.load_pem_private_key(key_bytes, password=None)
    except Exception as exc:
        raise SystemExit(f"Could not load private key: {exc}") from exc
    if not isinstance(key, Ed25519PrivateKey):
        raise SystemExit("Private key must be an Ed25519 key")
    return key


def public_key_b64url(key: Ed25519PrivateKey) -> str:
    raw = key.public_key().public_bytes(
        encoding=serialization.Encoding.Raw,
        format=serialization.PublicFormat.Raw,
    )
    return base64url_encode(raw)


def build_payload(package: str, days: int | None, lifetime: bool, dev: str, now: int) -> dict:
    if lifetime:
        exp = 0
    else:
        if days is None or days <= 0:
            raise SystemExit("Specify --days with a positive number, or --lifetime")
        exp = now + days * 86400
    return {
        "v": 1,
        "plan": "pro",
        "pkg": package,
        "exp": exp,
        "dev": dev,
    }


def main() -> int:
    parser = argparse.ArgumentParser(
        description="Generate offline MediaDownloader Pro MDPRO1 license keys.",
        epilog=(
            "Security: keep the Ed25519 private key outside Git and never ship it "
            "inside the APK. Only the matching public key belongs in "
            "LicenseKeyAlgorithm.PUBLIC_KEY_BASE64URL."
        ),
    )
    parser.add_argument(
        "--private-key",
        help="Path to Ed25519 PEM private key (or 64-char hex seed). "
        "Defaults to MDPRO_LICENSE_PRIVATE_KEY.",
    )
    parser.add_argument("--pkg", default=DEFAULT_PACKAGE, help="Target applicationId/package")
    parser.add_argument("--days", type=int, help="Days until expiry (mutually exclusive with --lifetime)")
    parser.add_argument("--lifetime", action="store_true", help="Create a non-expiring (exp=0) key")
    parser.add_argument(
        "--device-hash",
        default="",
        help="Optional device SHA-256 hash prefix to bind the key to one device",
    )
    parser.add_argument(
        "--now",
        type=int,
        default=None,
        help="Override current epoch seconds (useful for testing)",
    )
    parser.add_argument(
        "--show-public-key",
        action="store_true",
        help="Print the Base64URL public key and exit",
    )
    args = parser.parse_args()

    if not args.pkg.strip():
        raise SystemExit("--pkg must not be empty")
    if args.lifetime and args.days is not None:
        raise SystemExit("Use either --days or --lifetime, not both")
    if not args.show_public_key and args.days is None and not args.lifetime:
        raise SystemExit("Specify --days N or --lifetime")

    dev = args.device_hash.strip().lower()
    if dev and not DEVICE_HASH_RE.fullmatch(dev):
        raise SystemExit("--device-hash must be 8-64 hex characters")

    key = load_private_key(args.private_key)
    if args.show_public_key:
        print(public_key_b64url(key))
        return 0

    now = int(args.now) if args.now is not None else int(time.time())
    payload = build_payload(args.pkg.strip(), args.days, args.lifetime, dev, now)
    payload_bytes = json.dumps(
        payload,
        separators=(",", ":"),
        ensure_ascii=True,
    ).encode("utf-8")
    signature = key.sign(payload_bytes)
    license_key = (
        PREFIX
        + base64url_encode(payload_bytes)
        + "."
        + base64url_encode(signature)
    )
    print(license_key)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())

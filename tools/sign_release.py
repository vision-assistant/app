"""Sign and verify Vision Assistant OTA release channel manifests using pure-Python RFC 8032 Ed25519.

This tool uses only the Python standard library so CI/release operators need no external crypto packages.
Signing keys are never stored in the repository; supply a 32-byte hex seed via --key-file or --key-env.
"""
from __future__ import annotations

import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import secrets
import sys
from typing import Any


# RFC 8032 Section 5.1 Ed25519 domain parameters.
_P = (1 << 255) - 19
_L = (1 << 252) + 27742317777372353535851937790883648493
_D = (-121665 * pow(121666, _P - 2, _P)) % _P
_SQRT_M1 = pow(2, (_P - 1) // 4, _P)
_BY = (4 * pow(5, _P - 2, _P)) % _P


def _recover_x(y: int, sign: int) -> int | None:
    if y >= _P:
        return None
    y2 = (y * y) % _P
    u = (y2 - 1) % _P
    v = (_D * y2 + 1) % _P
    if v == 0:
        return None
    v3 = pow(v, 3, _P)
    v7 = (v3 * v3 * v) % _P
    x = (u * v3 * pow((u * v7) % _P, (_P - 5) // 8, _P)) % _P
    check = (v * x * x) % _P
    if check != u:
        if check == (-u) % _P:
            x = (x * _SQRT_M1) % _P
        else:
            return None
    if x == 0 and sign == 1:
        return None
    if (x & 1) != sign:
        x = _P - x
    return x


_BX = _recover_x(_BY, 0)
assert _BX is not None
_BASE = (_BX, _BY, 1, (_BX * _BY) % _P)
_IDENTITY = (0, 1, 1, 0)


def _point_add(p: tuple[int, int, int, int], q: tuple[int, int, int, int]) -> tuple[int, int, int, int]:
    x1, y1, z1, t1 = p
    x2, y2, z2, t2 = q
    a = ((y1 - x1) * (y2 - x2)) % _P
    b = ((y1 + x1) * (y2 + x2)) % _P
    c = (2 * _D * t1 * t2) % _P
    d = (2 * z1 * z2) % _P
    e = (b - a) % _P
    f = (d - c) % _P
    g = (d + c) % _P
    h = (b + a) % _P
    return ((e * f) % _P, (g * h) % _P, (f * g) % _P, (e * h) % _P)


def _scalar_mult(s: int, point: tuple[int, int, int, int] = _BASE) -> tuple[int, int, int, int]:
    acc = _IDENTITY
    addend = point
    k = s
    while k > 0:
        if k & 1:
            acc = _point_add(acc, addend)
        addend = _point_add(addend, addend)
        k >>= 1
    return acc


def _encode_point(point: tuple[int, int, int, int]) -> bytes:
    x, y, z, _ = point
    inv_z = pow(z, _P - 2, _P)
    ax = (x * inv_z) % _P
    ay = (y * inv_z) % _P
    out = bytearray(ay.to_bytes(32, "little"))
    out[31] |= (ax & 1) << 7
    return bytes(out)


def _decode_point(raw: bytes) -> tuple[int, int, int, int] | None:
    if len(raw) != 32:
        return None
    y_val = int.from_bytes(raw, "little") & ((1 << 255) - 1)
    sign = (raw[31] >> 7) & 1
    x = _recover_x(y_val, sign)
    if x is None:
        return None
    return (x, y_val, 1, (x * y_val) % _P)


def _points_equal(p: tuple[int, int, int, int], q: tuple[int, int, int, int]) -> bool:
    x1, y1, z1, _ = p
    x2, y2, z2, _ = q
    return ((x1 * z2 - x2 * z1) % _P == 0) and ((y1 * z2 - y2 * z1) % _P == 0)


def _expand_seed(seed: bytes) -> tuple[int, bytes]:
    if len(seed) != 32:
        raise ValueError("Ed25519 private seed must be 32 bytes")
    h = hashlib.sha512(seed).digest()
    a_bytes = bytearray(h[:32])
    a_bytes[0] &= 248
    a_bytes[31] &= 127
    a_bytes[31] |= 64
    return int.from_bytes(a_bytes, "little"), h[32:]


def ed25519_public_key(seed: bytes) -> bytes:
    a, _ = _expand_seed(seed)
    return _encode_point(_scalar_mult(a))


def ed25519_sign(seed: bytes, message: bytes) -> bytes:
    a, prefix = _expand_seed(seed)
    pk = _encode_point(_scalar_mult(a))
    r = int.from_bytes(hashlib.sha512(prefix + message).digest(), "little") % _L
    r_point = _encode_point(_scalar_mult(r))
    k = int.from_bytes(hashlib.sha512(r_point + pk + message).digest(), "little") % _L
    s = (r + k * a) % _L
    return r_point + s.to_bytes(32, "little")


def ed25519_verify(public_key: bytes, message: bytes, signature: bytes) -> bool:
    if len(public_key) != 32 or len(signature) != 64:
        return False
    a_point = _decode_point(public_key)
    r_point = _decode_point(signature[:32])
    if a_point is None or r_point is None:
        return False
    # Reject identity / small-order torsion public key.
    if _points_equal(_scalar_mult(8, a_point), _IDENTITY):
        return False
    s = int.from_bytes(signature[32:], "little")
    if s >= _L:
        return False
    k = int.from_bytes(hashlib.sha512(signature[:32] + public_key + message).digest(), "little") % _L
    lhs = _scalar_mult(s, _BASE)
    rhs = _point_add(r_point, _scalar_mult(k, a_point))
    return _points_equal(lhs, rhs)


_TOKEN_RE = re.compile(r"^[0-9A-Za-z_.-]+$")
_REPO_RE = re.compile(r"^[A-Za-z0-9_-]+/[A-Za-z0-9_.-]+$")
_HEX40_RE = re.compile(r"^[0-9a-f]{40}$")
_HEX64_RE = re.compile(r"^[0-9a-f]{64}$")


def _safe_catalog_path(path: str) -> bool:
    if not path.startswith("manifests/") or not path.endswith(".json"):
        return False
    if not re.fullmatch(r"[\w.+/-]+", path, re.ASCII):
        return False
    return all(part not in ("", ".", "..") for part in path.split("/"))


def canonical_manifest_payload(manifest: dict[str, Any]) -> bytes:
    """Build the unambiguous UTF-8 byte string covered by Ed25519."""
    channel = str(manifest["channel"])
    repository = str(manifest["repository"])
    active_version = str(manifest["activeVersion"])
    revision = str(manifest["revision"]).lower()
    active_catalog = str(manifest["activeCatalog"])
    catalog_sha = str(manifest["catalogSha256"]).lower()
    qnn_sdk_abi = str(manifest["qnnSdkAbi"])
    catalog_seq = int(manifest["catalogSeq"])
    min_app_vc = int(manifest["minAppVersionCode"])
    max_app_vc = int(manifest.get("maxAppVersionCode") or 0)

    if not _TOKEN_RE.fullmatch(channel):
        raise ValueError(f"Invalid channel: {channel!r}")
    if not _REPO_RE.fullmatch(repository):
        raise ValueError(f"Invalid repository: {repository!r}")
    if not _TOKEN_RE.fullmatch(active_version):
        raise ValueError(f"Invalid activeVersion: {active_version!r}")
    if not _HEX40_RE.fullmatch(revision):
        raise ValueError(f"Invalid revision SHA: {revision!r}")
    if not _safe_catalog_path(active_catalog):
        raise ValueError(f"Invalid activeCatalog path: {active_catalog!r}")
    if not _HEX64_RE.fullmatch(catalog_sha):
        raise ValueError(f"Invalid catalogSha256: {catalog_sha!r}")
    if not _TOKEN_RE.fullmatch(qnn_sdk_abi):
        raise ValueError(f"Invalid qnnSdkAbi: {qnn_sdk_abi!r}")
    if catalog_seq < 1:
        raise ValueError(f"catalogSeq must be >= 1, got {catalog_seq}")
    if min_app_vc < 1 or (max_app_vc != 0 and max_app_vc < min_app_vc):
        raise ValueError("Invalid appVersionCode bounds")

    lines = [
        "va-ota-manifest-v1",
        f"channel={channel}",
        f"repository={repository}",
        f"catalogSeq={catalog_seq}",
        f"activeVersion={active_version}",
        f"revision={revision}",
        f"activeCatalog={active_catalog}",
        f"catalogSha256={catalog_sha}",
        f"minAppVersionCode={min_app_vc}",
        f"maxAppVersionCode={max_app_vc}",
        f"qnnSdkAbi={qnn_sdk_abi}",
    ]
    return "\n".join(lines).encode("utf-8")


def _load_seed(key_file: str | None, key_env: str | None) -> bytes:
    if bool(key_file) == bool(key_env):
        raise ValueError("Specify exactly one of --key-file or --key-env")
    if key_file:
        raw_hex = Path(key_file).read_text(encoding="utf-8").strip()
    else:
        assert key_env is not None
        raw_hex = os.environ.get(key_env, "").strip()
        if not raw_hex:
            raise ValueError(f"Environment variable {key_env} is empty or unset")
    if not _HEX64_RE.fullmatch(raw_hex.lower()):
        raise ValueError("Signing seed must be 64 hexadecimal characters (32 bytes)")
    return bytes.fromhex(raw_hex)


def cmd_keygen(args: argparse.Namespace) -> int:
    out_path = Path(args.out_key_file)
    if out_path.exists() and not args.force:
        raise FileExistsError(f"Refusing to overwrite existing key file: {out_path}")
    out_path.parent.mkdir(parents=True, exist_ok=True)
    seed = secrets.token_bytes(32)
    out_path.write_text(seed.hex() + "\n", encoding="utf-8")
    try:
        os.chmod(out_path, 0o600)
    except OSError:
        pass
    pub = ed25519_public_key(seed).hex()
    print(f"Wrote private seed to {out_path}")
    print(f"otaPublicKeyEd25519={pub}")
    return 0


def cmd_sign(args: argparse.Namespace) -> int:
    catalog_bytes = Path(args.catalog).read_bytes()
    catalog = json.loads(catalog_bytes)
    if catalog.get("schemaVersion") != 1:
        raise ValueError("Unsupported catalog schemaVersion")
    repository = catalog["repository"]
    active_version = catalog["version"]
    toolchain = catalog.get("toolchain", {})
    qnn_sdk_abi = args.qnn_sdk_abi or toolchain.get("qairt")
    if not qnn_sdk_abi:
        raise ValueError("Missing qnnSdkAbi (not passed via --qnn-sdk-abi or catalog.toolchain.qairt)")
    catalog_sha = hashlib.sha256(catalog_bytes).hexdigest()

    seed = _load_seed(args.key_file, args.key_env)
    pub = ed25519_public_key(seed)

    manifest: dict[str, Any] = {
        "schemaVersion": 1,
        "channel": args.channel,
        "status": "active",
        "repository": repository,
        "catalogSeq": args.catalog_seq,
        "activeVersion": active_version,
        "revision": args.revision.lower(),
        "activeCatalog": args.active_catalog,
        "catalogSha256": catalog_sha,
        "minAppVersionCode": args.min_app_version_code,
        "maxAppVersionCode": args.max_app_version_code,
        "qnnSdkAbi": qnn_sdk_abi,
    }
    payload = canonical_manifest_payload(manifest)
    sig = ed25519_sign(seed, payload)
    assert ed25519_verify(pub, payload, sig)
    manifest["signatureEd25519"] = sig.hex()

    out_path = Path(args.out)
    out_path.parent.mkdir(parents=True, exist_ok=True)
    out_path.write_text(json.dumps(manifest, indent=2) + "\n", encoding="utf-8")
    print(f"Signed {out_path} (seq={args.catalog_seq}, version={active_version}, sha256={catalog_sha[:12]}...)")
    return 0


def cmd_verify(args: argparse.Namespace) -> int:
    manifest = json.loads(Path(args.manifest).read_text(encoding="utf-8"))
    pub_hex = args.public_key.strip().lower()
    if not _HEX64_RE.fullmatch(pub_hex):
        raise ValueError("Public key must be 64 lowercase hex characters")
    sig_hex = str(manifest.get("signatureEd25519", "")).strip().lower()
    if len(sig_hex) != 128 or not re.fullmatch(r"[0-9a-f]{128}", sig_hex):
        raise ValueError("Missing or malformed signatureEd25519")
    payload = canonical_manifest_payload(manifest)
    if not ed25519_verify(bytes.fromhex(pub_hex), payload, bytes.fromhex(sig_hex)):
        raise ValueError("Ed25519 signature verification FAILED")
    if args.catalog:
        actual_sha = hashlib.sha256(Path(args.catalog).read_bytes()).hexdigest()
        if actual_sha != manifest["catalogSha256"]:
            raise ValueError(f"Catalog SHA mismatch: {actual_sha} != {manifest['catalogSha256']}")
    print(
        f"VERIFIED manifest channel={manifest['channel']} seq={manifest['catalogSeq']} "
        f"version={manifest['activeVersion']} abi={manifest['qnnSdkAbi']}"
    )
    return 0


def run_self_test() -> None:
    # Official RFC 8032 Section 7.1 vectors (TEST 1, TEST 2, TEST 3, TEST SHA(abc)).
    vectors = [
        (
            "9d61b19deffd5a60ba844af492ec2cc44449c5697b326919703bac031cae7f60",
            "d75a980182b10ab7d54bfed3c964073a0ee172f3daa62325af021a68f707511a",
            "",
            "e5564300c360ac729086e2cc806e828a84877f1eb8e5d974d873e06522490155"
            "5fb8821590a33bacc61e39701cf9b46bd25bf5f0595bbe24655141438e7a100b",
        ),
        (
            "4ccd089b28ff96da9db6c346ec114e0f5b8a319f35aba624da8cf6ed4fb8a6fb",
            "3d4017c3e843895a92b70aa74d1b7ebc9c982ccf2ec4968cc0cd55f12af4660c",
            "72",
            "92a009a9f0d4cab8720e820b5f642540a2b27b5416503f8fb3762223ebdb69da"
            "085ac1e43e15996e458f3613d0f11d8c387b2eaeb4302aeeb00d291612bb0c00",
        ),
        (
            "c5aa8df43f9f837bedb7442f31dcb7b166d38535076f094b85ce3a2e0b4458f7",
            "fc51cd8e6218a1a38da47ed00230f0580816ed13ba3303ac5deb911548908025",
            "af82",
            "6291d657deec24024827e69c3abe01a30ce548a284743a445e3680d7db5ac3ac"
            "18ff9b538d16f290ae67f760984dc6594a7c15e9716ed28dc027beceea1ec40a",
        ),
        (
            "833fe62409237b9d62ec77587520911e9a759cec1d19755b7da901b96dca3d42",
            "ec172b93ad5e563bf4932c70e1245034c35467ef2efd4d64ebf819683467e2bf",
            hashlib.sha512(b"abc").hexdigest(),
            "dc2a4459e7369633a52b1bf277839a00201009a3efbf3ecb69bea2186c26b589"
            "09351fc9ac90b3ecfdfbc7c66431e0303dca179c138ac17ad9bef1177331a704",
        ),
    ]
    for idx, (sk_hex, pk_hex, msg_hex, sig_hex) in enumerate(vectors, start=1):
        sk = bytes.fromhex(sk_hex)
        pk = bytes.fromhex(pk_hex)
        msg = bytes.fromhex(msg_hex)
        sig = bytes.fromhex(sig_hex)
        assert ed25519_public_key(sk) == pk, f"RFC 8032 vector {idx} pubkey mismatch"
        assert ed25519_sign(sk, msg) == sig, f"RFC 8032 vector {idx} signature mismatch"
        assert ed25519_verify(pk, msg, sig), f"RFC 8032 vector {idx} verify failed"
        bad_sig = bytearray(sig)
        bad_sig[-1] ^= 0x01
        assert not ed25519_verify(pk, msg, bytes(bad_sig)), "Tampered sig must fail"
        assert not ed25519_verify(pk, msg + b"\x00", sig), "Mutated msg must fail"

    # Reject non-canonical S >= L malleability attempt.
    sig2 = bytearray(bytes.fromhex(vectors[1][3]))
    s_malleable = int.from_bytes(sig2[32:], "little") + _L
    if s_malleable < (1 << 256):
        sig2[32:] = s_malleable.to_bytes(32, "little")
        assert not ed25519_verify(bytes.fromhex(vectors[1][1]), bytes.fromhex("72"), bytes(sig2))
    print("sign_release.py self-test OK (RFC 8032 Ed25519 vectors + tamper/malleability guards)")


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    sub = parser.add_subparsers(dest="cmd", required=True)

    p_keygen = sub.add_parser("keygen", help="Generate a 32-byte Ed25519 seed into a private key file")
    p_keygen.add_argument("--out-key-file", required=True)
    p_keygen.add_argument("--force", action="store_true")

    p_sign = sub.add_parser("sign", help="Sign a catalog release channel manifest")
    p_sign.add_argument("--catalog", required=True)
    p_sign.add_argument("--key-file")
    p_sign.add_argument("--key-env")
    p_sign.add_argument("--catalog-seq", required=True, type=int)
    p_sign.add_argument("--revision", required=True)
    p_sign.add_argument("--active-catalog", required=True)
    p_sign.add_argument("--min-app-version-code", type=int, default=1)
    p_sign.add_argument("--max-app-version-code", type=int, default=0)
    p_sign.add_argument("--qnn-sdk-abi")
    p_sign.add_argument("--channel", default="stable")
    p_sign.add_argument("--out", required=True)

    p_verify = sub.add_parser("verify", help="Verify a signed OTA channel manifest")
    p_verify.add_argument("--manifest", required=True)
    p_verify.add_argument("--public-key", required=True)
    p_verify.add_argument("--catalog")

    sub.add_parser("self-test", help="Run RFC 8032 Ed25519 verification tests")

    args = parser.parse_args()
    if args.cmd == "keygen":
        return cmd_keygen(args)
    if args.cmd == "sign":
        return cmd_sign(args)
    if args.cmd == "verify":
        return cmd_verify(args)
    if args.cmd == "self-test":
        run_self_test()
        return 0
    return 1


if __name__ == "__main__":
    sys.exit(main())

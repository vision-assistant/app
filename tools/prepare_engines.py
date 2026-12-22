"""Reproducible ARM64 JNI assets. Build helper, never runs on Android.

Only explicit lock entries can be emitted. No local SDK overrides. Archive and
library contents are checked independently before any destination is replaced.
"""
import argparse
import hashlib
import io
import json
import os
from pathlib import Path
import re
import tarfile
import urllib.request

ROOT = Path(__file__).resolve().parents[1]
LOCK = ROOT / "gradle/engines.json"


def verify(stream, info, label):
    data = stream.read(info["bytes"] + 1)
    if len(data) != info["bytes"] or hashlib.sha256(data).hexdigest() != info["sha256"]:
        raise ValueError(f"Wrong content: {label}")
    return data


def replace_verified(dest, data):
    tmp = dest.with_suffix(".pending")
    if dest.is_symlink() or tmp.is_symlink():
        raise ValueError("Symlinked output")
    try:
        tmp.write_bytes(data)
        tmp.replace(dest)
    finally:
        tmp.unlink(missing_ok=True)


def binaries(package, entry, lock, offline):
    cache = os.environ.get("VA_ENGINE_CACHE")
    if cache:
        # A private read-only directory of extracted libraries can be supplied for CI.
        for member, meta in entry["members"].items():
            src = Path(cache) / Path(package).name.removesuffix(".tar.gz") / Path(member).name
            with src.open("rb") as stream:
                yield member, verify(stream, meta, member)
        return
    if offline:
        raise FileNotFoundError(f"Set VA_ENGINE_CACHE to the verified extraction for {package}")
    url = f"https://huggingface.co/{lock['repo']}/resolve/{lock['revision']}/{package}"
    with urllib.request.urlopen(url, timeout=100) as resp:
        if resp.status != 200 or not resp.geturl().startswith("https://"):
            raise ValueError("Runtime archive response")
        buffer = verify(resp, entry, package)
    with tarfile.open(fileobj=io.BytesIO(buffer), mode="r:gz") as archive:
        for item in archive:
            key = item.name.removeprefix("./")
            if key not in entry["members"]:
                continue
            if not item.isfile() or item.size != entry["members"][key]["bytes"]:
                raise ValueError(f"Wrong entry: {key}")
            with archive.extractfile(item) as stream:
                yield key, verify(stream, entry["members"][key], key)


def prepare(target, offline):
    target = target.resolve()
    if target != (ROOT / "infrastructure-native/build/generated/engines").resolve() or not target.is_relative_to(ROOT):
        raise ValueError("Unexpected output directory")
    target /= "arm64-v8a"
    if target.is_symlink():
        raise ValueError("Symlinked ABI directory")
    target.mkdir(parents=True, exist_ok=True)
    lock = json.loads(LOCK.read_text(encoding="utf-8"))
    if (lock["repo"] != "truongan2795/vision-assistant-releases" or
            not re.fullmatch("[0-9a-f]{40}", lock["revision"])):
        raise ValueError("Unpinned repository")
    wanted = set()
    for key, entry in lock["archives"].items():
        if not re.fullmatch(r"runtime/arm64-v8a/v[0-9.]+/[\w.-]+\.tar\.gz", key):
            raise ValueError("Invalid archive path")
        present = True
        for name, member in entry["members"].items():
            if not re.fullmatch(r"lib/lib[\w.+-]+\.so", name) or name in wanted:
                raise ValueError(f"Invalid native library: {name}")
            wanted.add(name)
            file = target / Path(name).name
            if (not file.is_file() or file.is_symlink() or file.stat().st_size != member["bytes"] or
                    hashlib.sha256(file.read_bytes()).hexdigest() != member["sha256"]):
                present = False
        if present:
            continue
        found = set()
        for name, payload in binaries(key, entry, lock, offline):
            if name in found:
                raise ValueError(f"Repeated native library: {name}")
            found.add(name)
            replace_verified(target / Path(name).name, payload)
        if found != set(entry["members"]):
            raise ValueError(f"Missing native library in {key}")
    expected = {Path(name).name for name in wanted}
    if not expected or {p.name for p in target.iterdir()} != expected or set(target.parent.iterdir()) != {target}:
        raise ValueError("Unexpected contents in generated native directory. Clean build required.")
    print(f"Verified {len(wanted)} ARM64 libraries at {lock['revision'][:12]}")


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("target", type=Path)
    parser.add_argument("--offline", action="store_true")
    args = parser.parse_args()
    prepare(args.target, args.offline)

"""Verify the packaged ARM64 library, R8 entry points, release pins and test-only exclusions."""
from hashlib import sha256
import json
from pathlib import Path
import re
import struct
import sys
from zipfile import ZipFile

ROOT = Path(__file__).resolve().parent.parent
OUTPUT = ROOT / "app/build/outputs"
ABI = ROOT / "infrastructure-native/src/test/resources/jni.abi"
BRIDGE = "Lcom/visionassistant/data/nativebridge/NativeJniBridge;"
CALLBACK = BRIDGE[:-1] + "$TokenStreamCallback;"
RECEIVER = "Lcom/visionassistant/infrastructure/nativeapi/NativeVision$TokenCallback;"
JNI_PREFIX = "Java_" + BRIDGE[1:-1].replace("/", "_") + "_"
ALIGNMENT = 16 * 1024
TEST_CODE = re.compile(
    r"^(?:androidx\.benchmark\.|com\.visionassistant\.(?:application\.fixture\.|measurement\.|e2e\.|demo\.|"
    r"[^ ]*(?:ReplaySensors|AppJourneyTest|InteractivePreview|PreviewCatalog|ReleaseChannelDto|LoopbackCatalog|FullFeatureDemoTest|"
    r"InstalledPipelineTest|JourneyDriver|JourneyTimeline|StageExport|HostActivity|BenchmarkTest)))"
)


def require(ok, message):
    if not ok:
        raise SystemExit(message)


def inspect_elf(data, name):
    require(data[:6] == b"\x7fELF\x02\x01", f"{name} is not little-endian ELF64")
    machine = struct.unpack_from("<H", data, 18)[0]
    require(machine == 183, f"{name} is not AArch64")
    phoff, shoff = struct.unpack_from("<QQ", data, 32)
    phsize, phnum, shsize, shnum = struct.unpack_from("<HHHH", data, 54)
    segments = []
    for index in range(phnum):
        kind, _, offset, vaddr, _, _, _, align = struct.unpack_from("<II6Q", data, phoff + index * phsize)
        if kind == 1:
            require(align >= ALIGNMENT and (vaddr - offset) % ALIGNMENT == 0,
                    f"{name} LOAD[{index}] is not 16 KiB aligned")
            segments.append(hex(align))
    require(segments, f"No PT_LOAD in {name}")
    print(name, "PT_LOAD", ", ".join(segments))
    sections = [struct.unpack_from("<II4QIIQQ", data, shoff + i * shsize) for i in range(shnum)]
    symbols = set()
    for section in sections:
        if section[1] != 11:  # SHT_DYNSYM
            continue
        strings = sections[section[6]][4]
        for off in range(section[4], section[4] + section[5], section[9]):
            key, info, visibility, defined = struct.unpack_from("<IBBH", data, off)
            if not defined or info >> 4 not in (1, 2) or visibility & 3:
                continue
            start = strings + key
            symbol = data[start:data.index(b"\0", start)].decode("ascii", "replace")
            if symbol.startswith(JNI_PREFIX):
                symbols.add(symbol[len(JNI_PREFIX):])
    return symbols


def uleb(data, offset):
    value = 0
    for shift in range(0, 35, 7):
        byte = data[offset]
        value |= (byte & 127) << shift
        offset += 1
        if byte < 128:
            return value, offset
    raise ValueError("Invalid DEX ULEB128")


def inspect_dex(data):
    """Read actual class_data and prototypes. A stray identifier in the string pool is insufficient."""
    require(data.startswith(b"dex\n"), "Invalid DEX magic")

    def u32(offset):
        return struct.unpack_from("<I", data, offset)[0]

    def items(header, stride):
        size, offset = struct.unpack_from("<II", data, header)
        return range(offset, offset + size * stride, stride)

    def string(item):
        _, start = uleb(data, u32(item))
        return data[start:data.index(b"\0", start)].decode("utf-8", "replace")

    strings = [string(item) for item in items(56, 4)]
    types = [strings[u32(item)] for item in items(64, 4)]

    def type_list(offset):
        if not offset:
            return []
        return [types[struct.unpack_from("<H", data, offset + 4 + 2 * i)[0]] for i in range(u32(offset))]

    methods, protos = u32(92), u32(76)
    for offset in items(96, 32):
        owner = types[u32(offset)]
        require(not TEST_CODE.search(owner[1:-1].replace("/", ".")), f"Test class in DEX: {owner}")
        interfaces = type_list(u32(offset + 12))
        if owner not in (BRIDGE, CALLBACK) and CALLBACK not in interfaces:
            continue
        pos = u32(offset + 24)
        require(pos, f"Missing DEX implementation: {owner}")
        counts = []
        for _ in range(4):
            number, pos = uleb(data, pos)
            counts.append(number)
        for _ in range(counts[0] + counts[1]):
            _, pos = uleb(data, pos)
            _, pos = uleb(data, pos)
        entries = set()
        for count in counts[2:]:
            index = 0
            for _ in range(count):
                delta, pos = uleb(data, pos)
                index += delta
                flags, pos = uleb(data, pos)
                _, pos = uleb(data, pos)
                declaring, proto, method = struct.unpack_from("<HHI", data, methods + index * 8)
                require(types[declaring] == owner, "DEX class/method owner mismatch")
                if owner == BRIDGE and not (flags & 0x100):  # ACC_NATIVE
                    continue
                address = protos + proto * 12
                inputs = "".join(type_list(u32(address + 8)))
                result = types[u32(address + 4)]
                entries.add(strings[method] + " (" + inputs + ")" + result)
        yield owner, entries


def verify(apk):
    mapping = OUTPUT / "mapping/release/mapping.txt"
    require(mapping.is_file(), "Assemble the minified release before verification")
    with mapping.open(encoding="utf-8") as source:
        for line in source:
            require(not TEST_CODE.search(line), f"Test code retained by R8: {line.rstrip()}")
    wanted = ABI.read_text("ascii").strip().splitlines()
    expected, callback = set(wanted[:-1]), wanted[-1]
    require(len(expected) == 25 and callback == "onTokenChunk (Ljava/lang/String;)Z", "Invalid reference ABI")
    native, callbacks = {}, []
    pins = json.loads((ROOT / "gradle/release.json").read_text("utf-8"))
    with ZipFile(apk) as archive:
        names = archive.namelist()
        require(len(set(names)) == len(names), "Duplicate APK entry")
        libs = [name for name in names if name.endswith(".so")]
        entry = "lib/arm64-v8a/libva_native.so"
        require([name for name in libs if name.endswith("/libva_native.so")] == [entry], "Unexpected native library")
        for name in sorted(libs):
            symbols = inspect_elf(archive.read(name), name)
            if name == entry:
                require(symbols == {line.split()[0] for line in expected}, f"JNI exports differ: {sorted(symbols)}")
        print(f"ELF: {len(libs)} aligned libraries, 1 libva_native.so, 25 JNI exports")
        for name in names:
            if re.fullmatch(r"classes\d*\.dex", name):
                for owner, identifiers in inspect_dex(archive.read(name)):
                    if owner == BRIDGE:
                        require(not native, "Duplicate JNI bridge")
                        native = identifiers
                    else:
                        require(callback in identifiers, f"R8 changed callback on {owner}")
                        callbacks.append(owner)
        require(native == expected, f"R8 changed JNI: {sorted(native ^ expected)}")
        require(sorted(callbacks) == sorted([CALLBACK, RECEIVER]), f"R8 changed callback classes: {callbacks}")
        print("DEX: 25 exact JNI prototypes, callback interface and implementation", callbacks)
        for file, key in (("model_catalog.json", "modelPolicySha256"),
                          ("releases/catalog.json", "catalogSha256"),
                          ("releases/runtime-members.json", "runtimeMembersSha256")):
            digest = sha256(archive.read("assets/" + file)).hexdigest()
            require(digest == pins[key], f"Unexpected bytes in packaged {file}")
            print(file, digest)
        fixtures = re.compile(r"(?:^|/)(?:bg_[^/]+|jni\.abi|(?:[^/]*)(?:fixture|benchmark|replay|hub-money))", re.I)
        require(not any(fixtures.search(path) for path in names), "Fixture or benchmark payload in APK")
        allowed = {}
        for module in ("app", "presentation", "infrastructure-android", "infrastructure-native"):
            assets = ROOT / module / "src/main/assets"
            for file in assets.rglob("*"):
                if file.is_file():
                    path = "assets/" + file.relative_to(assets).as_posix()
                    require(path not in allowed, f"Conflicting production asset: {path}")
                    allowed[path] = file
        actual = {n for n in names if n.startswith("assets/") and not n.startswith("assets/dexopt/")}
        require(actual == allowed.keys(), f"Unexpected asset inventory: {sorted(actual ^ allowed.keys())}")
        for path, file in allowed.items():
            require(archive.read(path) == file.read_bytes(), f"Production asset mismatch: {path}")
        print("R8 class map and APK assets checked. Only production smoke samples present.")
    with apk.open("rb") as stream:
        sha = sha256()
        for block in iter(lambda: stream.read(1024 * 1024), b""):
            sha.update(block)
    print(apk.name, sha.hexdigest())


if __name__ == "__main__":
    if len(sys.argv) == 2:
        target = Path(sys.argv[1])
    else:
        files = list((OUTPUT / "apk/release").glob("*.apk"))
        require(len(files) == 1, "Specify one release APK")
        target = files[0]
    verify(target)

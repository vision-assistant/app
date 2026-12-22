"""Check the reviewed release boundary. Default is offline and read-only.

--inspect COMMIT compares a proposed release using only two public JSON documents.
--write regenerates the Kotlin projection AFTER updating and reviewing the local pins.
Neither operation accepts a branch, a user token or a model download.
"""
from pathlib import Path, PurePosixPath
import argparse
import hashlib
import json
import re

ROOT = Path(__file__).resolve().parents[1]
ASSETS = ROOT / "infrastructure-android/src/main/assets"
KOTLIN = ROOT / "infrastructure-android/src/main/kotlin/com/visionassistant/infrastructure/android/delivery/ota/ReleasePin.kt"
SPECS = {"moonshine-tiny-vi", "piper-vie", "yoloe-11s", "yolo11s-vietnam82", "vnd-banknote-fusion"}
TIERS = {"tier1_htp", "tier2_qnn_dlc", "tier3_ort_onnx"}
ORDER = [100000, 10000, 1000, 200000, 20000, 2000, 500000, 50000, 5000]
HEADS = {"VND_LEXICAL": ORDER, "VND_ASCENDING_WITH_OTHER": sorted(ORDER) + ["NON_VND"]}


def require(condition, message):
    if not condition:
        raise ValueError(message)


def read(path):
    return json.loads(path.read_bytes())


def sha(data):
    return hashlib.sha256(data).hexdigest()


def records(value):
    if isinstance(value, list):
        for member in value:
            yield from records(member)
    elif isinstance(value, dict):
        if "path" in value and "sha256" in value:
            yield value
        else:
            for member in value.values():
                yield from records(member)


def safe(path):
    return (bool(re.fullmatch(r"[\w.+/-]+", path, re.ASCII))
            and all(part not in ("", ".", "..") for part in path.split("/")))


def index(catalog):
    result = {}
    for item in records(catalog):
        path = item["path"]
        require(safe(path) and item["size_bytes"] > 0, "Invalid member: " + path)
        require(re.fullmatch("[0-9a-f]{64}", item["sha256"]), "Bad SHA: " + path)
        record = (item["sha256"], item["size_bytes"])
        require(result.setdefault(path, record) == record, "Conflicting entries: " + path)
    return result


def banknote_pairs(bundle):
    result = {}
    for item in records(bundle):
        name = PurePosixPath(item["path"])
        if name.stem not in {"classifier", "detector"}:
            continue
        result[name.parent.name + "/" + name.name] = item["sha256"]
    return result


def pinned_location(pin):
    require(re.fullmatch(r"[A-Za-z0-9_-]+/[A-Za-z0-9_.-]+", pin["repo"]) and safe(pin["repo"]), "Invalid repo")
    require(re.fullmatch("[0-9a-f]{40}", pin["revision"]), "Expected full commit SHA")
    require(re.fullmatch(r"[0-9A-Za-z_.-]+", pin["channel"]), "Bad channel")
    require(safe(pin["catalog"]) and pin["catalog"].startswith("manifests/"), "Bad catalog path")
    require(re.fullmatch(r"[0-9A-Za-z_.-]+", pin["version"]), "Bad version")
    return "https://huggingface.co/{repo}/resolve/{revision}".format(**pin)


# These four context targets are compiled independently. A compatible arch alone is insufficient.
TARGETS = {"htp-v73-sm8550": ("v73", 43), "htp-v75-sm8650": ("v75", 57),
           "htp-v79-sm8750": ("v79", 69), "htp-v81-sm8850": ("v81", 87)}
STAGES = {"yoloe-11s": {"detector"}, "yolo11s-vietnam82": {"detector"},
          "vnd-banknote-fusion": {"detector", "classifier"}, "moonshine-tiny-vi": {"frontend", "encoder", "decoder"}}
AUX = {"moonshine-tiny-vi": {"tokenizer.json"}, "yolo11s-vietnam82": {"labels.json"}}
QWEN = "qwen3vl-4b"


def verify_runtime(catalog, engines, inventory):
    packs = catalog["runtimePackages"]
    qairt = engines["toolchain"]["qairt"]
    dsp = {f"qairt-{qairt}-dsp-{arch}": arch for arch, _ in TARGETS.values()}
    required = {*dsp, "espeak-ng-data"}
    require(set(packs) == required, "Review lean OTA runtime packages")
    require(len(inventory) == len(required) and set(inventory) == {packs[k]["sha256"] for k in required},
            "Need one checked inventory per DSP plus eSpeak")
    for name, pack in packs.items():
        require(PurePosixPath(pack["path"]).name == name + ".tar.gz", "Runtime name mismatch: " + name)
        table = inventory[pack["sha256"]]
        if name == "espeak-ng-data":
            prefix = "espeak-ng-data/"
            must = {"lang/aav/vi", "phondata", "phonindex", "phontab", "vi_dict"}
        else:
            arch = dsp[name]
            prefix = "dsp/" + arch + "/"
            must = {"libQnnHtp" + arch.upper() + "Skel.so"}
        require({prefix + p for p in must} <= table.keys(), "Missing runtime member: " + name)
        for path, item in table.items():
            # eSpeak distributes "voices/!v/Mr serious". These local names are never remote URLs.
            normalized = path.replace("!", "_").replace(" ", "_") if path.startswith("espeak-ng-data/voices/!v/") else path
            require(not path.startswith("lib/") and not path.endswith("onnxruntime.so"),
                    "Lean OTA runtime must not contain CPU .so: " + path)
            require(path.startswith(prefix) and safe(normalized) and item["bytes"] > 0
                    and re.fullmatch("[0-9a-f]{64}", item["sha256"]), "Bad runtime member: " + path)


def verify_paths(entries, folder, expected, *, extra=False):
    require(all(f["path"].startswith(folder + "/") for f in entries), "Wrong parent: " + folder)
    names = {f["path"][len(folder) + 1:]: f for f in entries}
    require(len(names) == len(entries), "Duplicate destination: " + folder)
    require((expected <= names.keys() if extra else expected == names.keys()),
            "Stage filenames changed: " + folder)
    return names


def verify_bundle(name, bundle, qairt):
    tiers = bundle["tiers"]
    required = {"tier1_htp", "tier3_gguf"} if name == QWEN else ({"tier3_ort_onnx"} if name == "piper-vie" else TIERS)
    require(required <= tiers.keys(), "Missing fallback: " + name)
    version = bundle["bundleVersion"]
    require(safe(version) and "/" not in version, "Unexpected bundle version")
    folder = f"models/{name}/{version}/"
    if name == "piper-vie":
        # The app always runs the monolithic ORT graph, including on T1 and T2.
        verify_paths(tiers["tier3_ort_onnx"]["files"], folder + "portable-ort",
                     {"piper_onnx_native.onnx", "voice_config.json"})
        return
    htp = tiers["tier1_htp"]
    if name == QWEN:
        verify_paths(tiers["tier3_gguf"]["files"], folder + "portable-gguf",
                     {"mmproj-Qwen3VL-4B-Instruct-Q8_0.gguf", "Qwen3VL-4B-Instruct-Q4_K_M.gguf"})
        verify_paths(htp["sharedFiles"], folder + "shared",
                     {"genie_config.json", "embedding_weights.raw", "tokenizer.json", "img-enc-htp.json",
                      "text-encoder.json", "text-generator.json"}, extra=True)
        stages = {"vision_encoder"} | {f"part{i}_of_4" for i in range(1, 5)}
    else:
        stages = STAGES[name]
        for tier, destination, suffix in (("tier2_qnn_dlc", "qnn-dlc", ".dlc"),
                                          ("tier3_ort_onnx", "portable-ort", ".onnx")):
            verify_paths(tiers[tier]["files"], folder + destination,
                         {s + suffix for s in stages} | AUX.get(name, set()))
    require(htp["variants"].keys() == TARGETS.keys(), "Wrong context targets: " + name)
    for target, (arch, soc) in TARGETS.items():
        group = htp["variants"][target]
        require((group["dspArch"], group["socModel"], group["runtimePackage"]) ==
                (arch, soc, f"qairt-{qairt}-dsp-{arch}"), "Wrong HTP device binding: " + target)
        verified = verify_paths(group["files"], folder + "htp-" + arch,
                                {s + ".bin" for s in stages} | {"htp_backend_ext_config.json"})
        jobs = group.get("qaiHubJobs")
        if jobs is None:
            continue
        if name == QWEN:
            require(set(jobs["link"]) == stages and all(jobs["link"].values()),
                    "Missing Qwen link jobs: " + target)
        else:
            for stage in stages:
                job = jobs[stage]
                item = verified[stage + ".bin"]
                require(job["compileJobId"] and job["linkJobId"] and job["file"] == stage + ".bin"
                        and all(job[k] == item[k] for k in ("sha256", "size_bytes")),
                        "Job and asset disagree: " + target + "/" + name + "/" + stage)


def check(pin, raw, policy, engines, members):
    pinned_location(pin)
    require(pin["schema"] == 1, "Incompatible pin schema")
    require(isinstance(pin["catalogSeq"], int) and pin["catalogSeq"] >= 1, "Bad catalogSeq")
    require(isinstance(pin["minAppVersionCode"], int) and pin["minAppVersionCode"] >= 1, "Bad minAppVersionCode")
    require(pin["qnnSdkAbi"] == engines["toolchain"]["qairt"], "QNN SDK ABI mismatch")
    require(re.fullmatch("[0-9a-f]{64}", pin["otaPublicKeyEd25519"])
            and pin["otaPublicKeyEd25519"] != "0" * 64, "Bad OTA public key")
    require(sha(raw) == pin["catalogSha256"], "Catalog SHA drift")
    require(sha(policy) == pin["modelPolicySha256"], "Model policy SHA drift")
    require(sha(members) == pin["runtimeMembersSha256"], "Runtime inventory SHA drift")
    c = json.loads(raw)
    require(c["schemaVersion"] == 1 and c["repository"] == pin["repo"]
            and c["version"] == pin["version"] and c["abi"] == "arm64-v8a", "Catalog identity")
    require(c["toolchain"] == engines["toolchain"], "Review native runtime changes")
    files = index(c)
    require(c["minPageAlignmentBytes"] == 16384, "Review native alignment")
    verify_runtime(c, engines, json.loads(members))
    policy = json.loads(policy)
    models = policy["defaultDescriptors"]
    require(set(models) == SPECS | {"qwen3vl-4b"} and policy["lockedVlmModelId"] == "qwen3vl-4b",
            "Unexpected model selection")
    for name in models:
        require(models[name]["modelId"] == name, "Descriptor and bundle disagree: " + name)
        verify_bundle(name, c["bundles"][name], engines["toolchain"]["qairt"])
    binding = pin["banknote"]
    rules = models["vnd-banknote-fusion"]
    head = binding["head"]
    require(rules["banknoteHead"] == head and binding["detector"] == ORDER
            and binding["classifier"] == HEADS[head], "Wrong head or label order")
    pairs = banknote_pairs(c["bundles"]["vnd-banknote-fusion"])
    require(pairs == binding["sha256"], "Review both graphs and class order for every target")
    targets = {k.split("/")[0] for k in pairs}
    require({"qnn-dlc", "portable-ort"} <= targets and len(targets) >= 3, "Missing banknote routes")
    for variant in targets:
        suffix = {"qnn-dlc": "dlc", "portable-ort": "onnx", "ort-onnx": "onnx"}.get(variant, "bin")
        require(all(variant + "/" + key + "." + suffix in pairs for key in ("classifier", "detector")),
                "Incomplete pair: " + variant)
    require(rules["requireDenominationAgreement"] and rules["keepOriginalCurrencyRgb"], "Unchecked fusion policy")
    if head == "VND_LEXICAL":
        require(all(key not in rules for key in ("energyThreshold", "nonVndThreshold")),
                "A nine-class head has no rejection score")
    else:
        non_vnd = rules.get("nonVndThreshold")
        energy = rules.get("energyThreshold")
        require(
            non_vnd is not None and (0 < non_vnd < 1 or (energy is not None and non_vnd > 1)),
            "Need calibrated rejection for this release",
        )
    return len(files)


def projection(pin):
    channel_path = f"channels/{pin['channel']}.json"
    return f'''// Generated by tools/verify_release.py --write from gradle/release.json.
package com.visionassistant.infrastructure.android.delivery.ota

internal object ReleasePin {{
    const val VERSION = "{pin['version']}"
    const val CATALOG_SHA = "{pin['catalogSha256']}"
    const val CATALOG_SEQ = {pin['catalogSeq']}L
    const val MIN_APP_VERSION_CODE = {pin['minAppVersionCode']}L
    const val QNN_SDK_ABI = "{pin['qnnSdkAbi']}"
    const val REPOSITORY = "{pin['repo']}"
    const val OTA_PUBLIC_KEY_ED25519 = "{pin['otaPublicKeyEd25519']}"
    const val BASE_URL = "{pinned_location(pin)}"
    const val CHANNEL_PATH = "{channel_path}"
    const val OTA_CHANNEL_URL = "https://huggingface.co/{pin['repo']}/resolve/main/{channel_path}"
}}
'''


def inspect(pin, commit):
    from urllib.request import urlopen
    base = pinned_location(dict(pin, revision=commit))

    def fetch(path, maximum):
        require(safe(path), "Invalid metadata path")
        with urlopen(base + "/" + path, timeout=20) as response:
            data = response.read(maximum + 1)
        require(len(data) <= maximum, "Unexpected metadata length")
        return data

    channel = json.loads(fetch("channels/" + pin["channel"] + ".json", 16384))
    require(channel["channel"] == pin["channel"] and channel["status"] == "active", "Channel inactive")
    path = channel["activeCatalog"]
    require(path.startswith("manifests/") and path.endswith(".json"), "Unexpected catalog pointer")
    data = fetch(path, 1048576)
    require(sha(data) == channel["catalogSha256"], "Digest mismatch")
    current = index(read(ASSETS / "releases/catalog.json"))
    candidate = json.loads(data)
    new = index(candidate)
    require(candidate["repository"] == pin["repo"] and candidate["version"] == channel["activeVersion"],
            "Inconsistent pointers")
    print(commit, channel["activeVersion"], path, sha(data))
    changes = [key for key in sorted(set(current) | set(new)) if current.get(key) != new.get(key)]
    print(len(changes), "changed file records")
    for key in changes:
        print(key, current.get(key), "->", new.get(key))
    if banknote_pairs(candidate["bundles"]["vnd-banknote-fusion"]) != pin["banknote"]["sha256"]:
        print("Banknote graphs changed. Check order, shape, calibration and paired replay before promotion.")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    modes = parser.add_mutually_exclusive_group()
    modes.add_argument("--inspect", metavar="COMMIT")
    modes.add_argument("--write", action="store_true")
    args = parser.parse_args()
    pin = read(ROOT / "gradle/release.json")
    if args.inspect:
        return inspect(pin, args.inspect)
    count = check(pin, (ASSETS / "releases/catalog.json").read_bytes(), (ASSETS / "model_catalog.json").read_bytes(),
                  read(ROOT / "gradle/engines.json"), (ASSETS / "releases/runtime-members.json").read_bytes())
    generated = projection(pin)
    if args.write:
        KOTLIN.write_bytes(generated.encode("utf-8"))
    require(KOTLIN.read_text(encoding="utf-8") == generated, "Review release then run tools/verify_release.py --write")
    print(pin["repo"], pin["revision"], count, "unique records", pin["banknote"]["head"])


if __name__ == "__main__":
    main()

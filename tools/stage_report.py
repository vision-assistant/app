"""Print only VA_STAGE events matching this APK's reviewed release.
Input is one Android Activity dump on stdin. The report never echoes unrelated input.
It cannot prove that an entire graph ran on the requested accelerator.
"""
from collections import defaultdict
from pathlib import Path
import argparse
import csv
import json
import sys

BASE = Path(__file__).resolve().parents[1]
KEYS = "sequence call attempt recorded_us model stage route revision status elapsed_us".split()
ORT = "libonnxruntime.so"
GPU = "libQnnGpu.so"
CPU = "libQnnCpu.so"
HTP = "libQnnHtp.so"
VLM = "qwen3vl-4b"
VND = "vnd-banknote-fusion"
VND_ALIASES = (VND,)
ASR = "moonshine-tiny-vi"
TTS = "piper-vie"
SIGN = "yolo11s-vietnam82"
FIND = "yoloe-11s"
MODELS = {VLM, *VND_ALIASES, ASR, TTS, SIGN, FIND}
PHASES = {"ok", "invalid", "loaded", "failed_or_cancelled", "unconfirmed", "empty", "truncated", "failed"}
LEVELS = ("TIER_1_QNN_HTP_CONTEXT_BIN", "TIER_2_QNN_DLC_ON_DEVICE", "TIER_3_PORTABLE_ORT_LITERT")
ARCH = ("V73", "V75", "V79", "V81")
PIN = json.loads((BASE / "gradle/release.json").read_bytes())
CAT = json.loads((BASE / "infrastructure-android/src/main/assets/releases/catalog.json").read_bytes())


def check(condition, why):
    if not condition:
        raise ValueError(why)


def unpack(rows):
    seen = False
    data = []
    for raw in rows:
        if not raw.lstrip().startswith("VA_STAGE\t"):
            continue
        cells = raw.lstrip().rstrip("\r\n").split("\t")[1:]
        if cells == KEYS:
            check(not seen, "Multiple dumps. Use one capture.")
            seen = True
            continue
        check(seen and len(cells) == len(KEYS), "Malformed dump")
        x = dict(zip(KEYS, cells))
        check(x["model"] in MODELS and x["status"] in PHASES, "Unsupported event")
        for key in ("sequence", "call", "attempt", "recorded_us", "elapsed_us"):
            check(x[key].isascii() and x[key].isdigit() and len(x[key]) <= 20, "Bad counter")
            x[key] = int(x[key])
        check(min(x["sequence"], x["call"], x["attempt"]) >= 1, "Invalid ordinal")
        check(not data or (x["sequence"] == data[-1]["sequence"] + 1 and
                           x["recorded_us"] >= data[-1]["recorded_us"]), "Missing or out-of-order events")
        data.append(x)
    check(seen and 0 < len(data) <= 192, "No app events or unexpected history size")
    return data


def artifacts(x):
    parts = x["revision"].split(":")
    check(len(parts) == 7 and parts[:3] == [PIN["catalogSha256"], PIN["version"], x["model"]],
          "Different release or experimental bundle. Select its own catalog.")
    _, _, model, tier, dsp, runtime_tier, runtime_dsp = parts
    check(tier in LEVELS and runtime_tier in LEVELS, "Unknown installation tier")
    check(dsp.upper() in (*ARCH, "") and runtime_dsp.upper() in (*ARCH, ""), "Unknown runtime target")
    bundle_key = next((k for k in VND_ALIASES if k in CAT["bundles"]), model) if model in VND_ALIASES else model
    tiers = CAT["bundles"][bundle_key]["tiers"]
    route = x["route"]
    stage = x["stage"]
    if model == VLM:
        check(stage in ("load", "image+decode", "continuation") and
              (route, tier) in (("geniex_qairt", LEVELS[0]), ("llamacpp_mtmd", LEVELS[2])), "Unexpected VLM path")
        if tier == LEVELS[2]:
            items = tiers["tier3_gguf"]["files"]
            return [(Path(f["path"]).name, f["sha256"]) for f in items]
    else:
        valid = {TTS: ("espeak+piper_mono", "playback_head"), **{k: ("detector", "classifier") for k in VND_ALIASES},
                 ASR: ("frontend", "encoder", "decoder", "initialization")}.get(model, ("detector",))
        check(stage in valid, "Unknown stage. Check the model head and decoder revision.")
        if stage == "initialization":
            check(route in (ORT, CPU, GPU, HTP) and x["status"] == "unconfirmed", "Unknown initialization")
            return [("unconfirmed", "-")]
        if model == TTS and stage == "playback_head":
            check(route == "AudioTrack" and x["status"] == "ok", "Unexpected playback event")
            return [("AudioTrack", "-")]
        if model == TTS:
            check(route == ORT, "Expected a monolithic Piper graph")
            stage = "piper_onnx_native"
        if route == ORT:
            files = tiers["tier3_ort_onnx"]["files"]
            return pick(files, stage + ".onnx")
        if route in (GPU, CPU):
            check(tier == LEVELS[1] and not (model == ASR and stage == "frontend" and route == GPU),
                  "Inconsistent DLC route")
            return pick(tiers["tier2_qnn_dlc"]["files"], stage + ".dlc")
        check(tier == LEVELS[0] and route == HTP, "Unsupported engine")
    check(dsp.upper() in ARCH and dsp.lower() == runtime_dsp.lower(), "Wrong DSP")
    choices = [v for v in tiers["tier1_htp"]["variants"].values() if v["dspArch"] == dsp.lower()]
    check(len(choices) == 1, "Ambiguous HTP artifacts")
    files = choices[0]["files"]
    if model == VLM:
        return [(Path(v["path"]).name, v["sha256"]) for v in files if v["path"].endswith(".bin")]
    return pick(files, stage + ".bin")


def pick(files, name):
    pair = [(name, f["sha256"]) for f in files if Path(f["path"]).name == name]
    check(len(pair) == 1, "Ambiguous or missing graph")
    return pair


def report(lines, output):
    rows = unpack(lines)
    previous = defaultdict(list)
    result = []
    for event in rows:
        history = previous[event["call"]]
        if history:
            last = history[-1]
            check(last["revision"] == event["revision"] and event["attempt"] in
                  (last["attempt"], last["attempt"] + 1), "Inconsistent attempt sequence")
            if event["attempt"] == last["attempt"]:
                check(last["stage"] != event["stage"], "Duplicate stage")
                if event["model"] in VND_ALIASES:
                    check(event["stage"] == "classifier" and last["stage"] == "detector" and
                          event["route"] == last["route"], "Mixed banknote pair")
        history.append(event)
        expected = artifacts(event)
        result.append([event[k] for k in KEYS] + [
            ",".join(p[0] for p in expected), ",".join(p[1] for p in expected),
            "prefix_missing" if rows[0]["sequence"] > 1 else "from_start"])
    out = csv.writer(output, delimiter="\t", lineterminator="\n")
    out.writerow(KEYS + ["catalog_graphs", "catalog_sha256s", "history"])
    out.writerows(result)


def self_test():
    import io
    header = "VA_STAGE\t" + "\t".join(KEYS) + "\n"
    def row(n, call, attempt, model, layer, route, level, arch, status="ok"):
        revision = ":".join([PIN["catalogSha256"], PIN["version"], model, LEVELS[level-1],
                             arch, LEVELS[level-1], arch])
        return f"VA_STAGE\t{n}\t{call}\t{attempt}\t{n*1000}\t{model}\t{layer}\t{route}\t{revision}\t{status}\t20\n"
    fixture = [header, "unrelated input\n", row(5, 4, 1, VND, "detector", GPU, 2, ""),
               row(6, 5, 1, TTS, "espeak+piper_mono", ORT, 2, ""),
               row(7, 4, 1, VND, "classifier", GPU, 2, "", "invalid"),
               row(8, 4, 2, VND, "detector", CPU, 2, ""), row(9, 4, 2, VND, "classifier", CPU, 2, "")]
    sink = io.StringIO()
    report(fixture, sink)
    assert len(sink.getvalue().splitlines()) == 6 and "unrelated" not in sink.getvalue()
    assert "prefix_missing" in sink.getvalue() and "classifier.dlc" in sink.getvalue()
    for tail in ([fixture[-1]], [fixture[-1].replace(CPU, GPU)], [fixture[-1].replace(PIN["version"], "X")],
                 [fixture[-1].replace("classifier", "unknown")], [header]):
        try:
            report((fixture if tail == [fixture[-1]] else fixture[:-1]) + tail, io.StringIO())
        except ValueError:
            continue
        raise AssertionError("Should reject malformed input")
    for arch in ARCH:
        for model, stage in ((ASR, "decoder"), (VND, "classifier"), (SIGN, "detector"), (FIND, "detector"),
                             (VLM, "image+decode")):
            line = row(1, 1, 1, model, stage, "geniex_qairt" if model == VLM else HTP, 1, arch)
            report([header, line], io.StringIO())
    print("Synthetic stage dump checks passed. No device connected by this script.")


if __name__ == "__main__":
    cli = argparse.ArgumentParser(description=__doc__)
    cli.add_argument("--self-test", action="store_true")
    if cli.parse_args().self_test:
        self_test()
    else:
        try:
            report(sys.stdin, sys.stdout)
        except ValueError as error:
            cli.error(str(error))

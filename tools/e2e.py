"""Offline controller for the explicitly invoked UI instrumentation test.

Prepare is local only. Run operates on a disposable, already set up Android ARM64 test
phone. Neither subcommand installs an APK, changes permissions, starts a cloud session
or transmits a reference answer. Evaluation is by immutable sample ID and input digest.
"""
from __future__ import annotations
import argparse
import csv
import hashlib
import io
import json
import os
from pathlib import Path
import re
import secrets
import subprocess
import sys
from collections import Counter

import stage_report as stages

PACKAGE = "com.visionassistant"
TEST = PACKAGE + ".test"
TARGET = "com.visionassistant.measurement.AppJourneyTest#measure"
CACHE = "cache/ui-measure"
KEY = re.compile("[a-f0-9]{64}")
ROUTES = {"scene", "ocr", "traffic_sign", "currency", "object_finder", "vqa"}
QUERY = {"object_finder", "vqa"}
FIELDS = {"id", "route", "source", "rgb", "frames", "width", "height", "pcm", "typed", "followup", "dictation"}
OUTCOMES = {"RESULT", "BLOCKED", "NEEDS_CONFIRMATION", "NO_CAMERA", "NO_TRANSCRIPT",
            "HARNESS_ERROR", "INCOMPLETE"}
SPEC = "va-ui-1"
STAGE_KEYS = ["id", *stages.KEYS, "catalog_graphs", "catalog_sha256s", "history"]
COLUMNS = ["id", "input_sha256", "source", "route", "outcome", "observed_transcript", "observed_answer", "observed_followup",
           "predictions_json", "home_to_camera_us", "anchor_to_chat_us", "mic_to_draft_us",
           "answer_to_text_us", "answer_to_state_us", "answer_to_draw_us", "answer_to_idle_us",
           "answer_to_playback_us", "followup_to_state_us", "followup_to_playback_us",
           "pss_home_kib", "largest_sample_kib", "throttled_at_sample", "stages", "retried",
           "auto_read", "touch_exploration", "failure_kind"]


def check(ok, why):
    if not ok:
        raise ValueError(why)


def canonical(value):
    return json.dumps(value, ensure_ascii=False, sort_keys=True, allow_nan=False,
                      separators=(",", ":")).encode("utf-8")


def digest(data):
    return hashlib.sha256(data).hexdigest()


def file_digest(path):
    with path.open("rb") as f:
        return hashlib.file_digest(f, "sha256").hexdigest()


def load(path):
    return json.loads(path.read_bytes())


def token(value):
    return isinstance(value, str) and re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9_.:@/-]{0,180}", value)


def local(base, relative, size):
    check(isinstance(relative, str) and not Path(relative).is_absolute(), "Relative file required")
    path = (base / relative).resolve(strict=True)
    check(path.is_relative_to(base) and path.is_file(), "Unexpected file location")
    check(path.stat().st_size in size, "Wrong raw input length")
    return path


def prepare(path):
    directory = path.resolve().parent
    source = load(path)
    check(set(source) == {"cohort", "cases"} and token(source["cohort"]), "Set cohort and cases only")
    items, files, seen = [], {}, set()
    check(isinstance(source["cases"], list) and source["cases"], "No cases")
    for row in source["cases"]:
        check(isinstance(row, dict) and not (set(row) - FIELDS), "Unexpected field. Keep references off device.")
        identity = row.get("id")
        check(token(identity) and identity not in seen, "Empty, invalid or duplicate ID")
        seen.add(identity)
        feature, track = row.get("route"), row.get("source")
        check(feature in ROUTES and track in ("camera", "rgb"), "Bad feature or input source")
        typed, follow, mic = row.get("typed", ""), row.get("followup", ""), row.get("dictation", False)
        check(type(mic) is bool and all(isinstance(x, str) and x.strip() == x
              and len(x.encode("utf-16-le")) <= 360 for x in (typed, follow)), "Invalid input")
        check((bool(typed) != mic) if feature in QUERY else not typed and not mic, "Unexpected input method")
        check(not follow or feature == "vqa", "A follow-up needs a VQA anchor")
        request = dict(schema=1, route=feature, source=track, typed=typed, followup=follow, dictation=mic)
        if track == "rgb":
            w, h = row.get("width"), row.get("height")
            check(all(type(x) is int and 16 <= x <= 4096 for x in (w, h)) and w*h <= 4194304, "RGB bounds")
            check(("rgb" in row) != ("frames" in row), "Choose a single RGB or an ordered sequence")
            paths = row["frames"] if "frames" in row else [row["rgb"]]
            if "frames" in row:
                check(type(paths) is list and 2 <= len(paths) <= 64,
                      "An ordered frame sequence requires 2 to 64 RGB frames")
            check(len(paths)*w*h*3 <= 128*1024*1024, "Staged sequence exceeds 128 MiB")
            keys = []
            for relative in paths:
                frame = local(directory, relative, [3*w*h])
                sha = file_digest(frame)
                files[sha + ".rgb"] = frame
                keys.append(sha)
            request.update(rgb_sha256=keys[0], width=w, height=h)
            if len(keys) > 1:
                request["frame_sha256s"] = keys
            if mic:
                pcm = local(directory, row.get("pcm"), range(2, 320001, 2))
                key = file_digest(pcm)
                request["pcm_sha256"] = key
                files[key + ".pcm"] = pcm
            else:
                check("pcm" not in row, "Unexpected PCM")
        else:
            check(not {"width", "height", "rgb", "frames", "pcm"}.intersection(row), "Live camera cannot take fixtures")
        items.append(dict(id=identity, input_sha256=digest(canonical(request)), request=request))
    return {"schema": SPEC, "cohort": source["cohort"], "cases": items}, files


class Device:
    """Only constant package names, validated hashes and fixed commands are used on the device."""
    def __init__(self, args):
        self.adb = [args.adb, "-s", args.serial]
        self.files = set()

    def call(self, *cmd, data=None, timeout=60, must=True):
        result = subprocess.run([*self.adb, *cmd], input=data, capture_output=True, timeout=timeout,
                                check=False, creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0))
        if must:
            check(result.returncode == 0, "adb command failed")
        return result.stdout

    def shell(self, *cmd, **options):
        return self.call("shell", "-T", *cmd, **options)

    def private(self, *cmd, **options):
        return self.shell("run-as", PACKAGE, *cmd, **options)

    def preflight(self, app, test):
        check(b"arm64-v8a" in self.shell("getprop", "ro.product.cpu.abilist"), "Use an ARM64 Android phone")
        hashes = {}
        for name, apk in ((PACKAGE, app), (TEST, test)):
            paths = self.shell("pm", "path", name).decode().splitlines()
            check(len(paths) == 1 and paths[0].startswith("package:"), "Expected a single installed APK")
            path = paths[0][8:]
            check(re.fullmatch(r"/data/app/[a-zA-Z0-9._~+/=-]+/base\.apk", path), "Unexpected installed APK path")
            sha = self.shell("sha256sum", path).decode().split()[0]
            check(sha == file_digest(apk), "Wrong installed APK. Verify both package hashes first.")
            hashes[name] = sha
        self.private("mkdir", "-p", CACHE)
        return hashes

    def send(self, name, raw):
        check(re.fullmatch(r"[a-f0-9]{64}\.(job|rgb|pcm)", name) and digest(raw) == name[:64],
              "Input changed after planning")
        self.files.add(name)
        self.private("dd", "of=" + CACHE + "/" + name, "bs=65536", data=raw)

    def cleanup(self):
        for name in sorted(self.files):
            self.private("rm", "-f", CACHE + "/" + name)
        self.files.clear()

    def vlm_log(self, key, profile):
        """Keep only native protocol fields for this PID and this nonce-bound job."""
        pid = profile["pid"]
        check(type(pid) is int and pid > 0, "Invalid VLM profile PID")
        try:
            raw = self.shell("logcat", "-b", "main", "-d", "-v", "raw", f"--pid={pid}",
                             "-s", "VaVlm:I", timeout=10, must=False)
        except (OSError, subprocess.TimeoutExpired):
            return {"status": "logcat_unavailable", "lines": []}
        rows = raw.decode("utf-8", errors="replace").splitlines()
        begin, end = f"begin job={key}", f"end job={key}"
        if rows.count(begin) != 1 or rows.count(end) != 1 or rows.index(begin) >= rows.index(end):
            return {"status": "missing_window", "lines": []}
        # No free-form vendor/output text or unrelated logcat messages.
        allowed = (r"(?:image|generate|load)(?: (?:src|rgb|resize|filter|enhance|backend|device|context|"
                   r"config|status|sampler|temperature|top_k|top_p|repetition_penalty|seed|max_tokens|"
                   r"image_count)=[A-Za-z0-9_.-]+)+")
        lines = [s for s in rows[rows.index(begin) + 1:rows.index(end)] if re.fullmatch(allowed, s)]
        return {"status": "captured" if lines else "no_native_events", "lines": lines}

    def run(self, request, files):
        submitted = {**request, "nonce": secrets.token_hex(12)}
        raw = canonical(submitted)
        key = digest(raw)
        try:
            frames = request.get("frame_sha256s") or ([request["rgb_sha256"]] if "rgb_sha256" in request else [])
            names = [sha + ".rgb" for sha in dict.fromkeys(frames)]
            if "pcm_sha256" in request:
                names.append(request["pcm_sha256"] + ".pcm")
            for name in names:
                self.send(name, files[name].read_bytes())
            self.send(key + ".job", raw)
            self.files.add(key + ".result")
            log = self.shell("am", "instrument", "-w", "-e", "class", TARGET, "-e", "vaJourney", "true",
                             "-e", "vaAudio", "true", "-e", "vaJob", key,
                             TEST + "/androidx.test.runner.AndroidJUnitRunner", timeout=690)
            answer = self.private("cat", CACHE + "/" + key + ".result")
            data = json.loads(answer)
            check(data["job_sha256"] == key, "Mismatched device response")
            check(data["outcome"] == "HARNESS_ERROR" or
                  (b"OK (1 test)" in log and b"FAILURES!!!" not in log), "Test did not complete")
            if "vlm_profile" in data:
                profile = data["vlm_profile"]
                profile["native"] = self.vlm_log(key, profile)
            return submitted, data
        finally:
            self.cleanup()


def resolve_stages(value):
    lines = value["stages"]
    if not lines:
        return []
    rows = ["VA_STAGE\t" + "\t".join(stages.KEYS)] + ["VA_STAGE\t" + s for s in lines]
    sink = io.StringIO()
    stages.report(rows, sink)
    result = list(csv.DictReader(io.StringIO(sink.getvalue()), delimiter="\t"))
    check(int(result[0]["sequence"]) == value["sequence_before"] + 1, "Ring buffer lost a prefix")
    for x in result:
        check(x["revision"].split(":")[3] == value["releases"][x["model"]]["tier"], "Tier does not match")
    return result


def audio_delay(events, start, until, ready=None):
    # Use a paired synthesis-to-playback observation, never an ear latency estimate.
    if start is not None:
        synthesized = False
        for e in events:
            t = int(e["recorded_us"])
            if not (ready if ready is not None else start) <= t <= until or e["model"] != stages.TTS or e["status"] != "ok":
                continue
            if e["stage"] == "espeak+piper_mono":
                synthesized = True
            if synthesized and e["stage"] == "playback_head":
                return t - start
    return None

def measure(case, bundle):
    request = case["request"]
    result = dict.fromkeys(COLUMNS, None)
    result.update(id=case["id"], input_sha256=case["input_sha256"], source=request["source"],
                  route=request["route"], outcome="INCOMPLETE")
    if "failed" in bundle:
        result["failure_kind"] = bundle["failed"]
        return result, []
    sent, value = bundle["job"], bundle["record"]
    check(sent.keys() == request.keys() | {"nonce"} and all(sent[k] == v for k, v in request.items()),
          "Device job differs from the planned inputs")
    check(value["job_sha256"] == digest(canonical(sent)) and value["schema"] == 1, "Wrong response digest")
    check(value["source"] == request["source"] and value["route"] == request["route"], "Unexpected route")
    status = value["outcome"]
    check(status in OUTCOMES, "Unrecognized outcome")
    result["outcome"] = status
    if status == "HARNESS_ERROR":
        result["failure_kind"] = value.get("fault", "instrumentation")
        return result, []
    check(set(value["releases"]) == stages.MODELS, "Not all six descriptors were recorded")
    check(all(v["tier"] in stages.LEVELS and v["version"] for v in value["releases"].values()), "Bad installed tier")
    events = resolve_stages(value)
    times = {}
    for mark in value["timeline"]:
        t = mark["us"]
        check(type(t) is int and t >= max(times.values(), default=0) and mark["k"] not in times, "Bad timeline")
        times[mark["k"]] = t
    check({"home_ready", "feature_click", "end"} <= times.keys(), "Missing startup or feature marker")
    check(not events or int(events[-1]["recorded_us"]) <= times["end"], "Event after test end")
    def delta(k1, k2):
        if k1 in times and k2 in times:
            check(times[k2] >= times[k1], "Inverted duration")
            return times[k2] - times[k1]
        return None

    def playback(step, limit):
        click = times.get(step + "_click")
        # Old reports used the first voice of any kind. Preserve their checksums.
        if "hardware" not in value:
            return audio_delay(events, click, limit)
        visible = times.get(step + "_first_text", times.get(step + "_state"))
        if visible is None or click is None or not value.get("auto_read") or value.get("touch_exploration"):
            return None
        check(click <= visible <= limit, "Invalid answer timing")
        return audio_delay(events, click, limit, visible)

    answers = value["answers"]
    check(isinstance(answers, list), "Answers must be an array")
    if status == "RESULT":
        check([x["step"] for x in answers] == (["answer", "followup"] if request["followup"] else ["answer"]),
              "Missing or extra answer")
        check({"camera_ready", "answer_click", "answer_state"} <= times.keys(), "Missing result marker")
        if request["route"] == "vqa":
            check("anchor_state" in times, "Missing VQA anchor")
        if request["followup"]:
            check("followup_state" in times and [x["turns"] for x in answers] == [1, 2], "Not two VQA turns")
        if request["dictation"]:
            check("mic_state" in times, "No committed speech draft")
    if request["source"] == "camera":
        check(all(not (set(x) - {"step", "tone", "turns", "reduced_context"}) for x in answers)
              and not {"notice", "transcript"}.intersection(value), "Unexpected live content")
    samples = value.get("pss", [])
    check(all(type(x["pss_kib"]) is int and x["pss_kib"] > 0 for x in samples), "Bad PSS")
    result.update(
        observed_transcript=value.get("transcript"),
        observed_answer=answers[0].get("text") if answers else None,
        observed_followup=answers[1].get("text") if len(answers) > 1 else None,
        predictions_json=canonical(answers).decode(), home_to_camera_us=delta("feature_click", "camera_ready"),
        anchor_to_chat_us=delta("anchor_click", "anchor_state"), mic_to_draft_us=delta("mic_click", "mic_state"),
        answer_to_text_us=delta("answer_click", "answer_first_text"),
        answer_to_state_us=delta("answer_click", "answer_state"),
        answer_to_draw_us=delta("answer_click", "answer_draw"),
        answer_to_idle_us=delta("answer_click", "answer_compose_idle"),
        answer_to_playback_us=playback("answer", times.get("followup_click", times["end"])),
        followup_to_state_us=delta("followup_click", "followup_state"),
        followup_to_playback_us=playback("followup", times["end"]),
        pss_home_kib=next((x["pss_kib"] for x in samples if x["k"] == "home"), None),
        largest_sample_kib=max((x["pss_kib"] for x in samples), default=None),
        throttled_at_sample=any(x["throttled"] for x in samples) if samples else None, stages=len(events),
        retried=any(int(x["attempt"]) > 1 for x in events), auto_read=value.get("auto_read"),
        touch_exploration=value.get("touch_exploration"))
    return result, [dict(id=case["id"], **x) for x in events]


def emit(cols, rows, sep):
    buf = io.StringIO(newline="")
    out = csv.DictWriter(buf, fieldnames=cols, delimiter=sep, lineterminator="\n")
    out.writeheader()
    out.writerows(rows)
    return buf.getvalue().encode("utf-8")


# Optional OEM values remain empty. Battery counters refer to the entire handset.
HARDWARE_KEYS = ["manufacturer", "board", "hardware", "soc", "soc_manufacturer", "abi", "android",
                 "cores_available", "total_ram_kib", "heap_limit_kib", "power_save", "brightness_setting"]
SAMPLE_KEYS = ["k", "us", "read_us", "cpu_ms", "pss_kib", "java_used_kib", "native_used_kib", "available_kib",
               "low_memory", "disk_free_bytes", "throttled", "thermal_status", "battery_deci_c", "voltage_mv",
               "plugged", "battery_current_ua", "battery_remaining_nwh"]
PROFILE_KEYS = ["id", "model", "sdk", *HARDWARE_KEYS, "frames_delivered", *SAMPLE_KEYS,
                "ui_frames", "ui_p50_us", "ui_p95_us", "with_deadline", "late", "reports_lost"]


def hardware_rows(bundle):
    record = bundle.get("record", {})
    hardware = record.get("hardware")
    if not hardware:
        return
    samples = record.get("pss", [])
    ui = record.get("ui_frames", {})
    if record.get("outcome") == "RESULT":
        check({"home", "answer", "after"} <= {s.get("k") for s in samples}, "Missing resource sample")
        check(type(hardware.get("cores_available")) is int and hardware["cores_available"] > 0, "Missing CPU profile")
        check(0 <= ui.get("late", 0) <= ui["with_deadline"] <= ui["count"], "Inconsistent frame counts")
        if record.get("source") == "rgb":
            check(record.get("frames_delivered", 0) >= 1, "No RGB frames consumed")
    latest = cpu = 0
    info = {key: hardware.get(key) for key in HARDWARE_KEYS}
    info.update(id=bundle["id"], model=record.get("device"), sdk=record.get("sdk"),
                frames_delivered=record.get("frames_delivered"), ui_frames=ui.get("count"),
                ui_p50_us=ui.get("p50_us"), ui_p95_us=ui.get("p95_us"),
                with_deadline=ui.get("with_deadline"), late=ui.get("late"), reports_lost=ui.get("reports_lost"))
    for sample in samples:
        check(sample["us"] >= latest and sample["cpu_ms"] >= cpu, "Non-monotonic hardware samples")
        check(all(type(sample[k]) is int and sample[k] >= 0 for k in
                  ("read_us", "pss_kib", "java_used_kib", "native_used_kib", "disk_free_bytes")), "Invalid memory sample")
        latest, cpu = sample["us"], sample["cpu_ms"]
        yield {**info, **{key: sample.get(key) for key in SAMPLE_KEYS}}


def tables(plan, bundles):
    check(len(bundles) == len(plan["cases"]) > 0, "Result count mismatch")
    seen = set()
    evaluation, attempts = [], []
    for case, bundle in zip(plan["cases"], bundles, strict=True):
        check(case["id"] == bundle["id"] and token(case["id"]) and case["id"] not in seen, "Unpaired ID")
        seen.add(case["id"])
        check(case["input_sha256"] == digest(canonical(case["request"])), "Bad input digest")
        row, events = measure(case, bundle)
        evaluation.append(row)
        attempts.extend(events)
    outputs = {"evaluation.csv": emit(COLUMNS, evaluation, ","), "stages.tsv": emit(STAGE_KEYS, attempts, "\t")}
    if any("hardware" in b.get("record", {}) for b in bundles):
        samples = (row for bundle in bundles for row in hardware_rows(bundle))
        outputs["hardware.tsv"] = emit(PROFILE_KEYS, samples, "\t")
    return outputs, Counter(x["outcome"] for x in evaluation)


def finish(out, plan, bundles, apks):
    data, counts = tables(plan, bundles)
    data.update({"job.json": canonical(plan), "records.json": canonical(bundles)})
    run = dict(schema=SPEC, apks=apks, cohort=plan["cohort"], sample_count=len(bundles),
               outcomes=dict(counts), catalog_sha256=stages.PIN["catalogSha256"],
               revision=stages.PIN["revision"], files={k: digest(v) for k, v in data.items()})
    data["run.json"] = canonical(run)
    for name, raw in data.items():
        (out / name).write_bytes(raw)
    (out / "SHA256SUMS.txt").write_bytes("".join(f"{digest(v)}  {k}\n" for k, v in sorted(data.items())).encode())
    return counts


def verify(out):
    names = ["job.json", "records.json", "run.json", "evaluation.csv", "stages.tsv"]
    if (out / "hardware.tsv").exists():
        names.append("hardware.tsv")
    names.sort()
    sums = {name: file_digest(out / name) for name in names}
    check((out / "SHA256SUMS.txt").read_bytes() ==
          "".join(f"{v}  {k}\n" for k, v in sums.items()).encode(), "Checksum mismatch")
    run = load(out / "run.json")
    plan = load(out / "job.json")
    check(plan["schema"] == run["schema"] == SPEC and plan["cohort"] == run["cohort"], "Protocol mismatch")
    check(run["files"] == {k: v for k, v in sums.items() if k != "run.json"}, "Bad run references")
    check(run["catalog_sha256"] == stages.PIN["catalogSha256"] and run["revision"] == stages.PIN["revision"],
          "Select the pinned catalog and controller for this run")
    check(set(run["apks"]) == {PACKAGE, TEST} and all(KEY.fullmatch(h) for h in run["apks"].values()),
          "APK provenance missing")
    derived, counts = tables(plan, load(out / "records.json"))
    check(run["sample_count"] == len(plan["cases"]) and counts == run["outcomes"], "Bad outcome counts")
    check(set(derived) == set(names) - {"job.json", "records.json", "run.json"}, "Derived files differ")
    for name, value in derived.items():
        check((out / name).read_bytes() == value, "Cannot reproduce " + name)
    return plan, counts


def run(args):
    plan, files = prepare(args.input)
    check(args.audio and (args.live or all(c["request"]["source"] != "camera" for c in plan["cases"])),
          "Run needs --audio plus --live for sensor cases")
    dev = Device(args)
    apks = dev.preflight(args.app, args.test)
    args.out.mkdir(parents=True, exist_ok=False)
    (args.out / "job.json").write_bytes(canonical(plan))
    bundles = []
    aborted = False
    journal = args.out / "journal.jsonl"
    with journal.open("xb") as stream:
        for i, case in enumerate(plan["cases"], 1):
            bundle = {"id": case["id"]}
            if aborted:
                bundle.update(failed="not_run_after_transport_failure")
            else:
                try:
                    job, record = dev.run(case["request"], files)
                    bundle.update(job=job, record=record)
                    measure(case, bundle)
                except (ValueError, KeyError, TypeError, OSError, subprocess.TimeoutExpired) as failure:
                    # Fail closed on transport/protocol faults. Keep every unrun ID in the denominator.
                    bundle.update(failed=type(failure).__name__)
                    aborted = True
            bundles.append(bundle)
            stream.write(canonical(bundle) + b"\n")
            stream.flush()
            os.fsync(stream.fileno())
            print(i, "/", len(plan["cases"]), case["id"], bundle.get("failed", bundle.get("record", {}).get("outcome")))
    counts = finish(args.out, plan, bundles, apks)
    verify(args.out)
    if journal.read_bytes() == b"".join(canonical(x) + b"\n" for x in bundles):
        journal.unlink()
    print(dict(counts))
    return 2 if counts["HARNESS_ERROR"] or counts["INCOMPLETE"] else 0

def compare(before, after):
    left, _ = verify(before)
    right, _ = verify(after)
    check(left == right, "Cohort, ordered IDs, input content or workflow differs")
    check(all(x["request"]["source"] == "rgb" for x in left["cases"]),
          "Live camera observations are not paired image replays")
    a, b = (load(folder / "records.json") for folder in (before, after))
    transitions, paired = Counter(), 0
    for x, y in zip(a, b, strict=True):
        p, q = x.get("record", {}), y.get("record", {})
        one = "INCOMPLETE" if "failed" in x else p["outcome"]
        two = "INCOMPLETE" if "failed" in y else q["outcome"]
        transitions[(one, two)] += 1
        if one == two == "RESULT":
            match = ("device", "sdk", "auto_read", "touch_exploration", "guides", "speech_speed")
            check(all(p.get(k) is not None and p[k] == q.get(k) for k in match), "Device or UI conditions differ")
            a_hw, b_hw = p.get("hardware", {}), q.get("hardware", {})
            check(all(a_hw.get(k) == b_hw.get(k) for k in ("soc", "abi", "hardware", "power_save", "brightness_setting")),
                  "Hardware or power conditions differ")
            paired += 1
    return dict(total=len(a), both_results=paired, transitions={" -> ".join(k): v for k, v in transitions.items()})


def main():
    cli = argparse.ArgumentParser(description=__doc__)
    sub = cli.add_subparsers(dest="cmd", required=True)
    sub.add_parser("plan").add_argument("input", type=Path)
    launch = sub.add_parser("run")
    launch.add_argument("input", type=Path)
    launch.add_argument("out", type=Path)
    launch.add_argument("--adb", default="adb")
    launch.add_argument("--serial", required=True)
    launch.add_argument("--audio", action="store_true", help="Allow audible in-app speech on the prepared phone")
    launch.add_argument("--live", action="store_true", help="Allow real camera and optional microphone")
    launch.add_argument("--app", type=Path, default=stages.BASE.parent / "Vision-Assistant.apk")
    launch.add_argument("--test", type=Path, default=stages.BASE.parent / "Vision-Assistant-test.apk")
    sub.add_parser("verify").add_argument("result", type=Path)
    pair = sub.add_parser("compare")
    pair.add_argument("before", type=Path)
    pair.add_argument("after", type=Path)
    args = cli.parse_args()
    try:
        if args.cmd == "plan":
            plan, files = prepare(args.input)
            print("ID count", len(plan["cases"]), "input files", len(files), "plan sha256", digest(canonical(plan)))
        elif args.cmd == "verify":
            print(dict(verify(args.result)[1]))
        elif args.cmd == "compare":
            print(json.dumps(compare(args.before, args.after), ensure_ascii=False))
        else:
            return run(args)
    except (ValueError, TypeError, KeyError, OSError, subprocess.TimeoutExpired) as exc:
        cli.error(str(exc))
    return 0


if __name__ == "__main__":
    sys.exit(main())

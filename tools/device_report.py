"""Check one opt-in InstalledPipelineTest run. Does not contact or modify a device."""
from collections import defaultdict
import argparse
import csv
import io
import re
import sys

import stage_report as stage

CASES = ("speech", "objects", "signs", "currency", "scene", "ocr", "questions")
STT_PATHS = {
    (stage.ORT,) * 3, (stage.HTP,) * 3, (stage.CPU,) * 3,
    (stage.CPU, stage.GPU, stage.GPU),
}


def validate(raw):
    rows = list(raw)
    stage.check(sum(r.strip() == "VA_INSTALLED_OK" for r in rows) == 1,
                "Missing completion marker, skipped run, or multiple runs")
    stage.check(any(re.fullmatch(r"OK \(\d+ tests?\)", r.strip()) for r in rows)
                and not any("FAILURES!!!" in r for r in rows), "JUnit did not finish successfully")
    measures = [s.strip().split("\t")[1:] for s in rows if s.lstrip().startswith("VA_MEASURE\t")]
    stage.check(all(len(row) == 5 for row in measures) and tuple(x[0] for x in measures) == CASES,
                "Missing, reordered or duplicate scenario")
    for _, result, *values in measures:
        stage.check(result == "ok" and all(v.isascii() and v.isdigit() and len(v) <= 20 and int(v) > 0 for v in values),
                    "A scenario failed or has no measurements")
    output = io.StringIO()
    stage.report(rows, output)
    events = stage.unpack(rows)
    stage.check(events[0]["sequence"] == 1, "Start a fresh test process to avoid truncated history")
    by_attempt = defaultdict(list)
    by_call = defaultdict(list)
    revisions = defaultdict(set)
    for x in events:
        revisions[x["model"]].add(x["revision"])
        by_call[x["call"]].append(x)
        by_attempt[x["call"], x["attempt"]].append(x)
    stage.check(set(revisions) == stage.MODELS and all(len(v) == 1 for v in revisions.values()),
                "Expected all six models on one revision each")
    succeeded = defaultdict(list)
    for call, group in by_call.items():
        stage.check(group[0]["attempt"] == 1, "Missing first attempt")
        last = by_attempt[call, group[-1]["attempt"]]
        model = last[0]["model"]
        stages = tuple(r["stage"] for r in last)
        routes = tuple(r["route"] for r in last)
        stage.check(all(r["status"] == "ok" for r in last), "A call never completed a successful attempt")
        if model == stage.ASR:
            stage.check(stages == ("frontend", "encoder", "decoder") and routes in STT_PATHS,
                        "Incomplete or incompatible Moonshine path")
        elif model == stage.VND:
            stage.check(stages == ("detector", "classifier") and routes[0] == routes[1],
                        "Both banknote stages must agree in one attempt")
        else:
            stage.check(len(stages) == 1, "Unexpected number of final stages")
        succeeded[model].extend(stages)
    vlm = [name for name in succeeded[stage.VLM] if name != "load"]
    stage.check(vlm == ["image+decode"] * 3 + ["continuation"], "Missing image or question continuation")
    stage.check("load" in succeeded[stage.VLM], "Missing VLM initialization")
    stage.check(succeeded[stage.TTS] == ["espeak+piper_mono"], "Missing Piper")
    for model in (stage.FIND, stage.SIGN):
        stage.check(succeeded[model] == ["detector"], "Missing detector")
    return measures, output.getvalue()


def sample(tier=3):
    # Manufactured rows exercise the checker only. They are never deposited as hardware evidence.
    rows = ["VA_STAGE\t" + "\t".join(stage.KEYS)]
    graphs = [
        (stage.TTS, "espeak+piper_mono", stage.ORT, 1),
        (stage.ASR, "frontend", stage.CPU if tier == 2 else stage.ORT, 2),
        (stage.ASR, "encoder", stage.GPU if tier == 2 else stage.ORT, 2),
        (stage.ASR, "decoder", stage.GPU if tier == 2 else stage.ORT, 2),
        (stage.FIND, "detector", stage.ORT, 3),
        (stage.SIGN, "detector", stage.ORT, 4),
        (stage.VND, "detector", stage.ORT, 5),
        (stage.VND, "classifier", stage.ORT, 5),
    ] + [(stage.VLM, name, "llamacpp_mtmd", index + 6) for index, name in enumerate(
            ["load", "image+decode", "load", "image+decode", "load", "image+decode", "continuation"])]
    for seq, (model, name, route, call) in enumerate(graphs, 1):
        revision = ":".join([stage.PIN["catalogSha256"], stage.PIN["version"], model,
                             stage.LEVELS[2 if model == stage.VLM else tier - 1], "", stage.LEVELS[tier - 1], ""])
        rows.append(f"VA_STAGE\t{seq}\t{call}\t1\t{seq * 100}\t{model}\t{name}\t{route}\t{revision}\tok\t50")
    rows.extend(f"VA_MEASURE\t{name}\tok\t100\t200\t100" for name in CASES)
    rows += ["VA_INSTALLED_OK", "OK (1 test)"]
    return rows


def self_test():
    for tier in (2, 3):
        measures, output = validate(sample(tier))
        assert len(measures) == 7 and len(output.splitlines()) == 16
    valid = "\n".join(sample(2))
    inputs = [
        valid.replace("VA_INSTALLED_OK", "skipped"),
        valid.replace("OK (1 test)", "FAILURES!!!"),
        valid.replace("\tcontinuation\t", "\timage+decode\t"),
        valid.replace("\tencoder\t" + stage.GPU, "\tencoder\t" + stage.CPU),
        valid.replace("\tclassifier\t", "\tdetector\t"),
        valid.replace("\tquestions\tok", "\tquestions\tfailed"),
        valid.replace("\tobjects\tok", "\tsigns\tok"),
        valid.replace(stage.PIN["catalogSha256"], "0" * 64),
        valid.replace("\tok\t50", "\tloaded\t50"),
        valid.replace("VA_STAGE\t1\t", "VA_STAGE\t2\t"),
        valid + "\n" + valid,
    ]
    for bad in inputs:
        try:
            validate(bad.splitlines())
        except ValueError:
            continue
        raise AssertionError("Malformed data accepted")
    print("Two synthetic stage traces accepted,", len(inputs), "negative controls rejected. No device.")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--self-test", action="store_true")
    parser.add_argument("--measurements", action="store_true", help="Report group time and PSS instead of graph records")
    args = parser.parse_args()
    if args.self_test:
        self_test()
    else:
        try:
            results, records = validate(sys.stdin)
        except ValueError as error:
            parser.error(str(error))
        if args.measurements:
            writer = csv.writer(sys.stdout, delimiter="\t", lineterminator="\n")
            writer.writerow(["case", "status", "group_us", "pss_before_kib", "pss_after_kib"])
            writer.writerows(results)
        else:
            sys.stdout.write(records)

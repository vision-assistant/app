"""Host ABI contracts. ONNX fixtures are deterministic graphs, not release weights."""
import importlib.util
import math
import os
from pathlib import Path
import subprocess
import sys


def run(executable, *args, rows=""):
    result = subprocess.run([str(executable), *args], input=rows, text=True,
                            encoding="utf-8", stdout=subprocess.PIPE, check=True)
    if not result.stdout.strip():
        raise RuntimeError("No host samples were executed")
    print(result.stdout, end="")
    return [line.split("\t") for line in result.stdout.splitlines()]


def kv(executable):
    # The ONNX decoder uses different prefixes and interleaved key/value names.
    rows = "".join(
        f"{io} {prefix}_key_values_{layer}_{role} {base + layer}\n"
        for io, prefix in (("inputs", "past"), ("outputs", "present"))
        for layer in range(6) for role, base in (("key", 0), ("value", 6))
    )
    result = run(executable, rows=rows)
    assert result == [["inputs=12 outputs=12 legacy_misrouted=12 invalid_rejected=6 multilayer=ok"]]


def genie(executable):
    for name in ["genie_config.json", "vision_encoder.bin", "tokenizer.json"]:
        Path(name).write_text("{}", encoding="utf-8")
    for event in ("ok", "before", "after", "both", "template", "cancel", "follow_fail",
                  "reject", "stop", "limit", "explicit_eos", "callback_only", "fd_fail",
                  "allocate_fail", "map_fail", "link_fail"):
        events = run(executable, event)
        assert [row[:2] for row in events[:3]] == [[event, str(i)] for i in range(3)]
        assert all(row[-1] == "1" for row in events[1:3]), events


def configure_ort():
    if os.getenv("VA_HOST_ORT"):
        lib = Path(os.environ["VA_HOST_ORT"]).resolve(strict=True)
    else:
        spec = importlib.util.find_spec("onnxruntime")
        capi = Path(spec.origin).parent / "capi"
        pattern = "onnxruntime.dll" if os.name == "nt" else "libonnxruntime.so*"
        lib = next(capi.glob(pattern)).resolve(strict=True)
    os.environ["VA_HOST_ORT"] = str(lib)
    if os.name != "nt":
        Path("libonnxruntime.so").unlink(missing_ok=True)
        Path("libonnxruntime.so").symlink_to(lib)
        os.environ["LD_LIBRARY_PATH"] = os.pathsep.join([str(Path.cwd()), os.getenv("LD_LIBRARY_PATH", "")])


def model(path, name, side, output):
    """Use the actual input tensor to feed a predictable output shape through real ORT."""
    import onnx
    from onnx import helper, TensorProto, numpy_helper

    inp = helper.make_tensor_value_info(name, TensorProto.FLOAT, [1, 3, side, side])
    out = helper.make_tensor_value_info("predictions", TensorProto.FLOAT, list(output.shape))
    nodes = [helper.make_node("ReduceMean", [name], ["avg"], keepdims=0),
             helper.make_node("Mul", ["avg", "slope"], ["offset"]),
             helper.make_node("Add", ["offset", "baseline"], ["predictions"])]
    init = [numpy_helper.from_array(output, "baseline"),
            helper.make_tensor("slope", TensorProto.FLOAT, [], [1.e-6])]
    graph = helper.make_graph(nodes, "host-contract", [inp], [out], init)
    graph_model = helper.make_model(graph, opset_imports=[helper.make_opsetid("", 17)], ir_version=9)
    onnx.checker.check_model(graph_model)
    path.parent.mkdir(exist_ok=True, parents=True)
    onnx.save(graph_model, str(path))


def vision(executable):
    import numpy as np
    configure_ort()
    fusion = executable.stem == "fusion_host"
    classes, side = (9, 640) if fusion else (365, 64)
    predictions = np.zeros((1, classes + 4, 21 * (side // 32) ** 2), dtype=np.float32)
    predictions[0, :4, 0] = [side * 0.5, side * 0.5, side * 0.6, side * 0.5]
    predictions[0, 4, 0] = 0.94
    sample = "frame 96 96\n"
    Path("frame.rgb").write_bytes(bytes((i * 13 + i // 29) % 256 for i in range(96 * 96 * 3)))
    if fusion:
        model(Path("detector.onnx"), "images", side, predictions)
        model(Path("classifier.onnx"), "image", 224, np.array([[5.0] + [0.] * 9], dtype=np.float32))
        output = run(executable, "detector.onnx", "classifier.onnx", "0.4", "0.3", "0.5", "12", "10",
                     rows=sample)
        assert [row[:2] for row in output] == [["frame", "rgb"], ["frame", "enhance"]]
        for row in output:
            assert row[6] == "1" and len(row) == 8, row
            packet = list(map(float, row[-1].split(",")))
            assert len(packet) == 17 and packet[4] == 0 and math.isclose(packet[5], .94, abs_tol=1e-4)
            assert packet[6] > .9 and math.isclose(sum(packet[6:-1]), 1., abs_tol=1e-5)
            assert math.isfinite(packet[-1])
    else:
        model(Path("yoloe-11s/detector.onnx"), "images", side, predictions)
        output = run(executable, "yoloe-11s", rows=f"0.4 0.5 0.1 {side} 12\n" + "0.4 " * classes + "\n" + sample)
        assert len(output) == 1 and output[0][0] == "frame" and output[0][4] == "1"
        item = list(map(float, output[0][5].split(",")))
        assert item[0] == 0 and math.isclose(item[1], .94, abs_tol=1e-4)
        assert np.allclose(item[2:], [.2, .25, .8, .75], atol=.001)


if __name__ == "__main__":
    # CTest redirects stdout. Windows may otherwise recode Vietnamese results to CP1252.
    sys.stdout.reconfigure(encoding="utf-8")
    if not __debug__:
        raise RuntimeError("Run with Python assertions enabled")
    executable = Path(sys.argv[1]).resolve(strict=True)
    for var in ("TEMP", "TMP", "TMPDIR"):
        os.environ[var] = str(Path.cwd())
    if executable.stem == "kv_contract":
        kv(executable)
    elif executable.stem == "genie_contract":
        genie(executable)
    elif executable.stem in {"fusion_host", "release_host"}:
        vision(executable)
        if executable.stem == "release_host":
            from moonshine import speech
            speech(executable, run)
    else:
        raise ValueError(executable)

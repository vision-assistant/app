"""Exercise the real Moonshine graph bindings on deterministic, synthetic ONNX tensors."""

from pathlib import Path

import numpy as np
import onnx
from onnx import helper, numpy_helper, TensorProto


def graph(path, inputs, output, nodes, weights):
    def tensor(name, shape):
        return helper.make_tensor_value_info(name, TensorProto.FLOAT, list(shape))

    body = helper.make_graph(nodes, path.stem, [tensor(*entry) for entry in inputs], [tensor(*output)],
                             [numpy_helper.from_array(np.asarray(value), key) for key, value in weights.items()])
    model = helper.make_model(body, opset_imports=[helper.make_opsetid("", 17)], ir_version=9)
    onnx.checker.check_model(model)
    onnx.save(model, str(path))


def speech(executable, run):
    """PCM has a mean absolute value below 0.05. A misrouted mask is above 0.05."""
    root = Path("moonshine-tiny-vi")
    root.mkdir(exist_ok=True)
    (root / "decoder_kv.onnx").unlink(missing_ok=True)
    (root / "vocab.tsv").write_text("3\tPCM\n4\tMASK\n", encoding="utf-8")
    t = np.arange(16000) / 16000
    signal = .12 * np.sin(2 * np.pi * 200 * t) * (1 + .95 * np.sin(2 * np.pi * 4 * t))
    signal.astype(np.float32).tofile("utterance.f32")
    node = helper.make_node
    audio = (1, 162240)
    hidden = (1, 421, 288)
    positions = 133
    graph(root / "encoder.onnx", [("hidden_states", hidden), ("attention_mask", audio)], ("encoded", hidden),
          [node("Identity", ["hidden_states"], ["encoded"])], {})

    def logits(index):
        scores = np.zeros((1, 32768), dtype=np.float32)
        scores[0, index] = 40.
        return scores

    graph(root / "decoder.onnx",
          [("ids", (1, positions)), ("self_mask", (positions, positions)), ("cross_mask", (positions, 421)),
           ("cos", (positions, 32)), ("sin", (positions, 32)), ("encoder_hidden_states", hidden),
           ("last_index", (1,))], ("logits", (1, 32768)),
          [node("ReduceMean", ["encoder_hidden_states"], ["value"], keepdims=0),
           node("Greater", ["value", "threshold"], ["is_mask"]),
           node("Where", ["is_mask", "mask_scores", "audio_scores"], ["first"]),
           node("Greater", ["last_index", "zero"], ["done"]),
           node("Where", ["done", "eos_scores", "first"], ["logits"])],
          {"threshold": np.float32(.05), "zero": np.float32(0), "mask_scores": logits(4),
           "audio_scores": logits(3), "eos_scores": logits(2)})

    pcm, mask = ("input_values", audio), ("attention_mask", audio)
    for inputs in ([pcm], [pcm, mask], [mask, pcm]):
        graph(root / "frontend.onnx", inputs, ("features", hidden),
              [node("Abs", ["input_values"], ["magnitude"]),
               node("ReduceMean", ["magnitude"], ["level"], keepdims=0),
               node("Expand", ["level", "shape"], ["features"])], {"shape": np.array(hidden, dtype=np.int64)})
        print("frontend:", [name for name, _ in inputs])
        result, = run(executable, root.name, rows="utterance 16000\n")
        assert result[:3] == ["utterance", "1", "0"] and result[4:10:2] == ["3"] * 3, result
        assert result[-1] == "PCM", result

    # Reverse all 12 present outputs. Only a name-based binding will see the two
    # different sentinels in past layer 0 on step two and finish after the PCM token.
    check_cache(root, hidden, positions, logits)
    result, = run(executable, "moonshine-kv", rows="utterance 16000\n")
    assert result[:3] == ["utterance", "1", "1"] and result[4:10:2] == ["3"] * 3, result
    assert result[-1] == "PCM", result


def check_cache(root, hidden, positions, logits):
    def tensor(name, shape):
        return helper.make_tensor_value_info(name, TensorProto.FLOAT, list(shape))

    node = helper.make_node
    current = [("input_ids", (1,)), ("self_mask", (1, positions)), ("cross_mask", (1, 421)),
               ("cos", (1, 32)), ("sin", (1, 32)), ("encoder_hidden_states", hidden),
               ("write_mask", (1, positions))]
    cache = [(f"key_values_{layer}_{kind}", (1, 8, positions, 36))
             for layer in range(6) for kind in ("key", "value")]
    inputs = [tensor(*item) for item in current] + [tensor("past_" + name, shape) for name, shape in cache]
    outputs = [tensor("present_" + name, shape) for name, shape in reversed(cache)] + [tensor("logits", (1, 32768))]
    nodes = []
    values = {"pcm": logits(3), "bad": logits(4), "eos": logits(2),
              "zero": np.float32(0), "one": np.float32(1), "two": np.float32(2)}
    for index, (name, _) in enumerate(cache):
        delta = "delta_" + str(index)
        values[delta] = np.float32(index + 1)
        nodes.append(node("Add", ["past_" + name, delta], ["present_" + name]))
    for kind in ("key", "value"):
        nodes.append(node("ReduceMean", ["past_key_values_0_" + kind], [kind], keepdims=0))
    nodes.extend([node("Equal", ["key", "zero"], ["first"]),
                  node("Equal", ["key", "one"], ["key_ok"]),
                  node("Equal", ["value", "two"], ["value_ok"]),
                  node("And", ["key_ok", "value_ok"], ["ready"]),
                  node("Where", ["ready", "eos", "bad"], ["next"]),
                  node("Where", ["first", "pcm", "next"], ["logits"])])
    body = helper.make_graph(nodes, "kv", inputs, outputs,
                             [numpy_helper.from_array(np.asarray(value), key) for key, value in values.items()])
    model = helper.make_model(body, opset_imports=[helper.make_opsetid("", 17)], ir_version=9)
    onnx.checker.check_model(model)
    onnx.save(model, str(root / "decoder_kv.onnx"))

#!/usr/bin/env python3
"""Export FontGPT v2.6 pen-walk logits to ONNX and verify with ONNX Runtime.

This first conversion exports the model's full-context next-token logits graph.
The Python/Android host owns the autoregressive token loop and pen-walk grammar.
It intentionally does not pretend that exporting this graph alone completes APK
integration; cache-aware one-step decoding is a follow-up optimization.
"""
from __future__ import annotations

import argparse
import hashlib
import json
import sys
import time
from pathlib import Path
from typing import Any

import numpy as np
import torch
import torch.nn as nn


def sha256(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as f:
        for chunk in iter(lambda: f.read(4 * 1024 * 1024), b""):
            h.update(chunk)
    return h.hexdigest()


class NextTokenLogits(nn.Module):
    """Wrap the public model forward pass and return only the final time step."""

    def __init__(self, model: nn.Module):
        super().__init__()
        self.model = model

    def forward(self, tokens: torch.Tensor, text_context: torch.Tensor) -> torch.Tensor:
        result = self.model(tokens, text_context)
        logits = result[0] if isinstance(result, (tuple, list)) else result
        if not isinstance(logits, torch.Tensor) or logits.ndim != 3:
            raise RuntimeError(
                "Unexpected FontGPT forward output; expected logits [batch, sequence, vocab], "
                f"received {type(logits).__name__}"
            )
        return logits[:, -1, :]


def make_sample(model, dataset, device: torch.device, seq_len: int = 24):
    """Build valid-range smoke-test IDs without relying on any image/font fixture."""
    vocab = int(model.cfg.vocab_size)
    st = dataset.stroke_tok
    candidate = [
        int(st.BOS), int(st.DOWN), 0, 2, 4, 6, int(st.UP),
        int(st.WORD), int(st.WORD), int(st.DOWN), 1, 3, 5, 7, int(st.UP),
    ]
    if any(t < 0 or t >= vocab for t in candidate):
        raise RuntimeError(
            f"Checkpoint tokenizer emitted an out-of-range token: vocab={vocab}, tokens={candidate}"
        )
    if seq_len > len(candidate):
        candidate += [int(st.WORD)] * (seq_len - len(candidate))
    else:
        candidate = candidate[:seq_len]
    token_ids = torch.tensor([candidate], dtype=torch.long, device=device)

    encoded = np.asarray(dataset.encode_text("H o a g 5"), dtype=np.int64)
    if encoded.ndim != 1:
        raise RuntimeError(f"Unexpected encoded text shape: {encoded.shape}")
    context = torch.from_numpy(encoded[None, :]).to(device=device, dtype=torch.long)
    return token_ids, context


def compare_logits(reference: np.ndarray, candidate: np.ndarray) -> dict[str, Any]:
    ref = np.asarray(reference, dtype=np.float32)
    got = np.asarray(candidate, dtype=np.float32)
    if ref.shape != got.shape:
        raise RuntimeError(f"ONNX output shape mismatch: torch={ref.shape}, onnx={got.shape}")
    diff = np.abs(ref - got)
    ref_norm = np.linalg.norm(ref, axis=-1)
    got_norm = np.linalg.norm(got, axis=-1)
    cosine = np.sum(ref * got, axis=-1) / np.maximum(ref_norm * got_norm, 1e-12)
    top1 = np.mean(ref.argmax(-1) == got.argmax(-1))
    return {
        "shape": list(ref.shape),
        "max_abs_error": float(diff.max(initial=0.0)),
        "mean_abs_error": float(diff.mean()),
        "mean_cosine_similarity": float(cosine.mean()),
        "top1_agreement": float(top1),
    }


def export_one(model, dataset, out_path: Path, device: torch.device, seq_len: int):
    wrapper = NextTokenLogits(model).eval()
    tokens, context = make_sample(model, dataset, device, seq_len)
    with torch.inference_mode():
        torch_out = wrapper(tokens, context).detach().cpu().numpy()

    torch.onnx.export(
        wrapper,
        (tokens, context),
        str(out_path),
        export_params=True,
        opset_version=18,
        do_constant_folding=True,
        input_names=["tokens", "text_context"],
        output_names=["next_token_logits"],
        dynamic_axes={"tokens": {1: "prefix_tokens"}},
        training=torch.onnx.TrainingMode.EVAL,
        dynamo=False,
    )
    return wrapper, tokens, context, torch_out


def verify_onnx(model_path: Path, wrapper, dataset, tokens, context, torch_out):
    import onnx
    import onnxruntime as ort

    graph = onnx.load(str(model_path), load_external_data=True)
    onnx.checker.check_model(graph)
    session = ort.InferenceSession(str(model_path), providers=["CPUExecutionProvider"])
    actual = session.run(
        ["next_token_logits"],
        {
            "tokens": tokens.detach().cpu().numpy().astype(np.int64),
            "text_context": context.detach().cpu().numpy().astype(np.int64),
        },
    )[0]
    metrics = compare_logits(torch_out, actual)

    st = dataset.stroke_tok
    vocab = int(wrapper.model.cfg.vocab_size)
    ids = [
        int(st.BOS), int(st.DOWN), 0, 2, 4, 6, int(st.UP), int(st.WORD),
        int(st.WORD), int(st.DOWN), 1, 3, 5, 7, int(st.UP), int(st.WORD),
        int(st.DOWN), 0, 2, 4, int(st.UP), int(st.WORD), int(st.WORD), int(st.END),
    ]
    if any(x < 0 or x >= vocab for x in ids):
        raise RuntimeError("Dynamic-length smoke prompt contains an invalid token ID")
    longer_tokens = torch.tensor([ids], dtype=torch.long, device=tokens.device)
    with torch.inference_mode():
        longer_torch = wrapper(longer_tokens, context).detach().cpu().numpy()
    longer_onnx = session.run(
        ["next_token_logits"],
        {
            "tokens": longer_tokens.cpu().numpy().astype(np.int64),
            "text_context": context.cpu().numpy().astype(np.int64),
        },
    )[0]
    longer_metrics = compare_logits(longer_torch, longer_onnx)

    if metrics["max_abs_error"] > 2e-3 or longer_metrics["max_abs_error"] > 2e-3:
        raise RuntimeError(
            "FP32 ONNX parity check failed: "
            + json.dumps({"sample": metrics, "dynamic": longer_metrics})
        )
    return {
        "sample": metrics,
        "dynamic_length": longer_metrics,
        "providers": ["CPUExecutionProvider"],
    }


def json_safe(value):
    if isinstance(value, (np.integer,)):
        return int(value)
    if isinstance(value, (np.floating,)):
        return float(value)
    if isinstance(value, np.ndarray):
        return value.tolist()
    if isinstance(value, torch.Tensor):
        return value.detach().cpu().tolist()
    raise TypeError(f"Cannot JSON-encode {type(value).__name__}")


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--model-dir", required=True, type=Path)
    parser.add_argument("--checkpoint", default="fontgpt_v2.6_rlsoupx_ckpt1.pt")
    parser.add_argument("--output-dir", required=True, type=Path)
    parser.add_argument("--quantize", action="store_true")
    parser.add_argument("--sample-seq-len", type=int, default=24)
    args = parser.parse_args()

    args.model_dir = args.model_dir.resolve()
    args.output_dir.mkdir(parents=True, exist_ok=True)
    sys.path.insert(0, str(args.model_dir / "code"))
    import pengpt as pg

    checkpoint = args.model_dir / args.checkpoint
    if not checkpoint.is_file():
        raise FileNotFoundError(f"FontGPT checkpoint not found: {checkpoint}")

    device = torch.device("cpu")
    started = time.time()
    model, dataset, _data_cfg, ckpt = pg.load_for_sampling(str(checkpoint), device=device)
    model.eval()
    if int(model.cfg.vocab_size) <= 0 or int(model.cfg.block_size) <= 0:
        raise RuntimeError("Loaded checkpoint has invalid vocabulary or context-window dimensions")

    fp32_path = args.output_dir / "fontgpt_v2.6_fp32.onnx"
    wrapper, tokens, context, torch_out = export_one(
        model, dataset, fp32_path, device, args.sample_seq_len
    )
    verification = verify_onnx(fp32_path, wrapper, dataset, tokens, context, torch_out)

    quant_metrics = None
    int8_path = None
    if args.quantize:
        from onnxruntime.quantization import QuantType, quantize_dynamic
        import onnxruntime as ort

        int8_path = args.output_dir / "fontgpt_v2.6_int8.onnx"
        quantize_dynamic(
            model_input=str(fp32_path),
            model_output=str(int8_path),
            per_channel=True,
            weight_type=QuantType.QInt8,
            op_types_to_quantize=["MatMul", "Gemm"],
        )
        quant_session = ort.InferenceSession(
            str(int8_path), providers=["CPUExecutionProvider"]
        )
        quant_output = quant_session.run(
            ["next_token_logits"],
            {
                "tokens": tokens.cpu().numpy().astype(np.int64),
                "text_context": context.cpu().numpy().astype(np.int64),
            },
        )[0]
        quant_metrics = compare_logits(torch_out, quant_output)

    merges = [list(map(int, merge)) for merge in ckpt.get("merges", [])]
    model_config = {
        key: (value.item() if hasattr(value, "item") else value)
        for key, value in vars(model.cfg).items()
    }
    metadata = {
        "model": "FontGPT v2.6",
        "checkpoint": args.checkpoint,
        "checkpoint_sha256": sha256(checkpoint),
        "model_parameters": sum(parameter.numel() for parameter in model.parameters()),
        "model_config": model_config,
        "special_tokens": {
            "pad": int(dataset.stroke_tok.PAD),
            "end": int(dataset.stroke_tok.END),
            "word": int(dataset.stroke_tok.WORD),
            "bos": int(dataset.stroke_tok.BOS),
            "down": int(dataset.stroke_tok.DOWN),
            "up": int(dataset.stroke_tok.UP),
        },
        "walk_merges": merges,
        "pen_deltas": model.pen_deltas.detach().cpu().tolist(),
        "export": {
            "kind": "full-context next-token logits",
            "opset": 18,
            "fp32_file": fp32_path.name,
            "int8_file": None if int8_path is None else int8_path.name,
            "fp32_verification": verification,
            "int8_verification": quant_metrics,
            "elapsed_seconds": round(time.time() - started, 3),
        },
        "runtime_note": (
            "This graph recomputes the complete supplied token prefix for each next-token step. "
            "It verifies PyTorch-to-ONNX conversion, but a cache-aware prefill/decode pair is "
            "required before production mobile integration."
        ),
    }
    (args.output_dir / "fontgpt_v2.6_runtime_metadata.json").write_text(
        json.dumps(metadata, ensure_ascii=False, indent=2, default=json_safe),
        encoding="utf-8",
    )
    report = {
        "status": "PASS",
        "checkpoint": args.checkpoint,
        "fp32_bytes": fp32_path.stat().st_size,
        "fp32_sha256": sha256(fp32_path),
        "int8_bytes": None if int8_path is None else int8_path.stat().st_size,
        "int8_sha256": None if int8_path is None else sha256(int8_path),
        "verification": verification,
        "int8_verification": quant_metrics,
        "elapsed_seconds": round(time.time() - started, 3),
    }
    (args.output_dir / "conversion_report.json").write_text(
        json.dumps(report, ensure_ascii=False, indent=2), encoding="utf-8"
    )
    print(json.dumps(report, ensure_ascii=False, indent=2), flush=True)


if __name__ == "__main__":
    main()

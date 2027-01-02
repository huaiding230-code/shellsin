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


def install_onnx_compatible_cummax():
    """Replace FontGPT's two indexed-prefix cummax uses with ONNX ScatterElements.

    In v2.6 forward(), both calls are monotonic-index lookups:
      * rank-3: where(valid, timestep_index, -1), along token dimension 1;
      * rank-2: where(token_is_special, timestep_index, 0), along token dimension 1.
    Only the cumulative values are consumed by the model. The original indices output
    is unused. ScatterElements(reduction='max') plus CumSum computes the same prefix
    result in O(T), unlike a pairwise T*T expansion.
    """
    original = torch.cummax
    original_tensor_method = torch.Tensor.cummax

    def onnx_cummax(input: torch.Tensor, dim: int, *, out=None):
        if out is not None:
            raise RuntimeError("FontGPT ONNX export does not use cummax(out=...)")
        rank = input.dim()
        normalized_dim = dim if dim >= 0 else rank + dim
        if normalized_dim != 1 or rank not in (2, 3):
            # Preserve regular eager behavior for any unexpected non-model use.
            return original(input, dim)

        if rank == 3:
            # Invalid pen-position markers are -1; timestep 0 remains a valid marker.
            active = input >= 0
            baseline = -1
        else:
            # The second call uses zero as its no-hit value; timestep 0 is equivalent
            # whether or not token 8 occurs there, so only positive indices are updates.
            active = input > 0
            baseline = 0

        time_length = input.size(normalized_dim)
        position_shape = [1] * rank
        position_shape[normalized_dim] = time_length
        positions = torch.arange(
            time_length, dtype=torch.int64, device=input.device
        ).reshape(position_shape).expand_as(input)

        counts = torch.cumsum(active.to(dtype=torch.int64), dim=normalized_dim)
        accumulator_shape = list(input.shape)
        accumulator_shape[normalized_dim] += 1

        value_seed = torch.full(
            accumulator_shape, baseline, dtype=input.dtype, device=input.device
        )
        value_updates = torch.where(
            active, input, torch.full_like(input, baseline)
        )
        value_accumulator = value_seed.scatter_reduce(
            normalized_dim, counts, value_updates, reduce="amax", include_self=True
        )
        values = torch.gather(value_accumulator, normalized_dim, counts)

        index_seed = torch.zeros(
            accumulator_shape, dtype=torch.int64, device=input.device
        )
        index_updates = torch.where(active, positions, torch.zeros_like(positions))
        index_accumulator = index_seed.scatter_reduce(
            normalized_dim, counts, index_updates, reduce="amax", include_self=True
        )
        indices = torch.gather(index_accumulator, normalized_dim, counts)
        return torch.return_types.cummax((values, indices))

    torch.cummax = onnx_cummax
    torch.Tensor.cummax = onnx_cummax
    return original, original_tensor_method


def install_onnx_compatible_rms_norm():
    """Expand fused RMSNorm into standard ReduceMean/Mul/Add/Rsqrt ops."""
    import torch.nn.functional as functional

    original_functional = functional.rms_norm
    original_torch = torch.rms_norm

    def primitive_rms_norm(
        input: torch.Tensor,
        normalized_shape,
        weight: torch.Tensor | None = None,
        eps: float | None = None,
    ) -> torch.Tensor:
        normalized_shape = tuple(normalized_shape)
        if not normalized_shape or tuple(input.shape[-len(normalized_shape):]) != normalized_shape:
            raise RuntimeError(
                "Unsupported FontGPT RMSNorm shape: "
                f"input={tuple(input.shape)} normalized_shape={normalized_shape}"
            )
        axes = tuple(range(input.dim() - len(normalized_shape), input.dim()))
        effective_eps = torch.finfo(input.dtype).eps if eps is None else eps
        mean_square = torch.mean(input * input, dim=axes, keepdim=True)
        output = input * torch.rsqrt(mean_square + effective_eps)
        if weight is not None:
            output = output * weight
        return output

    functional.rms_norm = primitive_rms_norm
    torch.rms_norm = primitive_rms_norm
    return original_functional, original_torch



def install_onnx_compatible_cumprod():
    """Rewrite FontGPT's binary-prefix cumprod using standard CumSum + Equal.

    The official v2.6 graph calls cumprod on a Long tensor produced from a
    boolean range check (values are exactly 0 or 1). For such input,
    cumprod(x) equals cumsum(x == 0) == 0, with the original integer dtype.
    This is the exact prefix-AND semantics required by the token matcher.
    """
    original = torch.cumprod
    original_tensor_method = torch.Tensor.cumprod

    def onnx_cumprod(input: torch.Tensor, dim: int, dtype=None):
        if input.dtype == torch.bool:
            invalid = (~input).to(dtype=torch.int64)
            result = torch.cumsum(invalid, dim=dim) == 0
            return result if dtype is None else result.to(dtype=dtype)

        # FontGPT v2.6 only uses this branch with 0/1 integral tensors.
        if not (input.dtype.is_floating_point or input.dtype.is_complex):
            valid_binary = torch.logical_or(input == 0, input == 1)
        else:
            valid_binary = torch.logical_or(input == 0, input == 1)
        if not bool(torch.all(valid_binary)):
            return original(input, dim, dtype=dtype)

        invalid = (input == 0).to(dtype=torch.int64)
        result = (torch.cumsum(invalid, dim=dim) == 0).to(dtype=input.dtype)
        return result if dtype is None else result.to(dtype=dtype)

    torch.cumprod = onnx_cumprod
    torch.Tensor.cumprod = onnx_cumprod
    return original, original_tensor_method


def install_onnx_compatible_gqa():
    """Expand grouped-query attention K/V heads before calling standard SDPA.

    PyTorch's GQA semantics repeat each KV head across its query-head group.
    Materializing that repeat explicitly avoids the legacy ONNX exporter's
    unsupported enable_gqa=True branch while preserving the attention math.
    """
    import torch.nn.functional as functional

    original = functional.scaled_dot_product_attention

    def expanded_sdpa(
        query: torch.Tensor,
        key: torch.Tensor,
        value: torch.Tensor,
        attn_mask=None,
        dropout_p: float = 0.0,
        is_causal: bool = False,
        scale=None,
        enable_gqa: bool = False,
    ):
        if enable_gqa:
            query_heads = query.size(-3)
            key_heads = key.size(-3)
            value_heads = value.size(-3)
            if key_heads != value_heads or key_heads <= 0 or query_heads % key_heads:
                raise RuntimeError(
                    "Invalid FontGPT GQA head counts: "
                    f"query={query_heads}, key={key_heads}, value={value_heads}"
                )
            group_size = query_heads // key_heads
            key = key.repeat_interleave(group_size, dim=-3)
            value = value.repeat_interleave(group_size, dim=-3)
        return original(
            query,
            key,
            value,
            attn_mask=attn_mask,
            dropout_p=dropout_p,
            is_causal=is_causal,
            scale=scale,
            enable_gqa=False,
        )

    functional.scaled_dot_product_attention = expanded_sdpa
    return original


def verify_gqa_decomposition():
    """Check grouped K/V expansion against PyTorch native GQA."""
    import torch.nn.functional as functional

    torch.manual_seed(2301)
    query = torch.randn(1, 12, 9, 64, dtype=torch.float32)
    key = torch.randn(1, 3, 9, 64, dtype=torch.float32)
    value = torch.randn(1, 3, 9, 64, dtype=torch.float32)
    mask = torch.ones(1, 1, 9, 9, dtype=torch.bool).tril()
    expected = functional.scaled_dot_product_attention(
        query, key, value, attn_mask=mask, dropout_p=0.0,
        is_causal=False, enable_gqa=True,
    )
    expanded_key = key.repeat_interleave(4, dim=-3)
    expanded_value = value.repeat_interleave(4, dim=-3)
    actual = functional.scaled_dot_product_attention(
        query, expanded_key, expanded_value, attn_mask=mask,
        dropout_p=0.0, is_causal=False, enable_gqa=False,
    )
    max_error = float((expected - actual).abs().max().item())
    if max_error > 1e-6:
        raise RuntimeError(f"GQA expansion parity failed: max_abs_error={max_error}")
    return {"query_heads": 12, "kv_heads": 3, "group_size": 4, "max_abs_error": max_error}



def verify_cumprod_decomposition():
    """Verify exact prefix-product semantics for the actual Long 0/1 inputs."""
    examples = [
        torch.tensor([[1, 1, 1], [1, 0, 1]], dtype=torch.int64),
        torch.tensor([[0, 1, 1], [1, 1, 0]], dtype=torch.int64),
        torch.tensor([[1, 1, 0, 0, 1]], dtype=torch.int64),
    ]
    for value in examples:
        expected = torch.cumprod(value, dim=1)
        invalid = (value == 0).to(torch.int64)
        actual = (torch.cumsum(invalid, dim=1) == 0).to(value.dtype)
        if not torch.equal(expected, actual):
            raise RuntimeError(
                "ONNX cumprod decomposition mismatch: "
                f"expected={expected.tolist()} actual={actual.tolist()}"
            )
    return {"binary_prefix_cumprod": "PASS", "semantics": "exact_cumulative_prefix_and"}



def verify_cummax_decomposition():
    """Compare the replacement with torch.cummax on both exact FontGPT input forms."""
    original = torch.cummax

    def replacement_for_test(input: torch.Tensor, dim: int):
        rank = input.dim()
        if rank == 3:
            active, baseline = input >= 0, -1
        elif rank == 2:
            active, baseline = input > 0, 0
        else:
            raise AssertionError(f"unexpected cummax rank: {rank}")
        n = input.size(dim)
        shape = [1] * rank
        shape[dim] = n
        positions = torch.arange(n, device=input.device, dtype=torch.int64).reshape(shape).expand_as(input)
        counts = torch.cumsum(active.to(torch.int64), dim=dim)
        seed_shape = list(input.shape)
        seed_shape[dim] += 1
        value_seed = torch.full(seed_shape, baseline, dtype=input.dtype, device=input.device)
        value_src = torch.where(active, input, torch.full_like(input, baseline))
        values = torch.gather(
            value_seed.scatter_reduce(dim, counts, value_src, reduce="amax", include_self=True),
            dim, counts,
        )
        index_seed = torch.zeros(seed_shape, dtype=torch.int64, device=input.device)
        index_src = torch.where(active, positions, torch.zeros_like(positions))
        indices = torch.gather(
            index_seed.scatter_reduce(dim, counts, index_src, reduce="amax", include_self=True),
            dim, counts,
        )
        return values, indices

    # Rank-3: per-axis marker table OR HOP token; invalid entries are -1.
    x3 = torch.tensor(
        [[[-1, -1], [1, -1], [-1, 2], [3, 3], [-1, -1], [5, -1]]],
        dtype=torch.int64,
    )
    # Rank-2: last token-8 position, with zero as the no-hit value.
    x2 = torch.tensor([[0, 0, 2, 0, 4, 0, 0, 7, 0]], dtype=torch.int64)
    for value in (x3, x2):
        expected = original(value, 1)
        actual = replacement_for_test(value, 1)
        if not torch.equal(expected.values, actual[0]):
            raise RuntimeError(
                "ONNX cummax decomposition mismatch: "
                f"expected={expected.values.tolist()} actual={actual[0].tolist()}"
            )
        # The official FontGPT forward graph consumes .values only; its .indices
        # result is dead in both call sites and is intentionally not part of ONNX.
    return {"rank3_values": "PASS", "rank2_values": "PASS", "unused_indices": "not exported"}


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



class FontGptCachePrefill(nn.Module):
    """Run the complete reference prefix once and return the real per-layer KV cache."""

    def __init__(self, model: nn.Module, pengpt_module):
        super().__init__()
        self.model = model
        self.pengpt = pengpt_module
        self.cross_index = next(
            i for i, layer in enumerate(model.blocks) if hasattr(layer, "cross_attn")
        )

    def forward(self, tokens: torch.Tensor, text_context: torch.Tensor):
        model = self.model
        batch, length = tokens.shape
        safe = model.unraster(tokens)
        pen = model.pen_walk(safe)
        start = model.start_of(safe, pen)
        labels = model.glyph_labels(tokens, text_context)
        embedded = model.embed(tokens, pen, start, label=labels)
        head_dim = model.cfg.n_embd // model.cfg.n_head
        positions = torch.arange(length, dtype=torch.long, device=tokens.device)
        if model.cfg.pen_rotary:
            rotary = self.pengpt.pen_rotary_tables(positions, pen, head_dim)
        else:
            rotary = (model.rotary_cos[positions], model.rotary_sin[positions])
        context, context_mask = model.encode_context(text_context)
        context_kv = model.context_kv(context)
        cross_key, cross_value = context_kv[self.cross_index]
        causal = torch.ones(
            (batch, 1, length, length), dtype=torch.bool, device=tokens.device
        ).tril()
        caches = []
        for layer in model.blocks:
            cache = torch.zeros(
                (2, batch, layer.attn.n_kv_head, length, head_dim),
                dtype=embedded.dtype,
                device=tokens.device,
            )
            caches.append((cache, positions))
        logits = model.logits(
            embedded,
            context_kv,
            context_mask,
            rotary,
            causal,
            caches,
            idx=safe,
            last=True,
        )
        return (
            logits[:, -1, :],
            context_mask,
            cross_key,
            cross_value,
            labels[:, -1:],
            pen[:, -1:, :],
            start[:, -1:, :],
            *[cache for cache, _ in caches],
        )


class FontGptCacheDecode(nn.Module):
    """Consume one generated token, append one KV slot, and return next-token logits."""

    def __init__(self, model: nn.Module, pengpt_module, cross_index: int, down_token: int):
        super().__init__()
        self.model = model
        self.pengpt = pengpt_module
        self.cross_index = cross_index
        self.down_token = int(down_token)

    def forward(
        self,
        token: torch.Tensor,
        position: torch.Tensor,
        pen_xy: torch.Tensor,
        start_xy: torch.Tensor,
        target_label: torch.Tensor,
        context_mask: torch.Tensor,
        cross_key: torch.Tensor,
        cross_value: torch.Tensor,
        self_mask: torch.Tensor,
        *past_caches: torch.Tensor,
    ):
        import torch.nn.functional as functional

        model = self.model
        next_pen = model.walk_pen(pen_xy, token)
        if model.cfg.pen_local:
            next_pen = torch.where(
                (token >= model.cfg.vocab_size - 2)[..., None],
                torch.zeros_like(next_pen),
                next_pen,
            )
        next_start = torch.where(
            (token == self.down_token)[..., None],
            next_pen,
            start_xy,
        )
        head_dim = model.cfg.n_embd // model.cfg.n_head
        rotary = self.pengpt.pen_rotary_tables(position, next_pen, head_dim)
        caches = []
        for past in past_caches:
            # The input cache contains every valid prior slot. Add exactly one writable slot.
            expanded = functional.pad(past, (0, 0, 0, 1))
            caches.append((expanded, position))
        context_kv = [None] * len(model.blocks)
        context_kv[self.cross_index] = (cross_key, cross_value)
        embedded = model.embed(token, next_pen, next_start, label=target_label)
        safe = model.unraster(token)
        logits = model.logits(
            embedded,
            context_kv,
            context_mask,
            rotary,
            self_mask,
            caches,
            idx=safe,
        )
        return (
            logits[:, -1, :],
            next_pen,
            next_start,
            *[cache for cache, _ in caches],
        )


def _onnx_initializers_by_name(graph):
    return {tensor.name: tensor for tensor in graph.graph.initializer}


def externalize_shared_model_weights(
    prefill_path: Path, decode_path: Path, weights_path: Path
) -> dict[str, Any]:
    """Store identical FP32 model tensors once, even when ONNX renames MatMul constants."""
    import hashlib
    import onnx

    prefill = onnx.load(str(prefill_path), load_external_data=False)
    onnx.external_data_helper.convert_model_to_external_data(
        prefill,
        all_tensors_to_one_file=True,
        location=weights_path.name,
        size_threshold=1024,
        convert_attribute=False,
    )
    onnx.save_model(prefill, str(prefill_path))

    # Resolve the reference tensors so their exact payload bytes can be matched.
    # This is stronger than comparing graph-local initializer names: the ONNX
    # legacy exporter often calls the very same Linear weight onnx::MatMul_N
    # in one graph and assigns another generated name in the second graph.
    shared_refs = onnx.load(str(prefill_path), load_external_data=False)
    shared_payload = onnx.load(str(prefill_path), load_external_data=True)
    payload_by_name = {tensor.name: tensor for tensor in shared_payload.graph.initializer}
    by_name = {}
    by_content = {}
    for reference in shared_refs.graph.initializer:
        payload = payload_by_name.get(reference.name)
        if not reference.external_data or payload is None or not payload.raw_data:
            continue
        key = (
            reference.data_type,
            tuple(reference.dims),
            hashlib.sha256(payload.raw_data).digest(),
        )
        by_name[reference.name] = reference
        by_content[key] = reference

    decode = onnx.load(str(decode_path), load_external_data=False)
    externalized = 0
    externalized_bytes = 0
    matched_by_content = 0
    remaining_large = []
    remaining_large_bytes = 0
    for tensor in decode.graph.initializer:
        source = by_name.get(tensor.name)
        if source is not None and tensor.raw_data:
            source_key = (
                source.data_type,
                tuple(source.dims),
                hashlib.sha256(
                    payload_by_name[source.name].raw_data
                ).digest(),
            )
            tensor_key = (
                tensor.data_type,
                tuple(tensor.dims),
                hashlib.sha256(tensor.raw_data).digest(),
            )
            if tensor_key != source_key:
                source = None
        else:
            source = None
        if source is None and tensor.raw_data:
            key = (tensor.data_type, tuple(tensor.dims), hashlib.sha256(tensor.raw_data).digest())
            source = by_content.get(key)
            if source is not None:
                matched_by_content += 1
        if source is not None:
            length = next(
                (int(entry.value) for entry in source.external_data if entry.key == "length"),
                0,
            )
            if length <= 0:
                raise RuntimeError(f"Shared initializer has no external-data length: {source.name}")
            # Preserve the decode graph's initializer name: graph nodes
            # reference that name even when the matching prefill initializer
            # was emitted under a different generated ONNX name.
            tensor.data_location = source.data_location
            del tensor.external_data[:]
            for entry in source.external_data:
                tensor.external_data.add().CopyFrom(entry)
            tensor.ClearField("raw_data")
            externalized += 1
            externalized_bytes += length
        elif len(tensor.raw_data) > 1024 * 1024:
            remaining_large.append((tensor.name, len(tensor.raw_data)))
            remaining_large_bytes += len(tensor.raw_data)

    # Some ONNX MatMul initializers are transposed/repacked by the legacy
    # exporter and cannot be byte-shared with prefill. Keep those tensors in the
    # decode graph, but require most of the 658 MB checkpoint to be external
    # and cap the remaining embedded payload to a bounded size.
    if externalized_bytes < 400_000_000:
        raise RuntimeError(
            "Cache prefill externalized too little of the checkpoint: "
            + json.dumps({
                "externalized_bytes": externalized_bytes,
                "remaining_inline_large_bytes": remaining_large_bytes,
                "remaining_large": remaining_large[:40],
            })
        )
    if remaining_large_bytes > 256 * 1024 * 1024:
        raise RuntimeError(
            "Cache decode graph still duplicates too many large parameter tensors: "
            + json.dumps({
                "externalized_bytes": externalized_bytes,
                "duplicate_bytes": remaining_large_bytes,
                "tensors": remaining_large[:40],
            })
        )
    onnx.save_model(decode, str(decode_path))
    return {
        "externalized_initializers": externalized,
        "matched_by_content_hash": matched_by_content,
        "externalized_bytes": externalized_bytes,
        "remaining_inline_large_initializers": remaining_large,
        "remaining_inline_large_bytes": remaining_large_bytes,
        "weights_file": weights_path.name,
        "weights_bytes": weights_path.stat().st_size,
        "prefill_graph_bytes": prefill_path.stat().st_size,
        "decode_graph_bytes": decode_path.stat().st_size,
    }

def export_and_verify_cache_pair(
    model: nn.Module,
    dataset,
    output_dir: Path,
    device: torch.device,
    tokens: torch.Tensor,
    context: torch.Tensor,
    baseline_logits: np.ndarray,
) -> dict[str, Any]:
    """Export KV-cache prefill/decode graphs and verify every incremental step against full-prefix PyTorch."""
    import onnx
    import onnxruntime as ort
    import pengpt as pg

    prefill_path = output_dir / "fontgpt_v2.6_fp32_prefill.onnx"
    decode_path = output_dir / "fontgpt_v2.6_fp32_decode.onnx"
    weights_path = output_dir / "fontgpt_v2.6_fp32.weights"
    prefill = FontGptCachePrefill(model, pg).eval()
    # Use no_grad rather than inference_mode: these cache tensors are passed
    # back through ONNX tracing, whose embedding operators must not receive
    # inference tensors as inputs.
    with torch.no_grad():
        prefill_outputs = prefill(tokens, context)
    prefill_logits = prefill_outputs[0].detach().cpu().numpy()
    prefill_parity = compare_logits(baseline_logits, prefill_logits)
    if prefill_parity["top1_agreement"] != 1.0 or prefill_parity["max_abs_error"] > 2e-3:
        raise RuntimeError("KV prefill does not match full-prefix logits: " + json.dumps(prefill_parity))

    cache_count = len(model.blocks)
    prefill_output_names = [
        "next_token_logits", "context_mask", "cross_key", "cross_value",
        "target_label", "pen_xy", "start_xy",
    ] + [f"cache_{i}" for i in range(cache_count)]
    prefill_dynamic_axes = {"tokens": {1: "prefix_tokens"}}
    for i in range(cache_count):
        prefill_dynamic_axes[f"cache_{i}"] = {3: "prefix_tokens"}
    torch.onnx.export(
        prefill,
        (tokens, context),
        str(prefill_path),
        export_params=True,
        opset_version=18,
        do_constant_folding=True,
        input_names=["tokens", "text_context"],
        output_names=prefill_output_names,
        dynamic_axes=prefill_dynamic_axes,
        training=torch.onnx.TrainingMode.EVAL,
        dynamo=False,
    )

    cross_index = prefill.cross_index
    decoder = FontGptCacheDecode(
        model, pg, cross_index, int(dataset.stroke_tok.DOWN)
    ).eval()
    token = torch.tensor([[int(dataset.stroke_tok.DOWN)]], dtype=torch.long, device=device)
    position = torch.tensor([tokens.shape[1]], dtype=torch.long, device=device)
    pen_xy = prefill_outputs[5]
    start_xy = prefill_outputs[6]
    target_label = prefill_outputs[4]
    context_mask = prefill_outputs[1]
    cross_key = prefill_outputs[2]
    cross_value = prefill_outputs[3]
    mask = torch.ones(
        (tokens.shape[0], 1, 1, tokens.shape[1] + 1),
        dtype=torch.bool,
        device=device,
    )
    cache_inputs = list(prefill_outputs[7:])
    with torch.no_grad():
        step_outputs = decoder(
            token, position, pen_xy, start_xy, target_label,
            context_mask, cross_key, cross_value, mask, *cache_inputs,
        )
        extended = torch.cat([tokens, token], dim=1)
        full_extended = NextTokenLogits(model)(extended, context)
    step_parity = compare_logits(
        full_extended.detach().cpu().numpy(),
        step_outputs[0].detach().cpu().numpy(),
    )
    if step_parity["top1_agreement"] != 1.0 or step_parity["max_abs_error"] > 3e-3:
        raise RuntimeError("KV decode step does not match full-prefix logits: " + json.dumps(step_parity))

    decode_input_names = [
        "token", "position", "pen_xy", "start_xy", "target_label",
        "context_mask", "cross_key", "cross_value", "self_mask",
    ] + [f"past_cache_{i}" for i in range(cache_count)]
    decode_output_names = [
        "next_token_logits", "pen_xy_out", "start_xy_out",
    ] + [f"cache_{i}" for i in range(cache_count)]
    decode_dynamic_axes = {
        "self_mask": {3: "cache_tokens"},
    }
    for i in range(cache_count):
        decode_dynamic_axes[f"past_cache_{i}"] = {3: "past_tokens"}
        decode_dynamic_axes[f"cache_{i}"] = {3: "cache_tokens"}
    torch.onnx.export(
        decoder,
        (
            token, position, pen_xy, start_xy, target_label,
            context_mask, cross_key, cross_value, mask, *cache_inputs,
        ),
        str(decode_path),
        export_params=True,
        opset_version=18,
        do_constant_folding=True,
        input_names=decode_input_names,
        output_names=decode_output_names,
        dynamic_axes=decode_dynamic_axes,
        training=torch.onnx.TrainingMode.EVAL,
        dynamo=False,
    )

    external_report = externalize_shared_model_weights(prefill_path, decode_path, weights_path)
    onnx.checker.check_model(str(prefill_path))
    onnx.checker.check_model(str(decode_path))

    session_options = ort.SessionOptions()
    session_options.graph_optimization_level = ort.GraphOptimizationLevel.ORT_DISABLE_ALL
    session_options.intra_op_num_threads = 4
    session_options.inter_op_num_threads = 1
    prefill_session = ort.InferenceSession(
        str(prefill_path), sess_options=session_options, providers=["CPUExecutionProvider"]
    )
    decode_session = ort.InferenceSession(
        str(decode_path), sess_options=session_options, providers=["CPUExecutionProvider"]
    )
    ort_prefill = prefill_session.run(
        prefill_output_names,
        {
            "tokens": tokens.cpu().numpy().astype(np.int64),
            "text_context": context.cpu().numpy().astype(np.int64),
        },
    )
    ort_prefill_parity = compare_logits(prefill_logits, ort_prefill[0])
    if ort_prefill_parity["top1_agreement"] != 1.0 or ort_prefill_parity["max_abs_error"] > 3e-3:
        raise RuntimeError("ONNX KV prefill parity failed: " + json.dumps(ort_prefill_parity))

    ort_token = token.cpu().numpy().astype(np.int64)
    ort_position = position.cpu().numpy().astype(np.int64)
    ort_pen, ort_start, ort_label = ort_prefill[5], ort_prefill[6], ort_prefill[4]
    ort_mask = mask.cpu().numpy()
    ort_context_mask, ort_cross_key, ort_cross_value = ort_prefill[1:4]
    ort_caches = ort_prefill[7:]
    ort_full_prefix = tokens.cpu().numpy().astype(np.int64)
    ort_step_metrics = []
    current_token = ort_token.copy()
    for step in range(8):
        ort_mask = np.ones((1, 1, 1, int(ort_position[0]) + 1), dtype=np.bool_)
        feed = {
            "token": current_token,
            "position": ort_position,
            "pen_xy": ort_pen,
            "start_xy": ort_start,
            "target_label": ort_label,
            "context_mask": ort_context_mask,
            "cross_key": ort_cross_key,
            "cross_value": ort_cross_value,
            "self_mask": ort_mask,
        }
        feed.update({f"past_cache_{i}": cache for i, cache in enumerate(ort_caches)})
        output = decode_session.run(
            decode_output_names,
            feed,
        )
        ort_pen, ort_start, ort_caches = output[1], output[2], output[3:]
        ort_full_prefix = np.concatenate([ort_full_prefix, current_token], axis=1)
        full_reference = NextTokenLogits(model)(
            torch.from_numpy(ort_full_prefix).to(device=device, dtype=torch.long),
            context,
        ).detach().cpu().numpy()
        metrics = compare_logits(full_reference, output[0])
        ort_step_metrics.append(metrics)
        if metrics["top1_agreement"] != 1.0 or metrics["max_abs_error"] > 4e-3:
            raise RuntimeError(
                f"ONNX KV decode parity failed at step {step}: " + json.dumps(metrics)
            )
        current_token = np.asarray([[int(output[0][0].argmax())]], dtype=np.int64)
        ort_position = ort_position + 1

    return {
        "prefill_torch_parity": prefill_parity,
        "decode_torch_parity": step_parity,
        "prefill_onnx_parity": ort_prefill_parity,
        "decode_onnx_steps": len(ort_step_metrics),
        "decode_onnx_min_top1_agreement": min(x["top1_agreement"] for x in ort_step_metrics),
        "decode_onnx_max_abs_error": max(x["max_abs_error"] for x in ort_step_metrics),
        # Keep the exact validated dataset prefix/context for the Android-package
        # runtime smoke test. Do not substitute a hand-written, possibly invalid
        # Pen-Hop token sequence in the downstream test harness.
        "smoke_test_input": {
            "tokens": tokens.detach().cpu().to(torch.int64).reshape(1, -1).tolist(),
            "text_context": context.detach().cpu().to(torch.int64).reshape(1, -1).tolist(),
        },
        "shared_weights": external_report,
        "provider": "CPUExecutionProvider",
    }


def export_runtime_source_contract(dataset, model, output_dir: Path, model_dir: Path):
    """Capture the exact official tokenizer and text encoder used by this checkpoint."""
    import inspect
    import importlib
    from strokes import quantize, to_points, to_strokes
    from fonts import UNIT
    import fonteval as FE

    tokenizer = dataset.stroke_tok
    tokenizer_type = type(tokenizer)
    tokenizer_module = importlib.import_module(tokenizer_type.__module__)
    dataset_type = type(dataset)
    text_tokenizer = dataset.told
    text_tokenizer_type = type(text_tokenizer)
    module_globals = {
        name: getattr(tokenizer_module, name)
        for name in ("DIRECTIONS", "HOP_X", "HOP_Y", "N_HOP_X", "N_HOP_Y")
        if hasattr(tokenizer_module, name)
    }
    module_globals = {
        name: (value.tolist() if isinstance(value, np.ndarray)
               else list(value) if isinstance(value, (tuple, list))
               else int(value))
        for name, value in module_globals.items()
    }

    def source_of(value):
        try:
            return inspect.getsource(value)
        except (OSError, TypeError):
            return None

    methods = {}
    for name, member in inspect.getmembers(tokenizer_type):
        if name.startswith("_"):
            continue
        if inspect.isfunction(member) or inspect.ismethod(member):
            code = source_of(member)
            if code:
                methods[name] = code

    related_functions = {}
    for name, member in inspect.getmembers(tokenizer_module, inspect.isfunction):
        lowered = name.lower()
        if any(part in lowered for part in (
            "encode", "decode", "hop", "point", "stroke", "glyph", "walk", "merge"
        )):
            code = source_of(member)
            if code:
                related_functions[name] = code

    encode_text = getattr(dataset_type, "encode_text", None)
    encode_text_source = source_of(encode_text) if encode_text is not None else None
    text_tokenizer_methods = {}
    for name, member in inspect.getmembers(text_tokenizer_type):
        if name.startswith("_"):
            continue
        if inspect.isfunction(member) or inspect.ismethod(member):
            code = source_of(member)
            if code:
                text_tokenizer_methods[name] = code

    constants = {}
    for name in dir(tokenizer):
        if name.isupper():
            value = getattr(tokenizer, name)
            if isinstance(value, (str, int, float, bool)):
                constants[name] = value

    text_vectors = {}
    for text in ("H o a g 5", "A b c d e", "0 1 2 3 4"):
        encoded = np.asarray(dataset.encode_text(text), dtype=np.int64)
        if encoded.ndim != 1 or encoded.size != 65:
            raise RuntimeError(
                f"Unexpected official text context for {text!r}: shape={encoded.shape}"
            )
        text_vectors[text] = encoded.tolist()

    # Exact deterministic Scribe tokenizer/decoder vectors for Kotlin parity.
    rect = np.asarray([[0.05, -0.60], [0.45, -0.60],
                       [0.45, 0.0], [0.05, 0.0], [0.05, -0.60]], dtype=float)
    donut_outer = np.asarray([[0.02, -0.62], [0.48, -0.62],
                              [0.48, 0.0], [0.02, 0.0], [0.02, -0.62]], dtype=float)
    donut_inner = np.asarray([[0.14, -0.48], [0.14, -0.14],
                              [0.36, -0.14], [0.36, -0.48], [0.14, -0.48]], dtype=float)
    codec_vectors = {}
    for name, paths, advance in (
        ("rectangle", [rect], 0.60),
        ("counter", [donut_outer, donut_inner], 0.60),
    ):
        quantized = [quantize(path, UNIT) * UNIT for path in paths]
        points = to_points([*quantized, np.asarray([[advance, 0.0]], dtype=float)])
        tokens = tokenizer.encode_word(points)
        decoded = tokenizer.decode_word(tokens, smooth=False)
        codec_vectors[name] = {
            "input_points": points.tolist(),
            "tokens": np.asarray(tokens, dtype=np.int64).tolist(),
            "decoded_points": np.asarray(decoded, dtype=float).tolist(),
            "decoded_smooth_points": np.asarray(tokenizer.decode_word(tokens, smooth=True), dtype=float).tolist(),
            "advance": advance,
        }

    fonteval_sources = {}
    for name in ("decode", "decode_iter", "tokens_of_glyph", "salvage", "no_plan"):
        member = getattr(FE, name, None)
        code = source_of(member) if member is not None else None
        if code:
            fonteval_sources[name] = code

    model_methods = {}
    for name in (
        "forward", "logits", "embed", "encode_context", "context_kv",
        "hop_state", "hop_mask", "hop_step", "pen_walk", "walk_pen",
        "grammar_state", "grammar_mask", "grammar_step", "start_of",
    ):
        member = getattr(type(model), name, None)
        code = source_of(member) if member is not None else None
        if code:
            model_methods[name] = code

    # Export the exact model/cache implementation used by the official decoder.
    # The first ONNX artifact only exposed full-prefix forward(); this contract
    # is used to build a cache-aware prefill/decode pair without guessing tensor
    # layouts, attention masks, rotary positions, or per-layer cache structure.
    model_cache_classes = {}
    for module_name, submodule in model.named_modules():
        cls = type(submodule)
        if cls.__module__ != tokenizer_module.__name__:
            continue
        class_name = cls.__name__
        if class_name not in model_cache_classes:
            model_cache_classes[class_name] = source_of(cls)

    model_cache_helpers = {}
    for name in (
        "cache_dims", "rotary_tables", "pen_rotary_tables",
        "Cascade", "repeat_kv", "apply_rotary_emb",
    ):
        member = getattr(tokenizer_module, name, None)
        code = source_of(member) if member is not None else None
        if code:
            model_cache_helpers[name] = code

    model_cache_execution = {
        "module": tokenizer_module.__name__,
        "model_class": type(model).__name__,
        "model_class_source": source_of(type(model)),
        "model_methods": model_methods,
        "submodule_classes": model_cache_classes,
        "helpers": model_cache_helpers,
        "layer_count": len(getattr(model, "blocks", [])),
        "parameter_count": sum(p.numel() for p in model.parameters()),
        "model_config": {
            key: (value.item() if hasattr(value, "item") else value)
            for key, value in vars(model.cfg).items()
            if isinstance(value, (str, int, float, bool)) or value is None
        },
    }

    model_state_shapes = {
        "pen_deltas_shape": list(model.pen_deltas.shape) if hasattr(model, "pen_deltas") else None,
        "pen_deltas": model.pen_deltas.detach().cpu().tolist() if hasattr(model, "pen_deltas") else None,
        "config_hop0": int(getattr(model.cfg, "hop0", 0)),
        "config_outline": bool(getattr(model.cfg, "outline", False)),
        "config_outline2": bool(getattr(model.cfg, "outline2", False)),
    }

    fonteval_module_source = (
        (model_dir / "code" / "fonteval.py").read_text(encoding="utf-8")
        if (model_dir / "code" / "fonteval.py").is_file() else None
    )
    jscore_module_source = (
        (model_dir / "code" / "jscore.py").read_text(encoding="utf-8")
        if (model_dir / "code" / "jscore.py").is_file() else None
    )

    contract = {
        "model": "FontGPT v2.6",
        "point_quantization_unit": float(__import__("fonts").UNIT),
        "source_revision": "a2017c3",
        "tokenizer_module": tokenizer_type.__module__,
        "tokenizer_class": tokenizer_type.__name__,
        "dataset_module": dataset_type.__module__,
        "dataset_class": dataset_type.__name__,
        "tokenizer_constants": constants,
        "tokenizer_class_source": source_of(tokenizer_type),
        "tokenizer_methods": methods,
        "related_tokenizer_functions": related_functions,
        "tokenizer_module_globals": module_globals,
        "dataset_class_source": source_of(dataset_type),
        "dataset_encode_text_source": encode_text_source,
        "text_tokenizer_class": text_tokenizer_type.__name__,
        "text_tokenizer_class_source": source_of(text_tokenizer_type),
        "text_tokenizer_methods": text_tokenizer_methods,
        "text_context_test_vectors": text_vectors,
        "codec_test_vectors": codec_vectors,
        "fonteval_sources": fonteval_sources,
        "fonteval_module_source": fonteval_module_source,
        "model_generation_methods": model_methods,
        "model_cache_execution": model_cache_execution,
        "model_generation_state": model_state_shapes,
        "jscore_module_source": jscore_module_source,
        "coordinate_pick": "argmax",
        "walk_dotstop": True,
        "model_block_size": int(model.cfg.block_size),
        "model_vocab_size": int(model.cfg.vocab_size),
        "tokenizer_module_globals": module_globals,
        "walk_merges": [list(map(int, merge)) for merge in tokenizer.merges],
        "tokenizer_runtime": {
            "grid": float(tokenizer.grid),
            "hop0": int(tokenizer.HOP0) if tokenizer.HOP0 is not None else None,
            "vocab_size": int(tokenizer.vocab_size),
            "block_size": int(dataset.encode_text("H o a g 5").size),
            "decoder": str(tokenizer.decoder),
            "raster": str(tokenizer.raster),
            "raster_shuffle": bool(tokenizer.raster_shuffle),
            "plan0": None if tokenizer.PLAN0 is None else int(tokenizer.PLAN0),
            "pen_hop": tokenizer.HOP0 is not None,
        },
        "generate_cli_source": (
            (model_dir / "generate.py").read_text(encoding="utf-8")
            if (model_dir / "generate.py").is_file() else None
        ),
    }
    destination = output_dir / "fontgpt_v2.6_runtime_source_contract.json"
    destination.write_text(
        json.dumps(contract, ensure_ascii=False, indent=2, default=json_safe),
        encoding="utf-8",
    )
    print(
        "FONTGPT_RUNTIME_SOURCE_CONTRACT "
        + json.dumps({
            "file": destination.name,
            "bytes": destination.stat().st_size,
            "tokenizer_module": contract["tokenizer_module"],
            "tokenizer_class": contract["tokenizer_class"],
            "dataset_class": contract["dataset_class"],
            "methods": sorted(methods),
            "related_functions": sorted(related_functions),
            "text_context_length": 65,
        }, ensure_ascii=False),
        flush=True,
    )
    print("FONTGPT_RUNTIME_SOURCE_CONTRACT_BEGIN", flush=True)
    print(json.dumps(contract, ensure_ascii=False, indent=2, default=json_safe), flush=True)
    print("FONTGPT_RUNTIME_SOURCE_CONTRACT_END", flush=True)
    return contract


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
    export_runtime_source_contract(dataset, model, args.output_dir, args.model_dir)
    model.eval()
    if int(model.cfg.vocab_size) <= 0 or int(model.cfg.block_size) <= 0:
        raise RuntimeError("Loaded checkpoint has invalid vocabulary or context-window dimensions")

    # Validate the monotonic-index rewrite before touching the full model graph.
    cummax_decomposition_report = verify_cummax_decomposition()
    wrapper = NextTokenLogits(model).eval()
    reference_tokens, reference_context = make_sample(
        model, dataset, device, args.sample_seq_len
    )
    with torch.inference_mode():
        reference_logits = wrapper(reference_tokens, reference_context).detach().cpu().numpy()

    original_cummax = install_onnx_compatible_cummax()
    original_rms_norm = install_onnx_compatible_rms_norm()
    cumprod_decomposition_report = verify_cumprod_decomposition()
    original_cumprod = install_onnx_compatible_cumprod()
    gqa_decomposition_report = verify_gqa_decomposition()
    original_sdpa = install_onnx_compatible_gqa()
    fp32_path = args.output_dir / "fontgpt_v2.6_fp32.onnx"
    try:
        with torch.inference_mode():
            decomposed_logits = wrapper(
                reference_tokens, reference_context
            ).detach().cpu().numpy()
        cummax_model_parity = compare_logits(reference_logits, decomposed_logits)
        if cummax_model_parity["max_abs_error"] != 0.0:
            raise RuntimeError(
                "Replacing cummax changed FontGPT logits: "
                + json.dumps(cummax_model_parity)
            )

        wrapper, tokens, context, torch_out = export_one(
            model, dataset, fp32_path, device, args.sample_seq_len
        )
        verification = verify_onnx(fp32_path, wrapper, dataset, tokens, context, torch_out)
        cache_pair_report = export_and_verify_cache_pair(
            model, dataset, args.output_dir, device, tokens, context, torch_out
        )
    finally:
        torch.cummax, torch.Tensor.cummax = original_cummax
        import torch.nn.functional as functional
        functional.rms_norm, torch.rms_norm = original_rms_norm
        torch.cumprod, torch.Tensor.cumprod = original_cumprod
        import torch.nn.functional as functional
        functional.scaled_dot_product_attention = original_sdpa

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

    import importlib
    tokenizer_module = importlib.import_module(type(dataset.stroke_tok).__module__)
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
        "app_runtime": {
            "schema_version": 1,
            "tokenizer": str(dataset.stroke_tok.__class__.__name__).lower().replace("tokenizer", ""),
            "grid": float(dataset.stroke_tok.grid),
            "hop0": int(dataset.stroke_tok.HOP0) if dataset.stroke_tok.HOP0 is not None else None,
            "hop_x": [int(value) for value in tokenizer_module.HOP_X],
            "hop_y": [int(value) for value in tokenizer_module.HOP_Y],
            "directions": tokenizer_module.DIRECTIONS.tolist(),
            "n_hop_x": int(tokenizer_module.N_HOP_X),
            "n_hop_y": int(tokenizer_module.N_HOP_Y),
            "pen_hop": dataset.stroke_tok.HOP0 is not None,
            "text_context_length": int(np.asarray(dataset.encode_text("H o a g 5")).size),
            "point_quantization_unit": float(__import__("fonts").UNIT),
            "text_max_bytes": 64,
            "text_end_token": 257,
            "maximum_new_tokens": 900,
            "maximum_prefix_tokens": int(model.cfg.block_size),
        },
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
            "cummax_decomposition": cummax_decomposition_report,
            "cummax_model_logit_parity": cummax_model_parity,
            "rms_norm": "expanded to standard ReduceMean/Mul/Add/Rsqrt ops",
            "cumprod_decomposition": cumprod_decomposition_report,
            "gqa_decomposition": gqa_decomposition_report,
            "kind": "full-context next-token logits",
            "opset": 18,
            "fp32_file": fp32_path.name,
            "int8_file": None if int8_path is None else int8_path.name,
            "fp32_verification": verification,
            "int8_verification": quant_metrics,
            "cache_aware_prefill_decode": cache_pair_report,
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
        "cummax_model_logit_parity": cummax_model_parity,
        "cumprod_decomposition": cumprod_decomposition_report,
        "gqa_decomposition": gqa_decomposition_report,
        "int8_verification": quant_metrics,
        "cache_aware_prefill_decode": cache_pair_report,
        "elapsed_seconds": round(time.time() - started, 3),
    }
    (args.output_dir / "conversion_report.json").write_text(
        json.dumps(report, ensure_ascii=False, indent=2), encoding="utf-8"
    )
    print(json.dumps(report, ensure_ascii=False, indent=2), flush=True)


if __name__ == "__main__":
    main()

#!/usr/bin/env python3
"""
Export the official NAVER GaRNet checkpoint to a fixed-shape ONNX model.

GaRNet source revision:
  https://github.com/naver/garnet/tree/c5a7adb684979ecaa25603dd1aa71a8283d5dadb
Weights:
  https://huggingface.co/naverpapago/garnet/resolve/43eb40d/saved_model.pth

Copyright 2022-present NAVER Corp. (model architecture and checkpoint).
SPDX-License-Identifier: Apache-2.0
"""

import argparse
import sys
from pathlib import Path

import numpy as np
import onnx
import onnxruntime as ort
import torch
from torch import nn


class InferenceModel(nn.Module):
    def __init__(self, model: nn.Module):
        super().__init__()
        self.model = model

    def forward(self, image_and_mask: torch.Tensor) -> torch.Tensor:
        # The fifth output is GaRNet's reconstructed RGB image.
        return self.model(image_and_mask)[4]


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--source-dir", required=True, type=Path)
    parser.add_argument("--checkpoint", required=True, type=Path)
    parser.add_argument("--output", required=True, type=Path)
    args = parser.parse_args()

    sys.path.insert(0, str(args.source_dir))
    from model import GaRNet

    checkpoint = torch.load(
        args.checkpoint,
        map_location="cpu",
        weights_only=False,
    )
    state_dict = checkpoint.get("model_state_dict", checkpoint)
    model = GaRNet(3)
    model.load_state_dict(state_dict, strict=True)
    model.eval()

    wrapped = InferenceModel(model).eval()
    dummy = torch.zeros((1, 4, 512, 512), dtype=torch.float32)

    args.output.parent.mkdir(parents=True, exist_ok=True)
    with torch.inference_mode():
        torch.onnx.export(
            wrapped,
            dummy,
            str(args.output),
            export_params=True,
            opset_version=17,
            do_constant_folding=True,
            input_names=["input"],
            output_names=["output"],
            dynamic_axes=None,
            dynamo=False,
        )

        onnx_model = onnx.load(str(args.output))
        onnx.checker.check_model(onnx_model, full_check=True)
        expected = wrapped(dummy).cpu().numpy()

    session = ort.InferenceSession(
        str(args.output),
        providers=["CPUExecutionProvider"],
    )
    actual = session.run(["output"], {"input": dummy.numpy()})[0]
    if actual.shape != (1, 3, 512, 512):
        raise RuntimeError(f"Unexpected GaRNet ONNX output shape: {actual.shape}")
    max_error = float(np.max(np.abs(expected - actual)))
    if not np.isfinite(max_error) or max_error > 1e-3:
        raise RuntimeError(f"GaRNet ONNX parity check failed: max error={max_error}")

    size = args.output.stat().st_size
    if size < 20_000_000:
        raise RuntimeError(f"GaRNet ONNX file is unexpectedly small: {size} bytes")
    print(f"GaRNet ONNX verified: {size} bytes; max absolute error={max_error:.8f}")


if __name__ == "__main__":
    main()

#!/usr/bin/env python3
"""Generates the PyTorch golden fixtures read by smile.deep.tensor.ParityFixtures.

Run by hand (never in CI) with torch and safetensors installed, then commit the output:

    python3 deep/tools/gen_parity.py

Each fixture file holds the inputs ("<case>.in.<i>") and the expected output ("<case>.out").
"""
import pathlib

import torch
from safetensors.torch import save_file

OUT = pathlib.Path(__file__).resolve().parent.parent / "src/test/resources/parity"


def ops():
    g = torch.Generator().manual_seed(42)
    tensors = {}
    for dtype, tag in ((torch.float64, "f64"), (torch.float32, "f32")):
        a = torch.randn(3, 4, generator=g, dtype=dtype)
        b = torch.randn(4, 5, generator=g, dtype=dtype)
        x = torch.randn(1, 2, 5, 5, generator=g, dtype=dtype)
        w = torch.randn(3, 2, 3, 3, generator=g, dtype=dtype)
        for name, inputs, out in (
            ("erf", (a,), torch.erf(a)),
            ("std", (a,), torch.std(a, dim=1)),
            ("matmul", (a, b), torch.matmul(a, b)),
            ("conv2d", (x, w), torch.nn.functional.conv2d(x, w)),
        ):
            for i, t in enumerate(inputs):
                tensors[f"{name}.{tag}.in.{i}"] = t.clone().contiguous()
            tensors[f"{name}.{tag}.out"] = out.contiguous()
    return tensors


if __name__ == "__main__":
    OUT.mkdir(parents=True, exist_ok=True)
    save_file(ops(), OUT / "ops.safetensors", metadata={"torch": torch.__version__})
    print(f"wrote {OUT / 'ops.safetensors'} with torch {torch.__version__}")

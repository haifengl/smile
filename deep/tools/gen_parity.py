#!/usr/bin/env python3
"""Generates the PyTorch golden fixtures read by smile.deep.tensor.ParityFixtures.

Run by hand (never in CI) with torch and safetensors installed, then commit the output:

    python3 deep/tools/gen_parity.py

Each tensor fixture file holds the inputs ("<case>.in.<i>") and the expected output ("<case>.out").
module_names.txt lists the parameter and buffer names of a reference model.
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


def module_names():
    """Parameter and buffer names, in PyTorch's order, of the model built by ModuleIntrospectionTest."""
    nn = torch.nn
    model = nn.Sequential(nn.Linear(3, 4), nn.Conv2d(3, 4, 3), nn.BatchNorm2d(4),
                          nn.LSTM(4, 5, num_layers=2, bidirectional=True, batch_first=True))
    lines = [f"parameter {name} {list(p.shape)}" for name, p in model.named_parameters()]
    lines += [f"buffer {name} {list(b.shape)}" for name, b in model.named_buffers()]
    return "".join(line + "\n" for line in lines)


if __name__ == "__main__":
    OUT.mkdir(parents=True, exist_ok=True)
    save_file(ops(), OUT / "ops.safetensors", metadata={"torch": torch.__version__})
    (OUT / "module_names.txt").write_text(module_names())
    print(f"wrote {OUT} with torch {torch.__version__}")

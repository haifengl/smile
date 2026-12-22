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


# Keep in step with OptimizerParityTest.
OPTIMIZERS = {
    "sgd": (torch.optim.SGD, {"lr": 0.05}),
    "sgd_momentum": (torch.optim.SGD, {"lr": 0.02, "momentum": 0.9, "dampening": 0.1, "weight_decay": 0.01}),
    "sgd_nesterov": (torch.optim.SGD, {"lr": 0.02, "momentum": 0.9, "nesterov": True}),
    "adam": (torch.optim.Adam, {"lr": 0.01}),
    "adam_amsgrad": (torch.optim.Adam, {"lr": 0.01, "weight_decay": 0.05, "amsgrad": True}),
    "adamw": (torch.optim.AdamW, {"lr": 0.01, "weight_decay": 0.1}),
    "adamw_amsgrad": (torch.optim.AdamW, {"lr": 0.01, "betas": (0.8, 0.9), "weight_decay": 0.1, "amsgrad": True}),
    "rmsprop": (torch.optim.RMSprop, {"lr": 0.005}),
    "rmsprop_centered": (torch.optim.RMSprop, {"lr": 0.005, "momentum": 0.9, "weight_decay": 0.01, "centered": True}),
}


def optimizers():
    """100 steps of least squares, y ~ x @ w + b, for each optimizer, and one with two parameter groups."""
    g = torch.Generator().manual_seed(7)
    x = torch.randn(16, 4, generator=g, dtype=torch.float64)
    y = torch.randn(16, 3, generator=g, dtype=torch.float64)
    w0 = torch.randn(4, 3, generator=g, dtype=torch.float64)
    b0 = torch.randn(3, generator=g, dtype=torch.float64)
    tensors = {"x": x, "y": y, "w0": w0, "b0": b0}
    cases = dict(OPTIMIZERS)
    cases["adamw_groups"] = (torch.optim.AdamW, {"lr": 0.01})
    for name, (factory, options) in cases.items():
        w, b = w0.clone().requires_grad_(), b0.clone().requires_grad_()
        if name == "adamw_groups":
            params = [{"params": [w], "weight_decay": 0.2}, {"params": [b], "lr": 0.002, "weight_decay": 0.0}]
        else:
            params = [w, b]
        optimizer = factory(params, foreach=False, **options)
        for _ in range(100):
            optimizer.zero_grad()
            ((x @ w + b - y) ** 2).mean().backward()
            optimizer.step()
        tensors[f"{name}.w"], tensors[f"{name}.b"] = w.detach().contiguous(), b.detach().contiguous()
    return tensors


if __name__ == "__main__":
    OUT.mkdir(parents=True, exist_ok=True)
    save_file(ops(), OUT / "ops.safetensors", metadata={"torch": torch.__version__})
    save_file(optimizers(), OUT / "optimizers.safetensors", metadata={"torch": torch.__version__})
    (OUT / "module_names.txt").write_text(module_names())
    print(f"wrote {OUT} with torch {torch.__version__}")

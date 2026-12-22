#!/usr/bin/env python3
"""Generates the PyTorch golden fixtures read by smile.deep.tensor.ParityFixtures.

Run by hand (never in CI) with torch and safetensors installed, then commit the output:

    python3 deep/tools/gen_parity.py

Each tensor fixture file holds the inputs ("<case>.in.<i>") and the expected output ("<case>.out").
module_names.txt lists the parameter and buffer names of a reference model.
"""
import math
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
    "adagrad": (torch.optim.Adagrad, {"lr": 0.1}),
    "adagrad_decay": (torch.optim.Adagrad, {"lr": 0.1, "lr_decay": 0.05, "weight_decay": 0.01,
                                            "initial_accumulator_value": 0.1}),
    "adadelta": (torch.optim.Adadelta, {}),
    "adadelta_decay": (torch.optim.Adadelta, {"lr": 0.5, "rho": 0.8, "weight_decay": 0.01}),
    "adamax": (torch.optim.Adamax, {"lr": 0.01}),
    "adamax_decay": (torch.optim.Adamax, {"lr": 0.01, "weight_decay": 0.05}),
    "nadam": (torch.optim.NAdam, {"lr": 0.01}),
    "nadam_decay": (torch.optim.NAdam, {"lr": 0.01, "weight_decay": 0.05, "momentum_decay": 0.01}),
    "nadam_decoupled": (torch.optim.NAdam, {"lr": 0.01, "weight_decay": 0.05, "decoupled_weight_decay": True}),
    "radam": (torch.optim.RAdam, {"lr": 0.01}),
    "radam_decay": (torch.optim.RAdam, {"lr": 0.01, "betas": (0.8, 0.9), "weight_decay": 0.05}),
    "radam_decoupled": (torch.optim.RAdam, {"lr": 0.01, "weight_decay": 0.05, "decoupled_weight_decay": True}),
}

# L-BFGS converges in a few steps, so it takes fewer of them, each of a few iterations.
LBFGS = {
    "lbfgs": {"lr": 0.5, "max_iter": 4, "history_size": 3},
    "lbfgs_wolfe": {"lr": 10.0, "max_iter": 4, "history_size": 3, "line_search_fn": "strong_wolfe"},
}


class Lion(torch.optim.Optimizer):
    """Reference for smile.deep.optim.Lion, after Algorithm 2 of Chen et al. (2023): PyTorch has none."""

    def __init__(self, params, lr=1e-4, betas=(0.9, 0.99), weight_decay=0.0, foreach=False):
        super().__init__(params, {"lr": lr, "betas": betas, "weight_decay": weight_decay})

    @torch.no_grad()
    def step(self):
        for group in self.param_groups:
            beta1, beta2 = group["betas"]
            for p in group["params"]:
                m = self.state[p].setdefault("m", torch.zeros_like(p))
                p.mul_(1 - group["lr"] * group["weight_decay"])
                p.sub_(group["lr"] * torch.sign(beta1 * m + (1 - beta1) * p.grad))
                m.copy_(beta2 * m + (1 - beta2) * p.grad)


OPTIMIZERS["lion"] = (Lion, {"lr": 0.01})
OPTIMIZERS["lion_decay"] = (Lion, {"lr": 0.01, "betas": (0.8, 0.9), "weight_decay": 0.1})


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
    for name, options in LBFGS.items():
        w, b = w0.clone().requires_grad_(), b0.clone().requires_grad_()
        optimizer = torch.optim.LBFGS([w, b], **options)

        def closure():
            optimizer.zero_grad()
            loss = ((x @ w + b - y) ** 2).mean()
            loss.backward()
            return loss

        for _ in range(3):
            optimizer.step(closure)
        tensors[f"{name}.w"], tensors[f"{name}.b"] = w.detach().contiguous(), b.detach().contiguous()
    # Rosenbrock's function makes the line search extrapolate and zoom, which least squares hardly does.
    p0 = torch.tensor([-1.2, 1.0], dtype=torch.float64)
    p = p0.clone().requires_grad_()
    optimizer = torch.optim.LBFGS([p], max_iter=5, history_size=4, line_search_fn="strong_wolfe")

    def rosenbrock():
        optimizer.zero_grad()
        loss = (1 - p[0]) ** 2 + 100 * (p[1] - p[0] ** 2) ** 2
        loss.backward()
        return loss

    for _ in range(4):
        optimizer.step(rosenbrock)
    tensors["rosenbrock0"], tensors["rosenbrock"] = p0, p.detach().contiguous()
    state = optimizer.state[p]
    print("rosenbrock", p.tolist(), "evaluations", state["func_evals"], "iterations", state["n_iter"])
    return tensors


# Keep in step with LRSchedulerTest. Each entry creates a scheduler for an optimizer of two groups.
L = torch.optim.lr_scheduler
SCHEDULERS = {
    "step": lambda o: L.StepLR(o, 4, 0.5),
    "multistep": lambda o: L.MultiStepLR(o, [3, 7, 20], 0.3),
    "exponential": lambda o: L.ExponentialLR(o, 0.9),
    "constant": lambda o: L.ConstantLR(o, 0.25, 6),
    "linear": lambda o: L.LinearLR(o, 0.1, 1.0, 8),
    "linear_down": lambda o: L.LinearLR(o, 1.0, 0.2, 8),
    "polynomial": lambda o: L.PolynomialLR(o, 12, 2.0),
    "lambda": lambda o: L.LambdaLR(o, lambda t: 1.0 / (1 + t)),
    "cosine": lambda o: L.CosineAnnealingLR(o, 7, 1e-4),
    "cosine_restarts": lambda o: L.CosineAnnealingWarmRestarts(o, 4, 2, 1e-4),
    "cosine_restarts_fixed": lambda o: L.CosineAnnealingWarmRestarts(o, 5, 1, 0.0),
    "one_cycle": lambda o: L.OneCycleLR(o, [0.5, 0.2], total_steps=30),
    # total_steps exceeds the steps taken: PyTorch's linear descent turns negative at step == total_steps
    "one_cycle_linear": lambda o: L.OneCycleLR(o, 0.3, total_steps=31, anneal_strategy="linear", three_phase=True,
                                               div_factor=10.0, final_div_factor=100.0, pct_start=0.25),
    "cyclic": lambda o: L.CyclicLR(o, 0.01, 0.1, step_size_up=4),
    "cyclic2": lambda o: L.CyclicLR(o, [0.01, 0.001], [0.1, 0.05], step_size_up=3, step_size_down=5,
                                    mode="triangular2"),
    "cyclic_exp": lambda o: L.CyclicLR(o, 0.01, 0.1, step_size_up=4, mode="exp_range", gamma=0.95),
    "sequential": lambda o: L.SequentialLR(o, [L.LinearLR(o, 0.2, 1.0, 5), L.CosineAnnealingLR(o, 10, 1e-4),
                                               L.ExponentialLR(o, 0.8)], [5, 15]),
    "sequential_restarts": lambda o: L.SequentialLR(o, [L.ConstantLR(o, 0.5, 3),
                                                        L.CosineAnnealingWarmRestarts(o, 4),
                                                        L.StepLR(o, 3, 0.5)], [4, 14]),
    "chained": lambda o: L.ChainedScheduler([L.LinearLR(o, 0.2, 1.0, 5), L.ExponentialLR(o, 0.9),
                                             L.StepLR(o, 7, 0.5)]),
    "chained_cosine": lambda o: L.ChainedScheduler([L.ConstantLR(o, 0.5, 6), L.CosineAnnealingLR(o, 7)]),
    "plateau": lambda o: L.ReduceLROnPlateau(o, factor=0.5, patience=2, cooldown=1, min_lr=[0.02, 0.001]),
    "plateau_max": lambda o: L.ReduceLROnPlateau(o, mode="max", factor=0.3, patience=1, threshold=0.05,
                                                 threshold_mode="abs"),
}
METRICS = [5.0, 4.0, 3.0, 3.0, 3.0, 3.0, 3.0, 2.9999, 2.0, 2.5, 2.5, 2.5, 2.5, 2.5, 2.5, 1.0, 1.0, 1.0, 1.0, 1.0,
           1.0, 1.0, 1.0, 6.0, 6.0, 6.0, 7.0, 7.0, 7.0, 7.0]


def schedulers():
    """The rate and momentum (or beta1) of both groups at creation and after each of 30 steps."""
    tensors = {}
    for name, factory in SCHEDULERS.items():
        for kind in ("sgd", "adam"):
            params = [{"params": [torch.zeros(1, requires_grad=True)], "lr": lr} for lr in (0.1, 0.02)]
            if kind == "sgd":
                optimizer = torch.optim.SGD(params, momentum=0.9)
            else:
                optimizer = torch.optim.Adam(params)
            scheduler = factory(optimizer)

            def row():
                momenta = [g["momentum"] if kind == "sgd" else g["betas"][0] for g in optimizer.param_groups]
                return [g["lr"] for g in optimizer.param_groups] + momenta

            rows = [row()]
            for metric in METRICS:
                optimizer.step()
                scheduler.step(metric) if name.startswith("plateau") else scheduler.step()
                rows.append(row())
            tensors[f"{name}.{kind}"] = torch.tensor(rows, dtype=torch.float64)
    return tensors


def gradients():
    """Gradient clipping, and an exponential moving average after a few updates."""
    g = torch.Generator().manual_seed(11)
    shapes = [(3, 4), (5,), (2, 2, 2)]
    grads = [torch.randn(s, generator=g, dtype=torch.float64) * 3 for s in shapes]
    tensors = {f"grad{i}": t for i, t in enumerate(grads)}
    cases = {"l2": (1.0, 2.0), "l1": (2.0, 1.0), "l3": (0.5, 3.0), "inf": (0.25, float("inf")), "loose": (1e3, 2.0)}
    for name, (max_norm, norm_type) in cases.items():
        params = [torch.zeros_like(t) for t in grads]
        for p, t in zip(params, grads):
            p.grad = t.clone()
        total = torch.nn.utils.clip_grad_norm_(params, max_norm, norm_type, foreach=False)
        tensors[f"{name}.total"] = total.reshape(1)
        for i, p in enumerate(params):
            tensors[f"{name}.{i}"] = p.grad
    # smile.deep.optim.ModelEma has no counterpart in PyTorch: decay warms up as decay * (1 - exp(-t / tau)).
    weights = [torch.randn(4, generator=g, dtype=torch.float64) for _ in range(6)]
    average = weights[0].clone()
    for t, w in enumerate(weights[1:], start=1):
        average.lerp_(w, 1 - 0.9 * (1 - math.exp(-t / 2.0)))
    tensors["ema.weights"] = torch.stack(weights)
    tensors["ema.average"] = average
    return tensors


if __name__ == "__main__":
    OUT.mkdir(parents=True, exist_ok=True)
    save_file(ops(), OUT / "ops.safetensors", metadata={"torch": torch.__version__})
    save_file(optimizers(), OUT / "optimizers.safetensors", metadata={"torch": torch.__version__})
    save_file(schedulers(), OUT / "schedulers.safetensors", metadata={"torch": torch.__version__})
    save_file(gradients(), OUT / "gradients.safetensors", metadata={"torch": torch.__version__})
    (OUT / "module_names.txt").write_text(module_names())
    print(f"wrote {OUT} with torch {torch.__version__}")

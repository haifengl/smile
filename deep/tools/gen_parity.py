#!/usr/bin/env python3
"""Generates the PyTorch golden fixtures read by smile.deep.tensor.ParityFixtures.

Run by hand (never in CI) with torch, safetensors and scikit-learn installed, then commit the output:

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


def typed_ops():
    """Forward values of the typed operators of smile.deep.tensor.Tensor; TensorOpsTest mirrors this."""
    g = torch.Generator().manual_seed(23)
    def u(shape, low, high):
        return torch.rand(shape, generator=g, dtype=torch.float64) * (high - low) + low
    x = u((3, 4), -1, 1)
    y = u((3, 4), -1, 1)
    p = u((3, 4), 0.5, 2)
    h = u((3, 4), 1.5, 3)
    m = u((4, 2), -1, 1)
    a = u((2, 3, 4), -1, 1)
    b = u((2, 4, 2), -1, 1)
    c = u((2, 3, 2), -1, 1)
    v = u((4,), -1, 1)
    w = u((4,), -1, 1)
    t = u((3, 2), -1, 1)
    tensors = {"in.x": x, "in.y": y, "in.p": p, "in.h": h, "in.m": m, "in.a": a, "in.b": b, "in.c": c, "in.v": v, "in.w": w, "in.t": t}
    outputs = {
        "sqrt": torch.sqrt(p),
        "log2": torch.log2(p),
        "log10": torch.log10(p),
        "square": torch.square(x),
        "erf": torch.erf(x),
        "erfc": torch.erfc(x),
        "expm1": torch.expm1(x),
        "sinh": torch.sinh(x),
        "cosh": torch.cosh(x),
        "asinh": torch.asinh(x),
        "atan": torch.atan(x),
        "reciprocal": torch.reciprocal(p),
        "log1p": torch.log1p(p),
        "acosh": torch.acosh(h),
        "atanh": torch.atanh(x*0.5),
        "floor": torch.floor(x*3),
        "ceil": torch.ceil(x*3),
        "round": torch.round(x*3),
        "trunc": torch.trunc(x*3),
        "sign": torch.sign(x*3),
        "isnan": torch.isnan(x/(x-x[0,0])).double(),
        "isinf": torch.isinf(x/(x-x[0,0])).double(),
        "isfinite": torch.isfinite(x/(x-x[0,0])).double(),
        "nanToNum": torch.nan_to_num(torch.log(x), 1.0, 2.0, 3.0),
        "atan2": torch.atan2(x,p),
        "lerp": torch.lerp(x,y,0.25),
        "lerpTensor": torch.lerp(x,y,p),
        "clampMin": torch.clamp_min(x,0.1),
        "clampMax": torch.clamp_max(x,0.1),
        "maximum": torch.maximum(x,y),
        "minimum": torch.minimum(x,y),
        "fmod": torch.fmod(x*5,p),
        "fmodScalar": torch.fmod(x*5,0.7),
        "remainder": torch.remainder(x*5,p),
        "remainderScalar": torch.remainder(x*5,0.7),
        "addcmul": torch.addcmul(x,y,p,value=0.5),
        "addcdiv": torch.addcdiv(x,y,p,value=0.5),
        "std": torch.std(x),
        "stdDim": torch.std(x,dim=1,keepdim=True),
        "var": torch.var(x),
        "varDim": torch.var(x,dim=0),
        "norm": torch.linalg.vector_norm(x,3),
        "normDim": torch.linalg.vector_norm(x,2,dim=1),
        "prod": torch.prod(x),
        "prodDim": torch.prod(x,1),
        "logsumexp": torch.logsumexp(x,1,True),
        "argmin": torch.argmin(x,1).double(),
        "cumprod": torch.cumprod(x,1),
        "median": torch.median(x),
        "medianDim": torch.median(x,1).values,
        "kthvalue": torch.kthvalue(x,2,1).values,
        "mode": torch.mode(torch.round(x),1).values,
        "bincount": torch.bincount(torch.tensor([0,2,2,5]),minlength=8).double(),
        "bincountWeights": torch.bincount(torch.tensor([0,2,2,5]),v,minlength=8),
        "unique": torch.unique(torch.round(x*2)),
        "sort": torch.sort(x,1,True).values,
        "argsort": torch.argsort(x,0).double(),
        "anyDim": torch.any(x>0.5,1).double(),
        "allDim": torch.all(x>-0.5,0,True).double(),
        "aminmax": torch.stack(torch.aminmax(x)),
        "nansum": torch.nansum(torch.log(x)),
        "nanmean": torch.nanmean(torch.log(x)),
        "indexSelect": torch.index_select(x,0,torch.tensor([2,0,2])),
        "maskedFill": torch.masked_fill(x,torch.tensor([[True,False,True,False],[False,True,False,True],[True,True,False,False]]),0.5),
        "maskedSelect": torch.masked_select(x,torch.tensor([[True,False,True,False],[False,True,False,True],[True,True,False,False]])),
        "maskedScatter": torch.masked_scatter(x,torch.tensor([[True,False,True,False],[False,True,False,True],[True,True,False,False]]),y),
        "take": torch.take(x,torch.tensor([2,0,2])),
        "repeat": x.repeat(2,1,2),
        "repeatInterleave": torch.repeat_interleave(x,2,1),
        "tile": torch.tile(x,(2,2)),
        "roll": torch.roll(x,1,1),
        "unfold": x.unfold(1,2,2),
        "diagonal": torch.diagonal(x,1,0,1),
        "diag": torch.diag(v,1),
        "movedim": torch.movedim(a,0,2),
        "swapaxes": torch.swapaxes(a,0,1),
        "unbind": torch.unbind(x,1)[2],
        "meshgrid": torch.meshgrid(v,t[:,0],indexing='xy')[1],
        "broadcastTo": torch.broadcast_to(v,(3,4)),
        "indexAdd": x.index_add(0,torch.tensor([2,0,2]),y),
        "indexCopy": x.index_copy(0,torch.tensor([2,0,1]),y),
        "scatter": x.scatter(0,torch.tensor([[1,0,2,1],[0,2,1,0]]),y[:2]),
        "scatterValue": x.scatter(0,torch.tensor([[1,0,2,1],[0,2,1,0]]),0.5),
        "scatterAdd": x.scatter_add(0,torch.tensor([[1,0,2,1],[0,2,1,0]]),y[:2]),
        "nonzero": torch.nonzero(x>0).double(),
        "searchsorted": torch.searchsorted(torch.sort(x.flatten()).values, torch.tensor([-0.5,0.0,0.5],dtype=torch.float64), right=True).double(),
        "bucketize": torch.bucketize(x, torch.tensor([-0.5,0.0,0.5],dtype=torch.float64)).double(),
        "histc": torch.histc(x,4,-1,1),
        "mm": torch.mm(x,m),
        "bmm": torch.bmm(a,b),
        "baddbmm": torch.baddbmm(c,a,b,beta=0.5,alpha=2),
        "addmm": torch.addmm(t,x,m,beta=0.5,alpha=2),
        "mv": torch.mv(x,v),
        "dot": torch.dot(v,w),
        "einsum": torch.einsum('bij,bjk->bik',a,b),
        "tensordot": torch.tensordot(a,b,([2],[1])),
        "kron": torch.kron(x,m),
        "cross": torch.linalg.cross(a[:,:,:3],a[:,:,1:4],dim=2),
        "cdist": torch.cdist(x,y,2),
        "trace": torch.trace(x),
    }
    tensors.update({f"out.{k}": v.contiguous().clone().reshape(v.shape) for k, v in outputs.items()})
    return tensors

def functional_ops():
    """Forward values of smile.deep.Functional, Linalg and Fft; FunctionalTest mirrors this."""
    g = torch.Generator().manual_seed(29)
    def u(shape, low, high):
        return torch.rand(shape, generator=g, dtype=torch.float64) * (high - low) + low
    sig = u((2, 3, 6), -1, 1)
    img = u((2, 3, 4, 6), -1, 1)
    vol = u((1, 2, 4, 4, 4), -1, 1)
    w1 = u((4, 3, 3), -1, 1)
    w2 = u((4, 3, 3, 3), -1, 1)
    w3 = u((2, 2, 3, 3, 3), -1, 1)
    tw1 = u((3, 2, 3), -1, 1)
    tw2 = u((3, 2, 3, 3), -1, 1)
    tw3 = u((2, 2, 3, 3, 3), -1, 1)
    bias = u((4,), -1, 1)
    m = u((4, 3), -1, 1)
    n = u((3, 4), -1, 1)
    sq = u((3, 3), -1, 1)
    v = u((3,), -1, 1)
    x = u((4, 5), -1, 1)
    y = u((4, 5), -1, 1)
    p = u((4, 5), 0.1, 0.9)
    q = u((4, 5), 0.1, 0.9)
    emb = u((5, 3), -1, 1)
    grid = u((2, 3, 3, 2), -0.9, 0.9)
    theta = u((2, 2, 3), -1, 1)
    c1 = u((3,), -1, 1)
    c2 = u((3,), 0.5, 1.5)
    tensors = {"in.sig": sig, "in.img": img, "in.vol": vol, "in.w1": w1, "in.w2": w2, "in.w3": w3, "in.tw1": tw1, "in.tw2": tw2, "in.tw3": tw3, "in.bias": bias, "in.m": m, "in.n": n, "in.sq": sq, "in.v": v, "in.x": x, "in.y": y, "in.p": p, "in.q": q, "in.emb": emb, "in.grid": grid, "in.theta": theta, "in.c1": c1, "in.c2": c2}
    outputs = {
        "interpolate_NEAREST_sig": torch.nn.functional.interpolate(sig, size=(9,), mode="nearest"),
        "interpolate_NEAREST_img": torch.nn.functional.interpolate(img, size=(7, 9), mode="nearest"),
        "interpolate_NEAREST_vol": torch.nn.functional.interpolate(vol, size=(5, 6, 7), mode="nearest"),
        "interpolate_NEAREST_EXACT_img": torch.nn.functional.interpolate(img, size=(7, 9), mode="nearest-exact"),
        "interpolate_AREA_sig": torch.nn.functional.interpolate(sig, size=(3,), mode="area"),
        "interpolate_AREA_img": torch.nn.functional.interpolate(img, size=(2, 3), mode="area"),
        "interpolate_AREA_vol": torch.nn.functional.interpolate(vol, size=(2, 2, 2), mode="area"),
        "interpolate_LINEAR_False": torch.nn.functional.interpolate(sig, size=(9,), mode="linear", align_corners=False),
        "interpolate_LINEAR_True": torch.nn.functional.interpolate(sig, size=(9,), mode="linear", align_corners=True),
        "interpolate_BILINEAR_False": torch.nn.functional.interpolate(img, size=(7, 9), mode="bilinear", align_corners=False),
        "interpolate_BILINEAR_True": torch.nn.functional.interpolate(img, size=(7, 9), mode="bilinear", align_corners=True),
        "interpolate_BICUBIC_False": torch.nn.functional.interpolate(img, size=(7, 9), mode="bicubic", align_corners=False),
        "interpolate_BICUBIC_True": torch.nn.functional.interpolate(img, size=(7, 9), mode="bicubic", align_corners=True),
        "interpolate_TRILINEAR_False": torch.nn.functional.interpolate(vol, size=(5, 6, 7), mode="trilinear", align_corners=False),
        "interpolate_TRILINEAR_True": torch.nn.functional.interpolate(vol, size=(5, 6, 7), mode="trilinear", align_corners=True),
        "interpolate_scale_bilinear": torch.nn.functional.interpolate(img, scale_factor=(1.7,2.3), mode="bilinear", align_corners=False),
        "interpolate_scale_nearest": torch.nn.functional.interpolate(img, scale_factor=(2.0,2.0), mode="nearest"),
        "interpolate_scale_linear": torch.nn.functional.interpolate(sig, scale_factor=1.5, mode="linear", align_corners=False),
        "pad_constant": torch.nn.functional.pad(img,(1,2,1,0),mode="constant", value=0.5),
        "pad_reflect": torch.nn.functional.pad(img,(1,2,1,0),mode="reflect"),
        "pad_replicate": torch.nn.functional.pad(img,(1,2,1,0),mode="replicate"),
        "pad_circular": torch.nn.functional.pad(img,(1,2,1,0),mode="circular"),
        "oneHot": torch.nn.functional.one_hot(torch.tensor([0,2,1]),4).double(),
        "normalize": torch.nn.functional.normalize(x,2.0,1),
        "cosineSimilarity": torch.nn.functional.cosine_similarity(x,y,1),
        "pairwiseDistance": torch.nn.functional.pairwise_distance(x,y),
        "linear": torch.nn.functional.linear(m,n.new_tensor([[1.0,2,3],[0,1,0]])),
        "bilinear": torch.nn.functional.bilinear(x[:,:3],y[:,:2],torch.arange(12,dtype=torch.float64).reshape(2,3,2)/10),
        "conv1d": torch.nn.functional.conv1d(sig,w1,bias,stride=2,padding=1),
        "conv2d": torch.nn.functional.conv2d(img,w2,bias,stride=2,padding=1,dilation=1),
        "conv3d": torch.nn.functional.conv3d(vol,w3,padding=1),
        "convTranspose1d": torch.nn.functional.conv_transpose1d(sig,tw1,stride=2,padding=1,output_padding=1),
        "convTranspose2d": torch.nn.functional.conv_transpose2d(img,tw2,stride=2,padding=1,output_padding=1),
        "convTranspose3d": torch.nn.functional.conv_transpose3d(vol,tw3,stride=2,padding=1),
        "maxPool1d": torch.nn.functional.max_pool1d(sig,2),
        "avgPool1d": torch.nn.functional.avg_pool1d(sig,2,stride=1,padding=1,count_include_pad=False),
        "adaptiveAvgPool1d": torch.nn.functional.adaptive_avg_pool1d(sig,(2,)),
        "adaptiveMaxPool1d": torch.nn.functional.adaptive_max_pool1d(sig,(2,)),
        "maxPool2d": torch.nn.functional.max_pool2d(img,2),
        "avgPool2d": torch.nn.functional.avg_pool2d(img,2,stride=1,padding=1,count_include_pad=False),
        "adaptiveAvgPool2d": torch.nn.functional.adaptive_avg_pool2d(img,(2, 2,)),
        "adaptiveMaxPool2d": torch.nn.functional.adaptive_max_pool2d(img,(2, 2,)),
        "maxPool3d": torch.nn.functional.max_pool3d(vol,2),
        "avgPool3d": torch.nn.functional.avg_pool3d(vol,2,stride=1,padding=1,count_include_pad=False),
        "adaptiveAvgPool3d": torch.nn.functional.adaptive_avg_pool3d(vol,(2, 2, 2,)),
        "adaptiveMaxPool3d": torch.nn.functional.adaptive_max_pool3d(vol,(2, 2, 2,)),
        "gridSample_bilinear": torch.nn.functional.grid_sample(img,grid,mode="bilinear",padding_mode="reflection",align_corners=False),
        "gridSample_nearest": torch.nn.functional.grid_sample(img,grid,mode="nearest",padding_mode="reflection",align_corners=False),
        "gridSample_bicubic": torch.nn.functional.grid_sample(img,grid,mode="bicubic",padding_mode="reflection",align_corners=False),
        "affineGrid": torch.nn.functional.affine_grid(theta,[2,3,3,4],align_corners=True),
        "unfold": torch.nn.functional.unfold(img,(2,2),stride=2),
        "fold": torch.nn.functional.fold(torch.nn.functional.unfold(img,(2,2)),(4,6),(2,2)),
        "pixelShuffle": torch.nn.functional.pixel_shuffle(vol.reshape(1,4,4,8),2),
        "pixelUnshuffle": torch.nn.functional.pixel_unshuffle(img,2),
        "batchNorm": torch.nn.functional.batch_norm(img,None,None,c1,c2,True,0.1,1e-5),
        "batchNormEval": torch.nn.functional.batch_norm(img,torch.tensor([0.1,0.2,0.3],dtype=torch.float64),torch.tensor([1.0,2,3],dtype=torch.float64),c1,c2,False,0.1,1e-5),
        "instanceNorm": torch.nn.functional.instance_norm(img),
        "layerNorm": torch.nn.functional.layer_norm(img,[4,6]),
        "groupNorm": torch.nn.functional.group_norm(img,3,v,c2),
        "embeddingBag": torch.nn.functional.embedding_bag(torch.tensor([1,2,4,0,3]),emb,torch.tensor([0,3]),mode="mean"),
        "crossEntropy_mean": torch.nn.functional.cross_entropy(x,torch.tensor([0,2,4,1]),label_smoothing=0.1,reduction="mean"),
        "gaussianNll_mean": torch.nn.functional.gaussian_nll_loss(x,y,p,reduction="mean"),
        "multilabelSoftMargin_mean": torch.nn.functional.multilabel_soft_margin_loss(x,p,reduction="mean"),
        "crossEntropy_sum": torch.nn.functional.cross_entropy(x,torch.tensor([0,2,4,1]),label_smoothing=0.1,reduction="sum"),
        "gaussianNll_sum": torch.nn.functional.gaussian_nll_loss(x,y,p,reduction="sum"),
        "multilabelSoftMargin_sum": torch.nn.functional.multilabel_soft_margin_loss(x,p,reduction="sum"),
        "crossEntropy_none": torch.nn.functional.cross_entropy(x,torch.tensor([0,2,4,1]),label_smoothing=0.1,reduction="none"),
        "gaussianNll_none": torch.nn.functional.gaussian_nll_loss(x,y,p,reduction="none"),
        "multilabelSoftMargin_none": torch.nn.functional.multilabel_soft_margin_loss(x,p,reduction="none"),
        "binaryCrossEntropy": torch.nn.functional.binary_cross_entropy(p,q),
        "bceWithLogits": torch.nn.functional.binary_cross_entropy_with_logits(x,q,pos_weight=torch.full((5,),2.0,dtype=torch.float64)),
        "mseLoss": torch.nn.functional.mse_loss(x,y),
        "l1Loss": torch.nn.functional.l1_loss(x,y),
        "softMarginLoss": torch.nn.functional.soft_margin_loss(x[0,:4],torch.tensor([1.0,-1.0,1.0,-1.0],dtype=torch.float64)),
        "smoothL1": torch.nn.functional.smooth_l1_loss(x,y,beta=0.5),
        "huber": torch.nn.functional.huber_loss(x,y,delta=0.5),
        "nll": torch.nn.functional.nll_loss(torch.log_softmax(x,1),torch.tensor([0,2,4,1])),
        "klDiv": torch.nn.functional.kl_div(torch.log_softmax(x,1),q,reduction="batchmean")*4/20,
        "hinge": torch.nn.functional.hinge_embedding_loss(x[0,:4],torch.tensor([1.0,-1.0,1.0,-1.0],dtype=torch.float64)),
        "marginRanking": torch.nn.functional.margin_ranking_loss(x[0,:4],x[1,:4],torch.tensor([1.0,-1.0,1.0,-1.0],dtype=torch.float64),margin=0.2),
        "tripletMargin": torch.nn.functional.triplet_margin_loss(x,y,p),
        "cosineEmbedding": torch.nn.functional.cosine_embedding_loss(x,y,torch.tensor([1.0,-1.0,1.0,-1.0],dtype=torch.float64)),
        "poissonNll": torch.nn.functional.poisson_nll_loss(x,q),
        "svdvals": torch.linalg.svdvals(m),
        "svd": m,
        "qr": m,
        "cholesky": torch.linalg.cholesky(sq@sq.T+torch.eye(3,dtype=torch.float64)),
        "eigh": torch.linalg.eigvalsh(sq@sq.T+torch.eye(3,dtype=torch.float64)),
        "eig": torch.linalg.eigvals(sq@sq.T+torch.eye(3,dtype=torch.float64)).real.sort().values,
        "inv": torch.linalg.inv(sq@sq.T+torch.eye(3,dtype=torch.float64)),
        "pinv": torch.linalg.pinv(m),
        "det": torch.linalg.det(sq@sq.T+torch.eye(3,dtype=torch.float64)),
        "slogdet": torch.linalg.slogdet(sq@sq.T+torch.eye(3,dtype=torch.float64)).logabsdet,
        "lstsq": torch.linalg.lstsq(m[:3],v.reshape(3,1)).solution,
        "solve": torch.linalg.solve(sq@sq.T+torch.eye(3,dtype=torch.float64),v),
        "matrixNorm": torch.linalg.matrix_norm(m),
        "matrixNorm2": torch.linalg.matrix_norm(m,2),
        "vectorNorm": torch.linalg.vector_norm(m,3,dim=1),
        "matrixPower": torch.linalg.matrix_power(sq,3),
        "matrixExp": torch.linalg.matrix_exp(sq),
        "luFactor": torch.linalg.lu_factor(sq@sq.T+torch.eye(3,dtype=torch.float64))[0],
        "rfft": torch.view_as_real(torch.fft.rfft(x)),
        "rfftPadded": torch.view_as_real(torch.fft.rfft(x,8,0)),
        "irfft": torch.fft.irfft(torch.fft.rfft(x),5),
        "fft": torch.view_as_real(torch.fft.fft(x)),
        "ifft": torch.view_as_real(torch.fft.ifft(x).resolve_conj()),
        "fft2": torch.view_as_real(torch.fft.fft2(x)),
        "ifft2": torch.view_as_real(torch.fft.ifft2(x).resolve_conj()),
        "fftn": torch.view_as_real(torch.fft.fftn(x)),
        "fftfreq": torch.fft.fftfreq(5,0.5,dtype=torch.float32).double(),
        "fftshift": torch.fft.fftshift(x),
    }
    tensors.update({f"out.{k}": v.contiguous().clone().reshape(v.shape) for k, v in outputs.items()})
    return tensors

def layers():
    """Outputs of torch.nn modules with their weights; LayerParityTest loads the weights into the Java layers."""
    nn = torch.nn
    torch.manual_seed(31)
    def x(*shape):
        return torch.rand(shape, dtype=torch.float64) * 2 - 1
    sig, img, vol = x(2, 3, 8), x(2, 3, 6, 6), x(2, 3, 4, 4, 4)
    seq, step, hx = x(5, 2, 3), x(2, 3), x(2, 4)
    out = {}
    def put(name, module, *inputs, train=False):
        module = module.double().train(train)
        for i, t in enumerate(inputs):
            out[f"{name}.in{i}"] = t.clone()
        for k, v in module.state_dict().items():
            out[f"{name}.state.{k}"] = v.clone().contiguous()
        y = module(*inputs)
        out[f"{name}.out"] = (y[0] if isinstance(y, tuple) else y).detach().contiguous().clone()
    put("maxPool1d", nn.MaxPool1d(2), sig)
    put("maxPool3d", nn.MaxPool3d(2, 2, 1), vol)
    put("avgPool1d", nn.AvgPool1d(3, 2, 1), sig)
    put("avgPool3d", nn.AvgPool3d(2), vol)
    put("adaptiveAvgPool1d", nn.AdaptiveAvgPool1d(3), sig)
    put("adaptiveAvgPool3d", nn.AdaptiveAvgPool3d(2), vol)
    put("adaptiveMaxPool1d", nn.AdaptiveMaxPool1d(3), sig)
    put("adaptiveMaxPool2d", nn.AdaptiveMaxPool2d((2, 2)), img)
    put("adaptiveMaxPool3d", nn.AdaptiveMaxPool3d(2), vol)
    put("zeroPad", nn.ZeroPad2d((1, 2, 0, 1)), img)
    put("constantPad", nn.ConstantPad2d((1, 2, 0, 1), 0.5), img)
    put("reflectionPad", nn.ReflectionPad2d((1, 2, 0, 1)), img)
    put("replicationPad", nn.ReplicationPad2d((1, 2, 0, 1)), img)
    put("circularPad", nn.CircularPad2d((1, 2, 0, 1)), img)
    put("upsample", nn.Upsample(scale_factor=2.0, mode="bilinear", align_corners=False), img)
    put("pixelShuffle", nn.PixelShuffle(2), x(1, 8, 3, 3))
    put("pixelUnshuffle", nn.PixelUnshuffle(2), img)
    put("unfold", nn.Unfold((2, 2), stride=2), img)
    put("fold", nn.Fold((4, 4), (2, 2), stride=2), x(2, 12, 4))
    put("identity", nn.Identity(), img)
    put("flatten", nn.Flatten(), img)
    put("unflatten", nn.Unflatten(2, (2, 4)), sig)
    put("localResponseNorm", nn.LocalResponseNorm(2, alpha=0.5), img)
    put("conv3d", nn.Conv3d(3, 4, 3, stride=2, padding=1), vol)
    put("convTranspose1d", nn.ConvTranspose1d(3, 2, 3, 2, 1, 1), sig)
    put("convTranspose2d", nn.ConvTranspose2d(3, 2, 3, 2, 1, 1), img)
    put("convTranspose3d", nn.ConvTranspose3d(3, 2, 2, 2), vol)
    bn = nn.BatchNorm3d(3).double()
    bn(x(2, 3, 4, 4, 4))
    put("batchNorm3d", bn, vol)
    put("batchNorm3dTrain", nn.BatchNorm3d(3), vol, train=True)
    out["batchNorm3dTrain.mean"] = nn.functional.avg_pool3d(vol, 4).flatten(1).mean(0) * 0.1
    put("instanceNorm", nn.InstanceNorm2d(3), img)
    put("instanceNormAffine", nn.InstanceNorm2d(3, affine=True, track_running_stats=True), img)
    put("prelu", nn.PReLU(3), img)
    put("bilinear", nn.Bilinear(3, 4, 2), step, hx)
    put("cosineSimilarity", nn.CosineSimilarity(1), step, x(2, 3))
    put("pairwiseDistance", nn.PairwiseDistance(), step, x(2, 3))
    put("embeddingBag", nn.EmbeddingBag(5, 3, mode="mean"), torch.tensor([[1, 2, 4], [0, 3, 3]]))
    put("rnn", nn.RNN(3, 4), seq)
    put("rnnStacked", nn.RNN(3, 4, 2, nonlinearity="relu", batch_first=True, bidirectional=True), seq)
    put("rnnCell", nn.RNNCell(3, 4), step, hx)
    put("gruCell", nn.GRUCell(3, 4), step, hx)
    cell = nn.LSTMCell(3, 4).double()
    put("lstmCell", cell, step)
    for name, module in [("softplus", nn.Softplus(2)), ("softsign", nn.Softsign()), ("threshold", nn.Threshold(0.1, -2)),
                         ("celu", nn.CELU(0.7)), ("selu", nn.SELU()), ("hardtanh", nn.Hardtanh(-0.5, 0.5)),
                         ("relu6", nn.ReLU6()), ("softmin", nn.Softmin(1)), ("rrelu", nn.RReLU())]:
        put(name, module, img * 8)
    return out


def packed():
    """Recurrent layers on packed sequences; PackedParityTest mirrors this."""
    nn = torch.nn
    torch.manual_seed(37)
    def x(*shape):
        return torch.rand(shape, dtype=torch.float64) * 2 - 1
    pack, pad = nn.utils.rnn.pack_padded_sequence, nn.utils.rnn.pad_packed_sequence
    seq, h0, c0 = x(5, 3, 3), x(4, 3, 4), x(4, 3, 4)
    lengths = torch.tensor([3, 5, 4])
    out = {"seq": seq, "h0": h0, "c0": c0, "lengths": lengths}
    for name, module in [("rnnTanh", nn.RNN(3, 4, 2, bidirectional=True)),
                         ("rnnRelu", nn.RNN(3, 4, 2, nonlinearity="relu", bidirectional=True)),
                         ("gru", nn.GRU(3, 4, 2, bidirectional=True)),
                         ("lstm", nn.LSTM(3, 4, 2, bidirectional=True))]:
        module = module.double()
        for k, v in module.state_dict().items():
            out[f"{name}.state.{k}"] = v.clone().contiguous()
        input = seq.clone().requires_grad_()
        y, states = module(pack(input, lengths, enforce_sorted=False), (h0, c0) if name == "lstm" else h0)
        states = states if name == "lstm" else (states,)
        out[f"{name}.data"] = y.data.detach().clone()
        out[f"{name}.padded"] = pad(y)[0].detach().clone()
        for key, state in zip(["hn", "cn"], states):
            out[f"{name}.{key}"] = state.detach().clone().contiguous()
        (y.data.sum() + states[0].sum()).backward()
        out[f"{name}.grad"] = input.grad.clone()
    return out


def amp():
    """The GradScaler sequence with forced overflows; AmpTest mirrors this."""
    g = torch.Generator().manual_seed(41)
    x = torch.rand((12, 8), generator=g) * 2 - 1
    x[2, 0] = float("inf")
    x[7, 3] = float("inf")
    w = (torch.rand(8, generator=g) * 2 - 1).requires_grad_()
    out = {"x": x, "w0": w.detach().clone()}
    optimizer = torch.optim.SGD([w], lr=0.05, momentum=0.9)
    scaler = torch.amp.GradScaler("cpu", init_scale=1024, growth_factor=2, backoff_factor=0.5, growth_interval=3)
    scales, weights = [], []
    for row in x:
        optimizer.zero_grad()
        scaler.scale((w * row).sum().pow(2)).backward()
        scaler.step(optimizer)
        scaler.update()
        scales.append(scaler.get_scale())
        weights.append(w.detach().clone())
    out["scales"] = torch.tensor(scales)
    out["weights"] = torch.stack(weights)
    return out


# Keep in step with AutogradTest.
def autograd():
    """Gradient penalties, which differentiate a gradient."""
    g = torch.Generator().manual_seed(3)
    x = torch.randn(5, 3, generator=g, dtype=torch.float64)
    w1 = torch.randn(3, 4, generator=g, dtype=torch.float64)
    w2 = torch.randn(4, 1, generator=g, dtype=torch.float64)
    tensors = {"in.x": x, "in.w1": w1, "in.w2": w2}
    for name, activation in (("tanh", torch.tanh), ("exp", torch.exp)):
        a, b, c = x.clone().requires_grad_(), w1.clone().requires_grad_(), w2.clone().requires_grad_()
        y = activation(a @ b) @ c
        dx, = torch.autograd.grad(y.sum(), a, create_graph=True)
        penalty = ((dx.norm(2, dim=1) - 1) ** 2).mean()
        penalty.backward()
        tensors[f"{name}.dx"] = dx.detach().contiguous()
        tensors[f"{name}.penalty"] = penalty.detach().reshape(1)
        for key, t in (("x", a), ("w1", b), ("w2", c)):
            tensors[f"{name}.grad.{key}"] = t.grad.contiguous()
    return tensors


# Keep in step with LossParityTest.
def losses():
    """Every loss with its options, at FP64."""
    f = torch.nn.functional
    g = torch.Generator().manual_seed(11)
    x = torch.randn(6, 4, generator=g, dtype=torch.float64)
    y = torch.randn(6, 4, generator=g, dtype=torch.float64)
    z = torch.randn(6, 4, generator=g, dtype=torch.float64)
    q = torch.rand(6, 4, generator=g, dtype=torch.float64)
    w = torch.rand(6, 4, generator=g, dtype=torch.float64) + 0.5
    cw = torch.tensor([0.5, 1.0, 2.0, 0.25], dtype=torch.float64)
    cls = torch.tensor([0, 3, 1, -100, 2, 3])
    lab = torch.tensor([0, 3, 1, 0, 2, 3])
    sign = torch.where(q > 0.5, 1.0, -1.0).double()
    logp = x.log_softmax(1)
    time = torch.randn(8, 3, 5, generator=g, dtype=torch.float64).log_softmax(2)
    targets = torch.tensor([[1, 2, 3], [4, 4, 0], [2, 1, 0]])
    ilen = torch.tensor([8, 7, 2])
    tlen = torch.tensor([3, 2, 2])
    short = torch.tensor([8, 7, 1])  # too short for the third target: an infinite loss
    t = {"in.x": x, "in.y": y, "in.z": z, "in.q": q, "in.w": w, "in.cw": cw, "in.cls": cls, "in.lab": lab,
         "in.sign": sign, "in.logp": logp, "in.time": time.contiguous(), "in.targets": targets,
         "in.ilen": ilen, "in.tlen": tlen, "in.short": short}
    for r in ("none", "mean", "sum"):
        t[f"crossEntropy.{r}"] = f.cross_entropy(x, cls, weight=cw, label_smoothing=0.1, reduction=r)
        t[f"crossEntropy.soft.{r}"] = f.cross_entropy(x, q / q.sum(1, keepdim=True), weight=cw, reduction=r)
        t[f"nll.{r}"] = f.nll_loss(logp, cls, weight=cw, reduction=r)
        t[f"bceWithLogits.{r}"] = f.binary_cross_entropy_with_logits(x, q, weight=w, pos_weight=cw, reduction=r)
        t[f"bce.{r}"] = f.binary_cross_entropy(q, (y > 0).double(), weight=w, reduction=r)
        t[f"multiMargin.{r}"] = f.multi_margin_loss(x, lab, p=2, margin=0.5, weight=cw, reduction=r)
        t[f"ctc.{r}"] = f.ctc_loss(time, targets, ilen, tlen, blank=0, reduction=r)
        t[f"ctc.zeroInfinity.{r}"] = f.ctc_loss(time, targets, short, tlen, reduction=r, zero_infinity=True)
    t["crossEntropy.ignore"] = f.cross_entropy(x, lab, ignore_index=3)
    t["default.l1"] = f.l1_loss(x, y)
    t["default.mse"] = f.mse_loss(x, y)
    t["default.nll"] = f.nll_loss(logp, lab)
    t["default.crossEntropy"] = f.cross_entropy(x, lab)
    t["default.hingeEmbedding"] = f.hinge_embedding_loss(x, sign)
    t["default.bce"] = f.binary_cross_entropy(q, (y > 0).double())
    t["default.bceWithLogits"] = f.binary_cross_entropy_with_logits(x, q)
    t["default.smoothL1"] = f.smooth_l1_loss(x, y)
    t["default.huber"] = f.huber_loss(x, y, delta=0.7)
    # The mean over elements, as smile's kl() has always been.
    t["default.kl"] = f.kl_div(logp, q, reduction="mean")
    t["default.marginRanking"] = f.margin_ranking_loss(x, y, sign)
    t["default.tripletMargin"] = f.triplet_margin_loss(x, y, z)
    t["l1.sum"] = f.l1_loss(x, y, reduction="sum")
    t["mse.none"] = f.mse_loss(x, y, reduction="none")
    t["smoothL1.beta"] = f.smooth_l1_loss(x, y, beta=0.3, reduction="sum")
    t["huber.none"] = f.huber_loss(x, y, delta=0.3, reduction="none")
    t["kl.logTarget"] = f.kl_div(logp, y.log_softmax(1), reduction="sum", log_target=True)
    t["hingeEmbedding.margin"] = f.hinge_embedding_loss(x, sign, margin=2.0, reduction="sum")
    t["poissonNll"] = f.poisson_nll_loss(x, q, log_input=True, full=True, reduction="sum")
    t["softMargin"] = f.soft_margin_loss(x, sign, reduction="sum")
    t["multiLabelSoftMargin"] = f.multilabel_soft_margin_loss(x, (y > 0).double())
    t["gaussianNll"] = f.gaussian_nll_loss(x, y, q)
    t["cosineEmbedding"] = f.cosine_embedding_loss(x, y, sign[:, 0], margin=0.2)
    t["marginRanking"] = f.margin_ranking_loss(x, y, sign, margin=0.5, reduction="sum")
    t["tripletMargin"] = f.triplet_margin_loss(x, y, z, margin=2.0, p=1.0, reduction="sum")
    return {k: v.reshape(1) if v.dim() == 0 else v.contiguous() for k, v in t.items()}


# Keep in step with MetricParityTest.
def metrics():
    """Metric values from scikit-learn (1.10), an implementation independent of smile's."""
    import numpy as np
    from sklearn import metrics as m
    g = torch.Generator().manual_seed(5)
    logits = torch.randn(60, 4, generator=g, dtype=torch.float64)
    classes = torch.randint(0, 4, (60,), generator=g)
    probs = logits.softmax(1)
    # Rounded, so that several samples share a score.
    scores = (torch.rand(60, generator=g, dtype=torch.float64) * 20).round() / 20
    binary = (torch.rand(60, generator=g) < scores * 0.7 + 0.15).long()
    seg = torch.randn(3, 4, 5, 5, generator=g, dtype=torch.float64)
    seg[:, 2] -= 100  # class 2 is never predicted, nor in the target
    mask = torch.randint(0, 3, (3, 5, 5), generator=g)
    mask[mask == 2] = 3
    mask[0, 0, :] = 255  # ignored
    target = 1000 + torch.randn(50, generator=g, dtype=torch.float64)
    output = target + 0.5 * torch.randn(50, generator=g, dtype=torch.float64)
    t = {"in.logits": logits, "in.classes": classes, "in.probs": probs, "in.scores": scores, "in.binary": binary,
         "in.seg": seg.contiguous(), "in.mask": mask, "in.output": output, "in.target": target}

    def put(name, value):
        t[name] = torch.as_tensor(np.atleast_1d(np.asarray(value, dtype=np.float64)).copy())

    y, p = classes.numpy(), logits.argmax(1).numpy()
    put("confusion", m.confusion_matrix(y, p, labels=range(4)))
    put("accuracy", m.accuracy_score(y, p))
    put("top2", m.top_k_accuracy_score(y, logits.numpy(), k=2, labels=range(4)))
    put("auroc", m.roc_auc_score(binary.numpy(), scores.numpy()))
    put("ap", m.average_precision_score(binary.numpy(), scores.numpy()))
    precision, recall, thresholds = m.precision_recall_curve(binary.numpy(), scores.numpy())
    put("pr.precision", precision)
    put("pr.recall", recall)
    put("pr.thresholds", thresholds)
    onehot = torch.nn.functional.one_hot(classes, 4).numpy()
    put("auroc.classes", m.roc_auc_score(onehot, probs.numpy(), average=None))
    put("ap.classes", m.average_precision_score(onehot, probs.numpy(), average=None))
    keep = mask.numpy().ravel() < 4
    y, p = mask.numpy().ravel()[keep], seg.argmax(1).numpy().ravel()[keep]
    put("iou", m.jaccard_score(y, p, average="macro"))
    put("iou.classes", m.jaccard_score(y, p, labels=[0, 1, 3], average=None))
    put("dice", m.f1_score(y, p, average="macro"))
    put("dice.classes", m.f1_score(y, p, labels=[0, 1, 3], average=None))
    put("mse", m.mean_squared_error(target.numpy(), output.numpy()))
    put("mae", m.mean_absolute_error(target.numpy(), output.numpy()))
    put("r2", m.r2_score(target.numpy(), output.numpy()))
    ignored = classes.clone()
    ignored[::7] = -100
    put("perplexity", torch.nn.functional.cross_entropy(logits, ignored).exp().item())
    t["in.tokens"] = ignored
    return t


if __name__ == "__main__":
    OUT.mkdir(parents=True, exist_ok=True)
    save_file(ops(), OUT / "ops.safetensors", metadata={"torch": torch.__version__})
    save_file(optimizers(), OUT / "optimizers.safetensors", metadata={"torch": torch.__version__})
    save_file(schedulers(), OUT / "schedulers.safetensors", metadata={"torch": torch.__version__})
    save_file(gradients(), OUT / "gradients.safetensors", metadata={"torch": torch.__version__})
    save_file(typed_ops(), OUT / "typed_ops.safetensors", metadata={"torch": torch.__version__})
    save_file(functional_ops(), OUT / "functional_ops.safetensors", metadata={"torch": torch.__version__})
    save_file(layers(), OUT / "layers.safetensors", metadata={"torch": torch.__version__})
    save_file(packed(), OUT / "packed.safetensors", metadata={"torch": torch.__version__})
    save_file(amp(), OUT / "amp.safetensors", metadata={"torch": torch.__version__})
    (OUT / "module_names.txt").write_text(module_names())
    print(f"wrote {OUT} with torch {torch.__version__}")
    save_file(autograd(), OUT / "autograd.safetensors", metadata={"torch": torch.__version__})
    save_file(losses(), OUT / "losses.safetensors", metadata={"torch": torch.__version__})
    save_file(metrics(), OUT / "metrics.safetensors", metadata={"torch": torch.__version__})

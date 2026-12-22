#!/usr/bin/env python3
"""Converts torchvision's EfficientNet V2 (S, M, L) weights to safetensors.

One-off tool: smile.deep loads only safetensors (no pickle), but torchvision
publishes pickled .pth files. Run it once on a machine that can reach
download.pytorch.org, then copy the output to model/EfficientNet/.

    python3 -m venv /tmp/conv && /tmp/conv/bin/pip install torch torchvision safetensors
    /tmp/conv/bin/python -I bin/convert-efficientnet.py model/EfficientNet
"""
import os
import sys

import torchvision.models as models
from safetensors.torch import save_file

out = sys.argv[1] if len(sys.argv) > 1 else "model/EfficientNet"
os.makedirs(out, exist_ok=True)
for size in ("s", "m", "l"):
    model = getattr(models, f"efficientnet_v2_{size}")(weights="DEFAULT")
    state = {k: v.contiguous() for k, v in model.state_dict().items()}
    save_file(state, f"{out}/efficientnet_v2_{size}.safetensors",
              metadata={"format": "pt", "source": f"torchvision efficientnet_v2_{size} DEFAULT"})
    print(size, len(state), "tensors")

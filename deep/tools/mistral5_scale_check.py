#!/usr/bin/env python3
"""Checks that every routed-expert matrix of a Mistral 5 checkpoint converts to NVFP4 without loss.

The Marlin MoE kernel takes NVFP4 scales (E4M3), which hold 15 consecutive powers of two as normal numbers, so the
E8M0 exponents of one expert matrix must span at most 15 values. Usage: mistral5_scale_check.py CHECKPOINT_DIR
"""
import collections
import json
import re
import sys

from safetensors import safe_open

root = sys.argv[1]
weight_map = json.load(open(f"{root}/consolidated.safetensors.index.json"))["weight_map"]
names = sorted((n for n in weight_map if re.search(r"experts\.\d+\.w[12]\.weight_scale$", n)), key=weight_map.get)
spans = collections.Counter()
low, high, bad, handles = 255, 0, [], {}
for name in names:
    shard = weight_map[name]
    if shard not in handles:
        handles[shard] = safe_open(f"{root}/{shard}", framework="pt")
    scale = handles[shard].get_tensor(name)
    mn, mx = int(scale.min()), int(scale.max())
    spans[mx - mn + 1] += 1
    low, high = min(low, mn), max(high, mx)
    if mx - mn > 14 or mn == 0 or mx == 255:
        bad.append((name, mn - 127, mx - 127))
print(f"matrices: {len(names)}; exponent range over all: {low - 127}..{high - 127}")
print("distinct-exponent span per matrix (span: count):", dict(sorted(spans.items())))
print(f"not representable: {len(bad)}", bad[:10])

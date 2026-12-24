#!/usr/bin/env python3
# Copyright (c) 2010-2026 Haifeng Li. All rights reserved.
#
# SMILE YOLO is free software: you can redistribute it and/or modify it
# under the terms of the GNU Affero General Public License as published by
# the Free Software Foundation, either version 3 of the License, or (at your
# option) any later version.
#
# SMILE YOLO is distributed in the hope that it will be useful, but WITHOUT
# ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or
# FITNESS FOR A PARTICULAR PURPOSE. See the GNU Affero General Public License
# for more details.
#
# You should have received a copy of the GNU Affero General Public License
# along with SMILE YOLO. If not, see <https://www.gnu.org/licenses/>.
"""Converts YOLO26 .pt checkpoints to the .safetensors files that SMILE's LibTorch backend reads.

Needs the ultralytics and safetensors packages. Loading a .pt file runs code
stored in it, so convert only checkpoints that you trust.
"""
import argparse
import json
import os
import pathlib
import re
import sys

# Never let ultralytics install packages or download files.
os.environ["YOLO_AUTOINSTALL"] = "false"
os.environ["YOLO_OFFLINE"] = "true"

from safetensors.torch import save_file
from ultralytics import YOLO
from ultralytics.utils import ROOT, YAML

# Used when a checkpoint does not record its training image size.
DEFAULT_SIZE = {"classify": 224, "obb": 1024, "semantic": 1024, "depth": 768}
# Tasks whose heads SMILE runs without non-maximum suppression.
BOX_TASKS = ("detect", "segment", "pose", "obb")


def class_names(names):
    """Replaces the WordNet ids of the ImageNet classifiers with readable names."""
    if len(names) == 1000 and all(re.fullmatch(r"n\d{8}", str(v)) for v in names.values()):
        names = YAML.load(ROOT / "cfg/datasets/ImageNet.yaml")["names"]
    return {str(k): v for k, v in names.items()}


def convert(source, target, size):
    model = YOLO(str(source))
    net = model.model.float()
    head = net.model[len(net.model) - 1]
    task = model.task
    # The end2end flag can be off although the NMS-free (one-to-one) head is there.
    if task in BOX_TASKS and not hasattr(head, "one2one_cv2"):
        sys.exit(f"{source}: no end-to-end (NMS-free) head, which SMILE requires")
    if size is None:
        size = getattr(net, "args", {}).get("imgsz") or DEFAULT_SIZE.get(task, 640)
    height, width = size if isinstance(size, (list, tuple)) else (size, size)
    metadata = {
        "yolo.format_version": "1",
        "yolo.family": "yolo26",
        "yolo.task": task,
        "yolo.names": json.dumps(class_names(net.names)),
        "yolo.input_size": f"{height},{width}",
        "yolo.end2end": "true" if task in BOX_TASKS else "false",
    }
    if task == "pose":
        metadata["yolo.kpt_shape"] = ",".join(map(str, head.kpt_shape))
    state = {k: v.contiguous().clone() for k, v in net.state_dict().items()}
    save_file(state, str(target), metadata=metadata)
    print(f"{source.name} -> {target} ({task}, {height}x{width}, {len(state)} tensors)")


def main():
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("checkpoints", nargs="+", type=pathlib.Path, help=".pt files")
    parser.add_argument("-o", "--output-dir", type=pathlib.Path, help="default: next to each checkpoint")
    parser.add_argument("--imgsz", type=int, help="square input size, overriding the checkpoint's")
    args = parser.parse_args()
    for source in args.checkpoints:
        # ultralytics would try to download a missing file by name.
        if not source.is_file():
            sys.exit(f"{source}: no such file")
        folder = args.output_dir or source.parent
        folder.mkdir(parents=True, exist_ok=True)
        convert(source, folder / source.with_suffix(".safetensors").name, args.imgsz)


if __name__ == "__main__":
    main()

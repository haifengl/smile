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
"""Records the ultralytics outputs that the SMILE YOLO integration tests compare against.

Reads DIR/models/yolo26n*.pt and writes DIR/reference/. Set SMILE_YOLO_DIR to
DIR to run the tests. Needs the ultralytics package; loading a .pt file runs
code stored in it, so use only checkpoints that you trust.
"""
import argparse
import os
import pathlib
import sys

# Never let ultralytics install packages or download files.
os.environ["YOLO_AUTOINSTALL"] = "false"
os.environ["YOLO_OFFLINE"] = "true"

import cv2
import numpy as np
import ultralytics
from ultralytics import YOLO

MODELS = {"detect": "yolo26n", "segment": "yolo26n-seg", "classify": "yolo26n-cls", "pose": "yolo26n-pose",
          "obb": "yolo26n-obb", "semantic": "yolo26n-sem", "depth": "yolo26n-depth"}


def values(tensor):
    return " ".join(map(str, np.round(np.asarray(tensor, dtype=float), 4).ravel().tolist()))


def array(result):
    """The numpy array behind a dense result."""
    data = result.data if hasattr(result, "data") and not isinstance(result, np.ndarray) else result
    return np.squeeze(data.cpu().numpy() if hasattr(data, "cpu") else np.asarray(data))


def record(task, model, name, image, out):
    """Returns the text lines for one image and writes its masks or maps."""
    options = {"nms": False} if task in ("detect", "segment", "pose", "obb") else {}
    # rect=False: the same square letterbox that a static ONNX export gets.
    r = model.predict(image, device="cpu", verbose=False, rect=False, conf=0.25, retina_masks=True, **options)[0]
    lines = [f"{name} size {image.shape[1]} {image.shape[0]}"]
    if r.boxes is not None:
        lines += [f"{name} box {values(row)}" for row in r.boxes.data]
    if r.obb is not None:
        lines += [f"{name} obb {values(row)}" for row in r.obb.data]
    if r.probs is not None:
        lines += [f"{name} top {int(i)} {float(r.probs.data[i])}" for i in r.probs.top5]
    if r.keypoints is not None:
        lines += [f"{name} kpt {values(points)}" for points in r.keypoints.data]
    if r.masks is not None:
        for i, mask in enumerate(r.masks.data.cpu().numpy() > 0.5):
            cv2.imwrite(str(out / f"{task}-{name}-mask{i}.png"), mask.astype(np.uint8) * 255)
            lines.append(f"{name} area {int(mask.sum())}")
    if getattr(r, "semantic_mask", None) is not None:
        cv2.imwrite(str(out / f"{task}-{name}.png"), array(r.semantic_mask).astype(np.uint8))
    if getattr(r, "depth", None) is not None:
        depth = array(r.depth)
        depth.astype("<f4").tofile(out / f"{task}-{name}.f32")
        lines.append(f"{name} range {float(depth.min())} {float(depth.max())}")
    return lines


def main():
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("dir", type=pathlib.Path, help="directory with models/")
    parser.add_argument("--aerial-image", type=pathlib.Path, required=True,
                        help="aerial photo for the oriented box test (boats.jpg of the ultralytics assets)")
    args = parser.parse_args()
    models = {task: args.dir / "models" / f"{stem}.pt" for task, stem in MODELS.items()}
    # ultralytics would try to download a missing file by name.
    missing = [str(p) for p in [*models.values(), args.aerial_image] if not p.is_file()]
    if missing:
        sys.exit("no such file: " + ", ".join(missing))

    out = args.dir / "reference"
    out.mkdir(parents=True, exist_ok=True)
    assets = pathlib.Path(ultralytics.__file__).parent / "assets"
    images = {name: cv2.imread(str(assets / f"{name}.jpg")) for name in ("bus", "zidane")}
    images["boats"] = cv2.imread(str(args.aerial_image))
    # The tests read the decoded pixels, so that JPEG decoders cannot differ.
    for name, image in images.items():
        cv2.imwrite(str(out / f"{name}.png"), image)

    for task, path in models.items():
        model = YOLO(str(path))
        lines = []
        for name, image in images.items():
            if (name == "boats") == (task == "obb"):
                lines += record(task, model, name, image, out)
        (out / f"{task}.txt").write_text("\n".join(lines) + "\n")
        print(f"{task}: {len(lines)} lines")


if __name__ == "__main__":
    main()

# SMILE YOLO (`smile.vision.yolo`)

YOLO26 computer vision on top of [SMILE Deep](../deep/README.md).

## Installation

```kotlin
dependencies {
    implementation("com.github.haifengl:smile-yolo:7.5.0")
}
```

> **Note:** The `com.github.haifengl:smile:7.5.0` artifact on Maven Central is a
> mislabeled copy of this module (an artifactId bug in the 7.5.0 publish, fixed
> immediately after). It is deprecated and will not be continued; use
> `smile-yolo` instead.

## License

This module is licensed under the **GNU Affero General Public License version 3 or later**
([LICENSE](LICENSE)). Unlike the rest of SMILE, no commercial license is offered for it. If you let users interact over a network with a modified version,
section 13 of the AGPL requires you to offer them its source code.

The code is written in Java for SMILE and contains no Ultralytics source code. SMILE
neither bundles nor downloads model weights. Weights have their own terms: the official
pre-trained YOLO26 weights are offered by Ultralytics under AGPL-3.0 or their Enterprise
license.

## Usage

Seven tasks behind one API: detection, instance segmentation, classification, pose, oriented
boxes, semantic segmentation and depth. Give a local `.onnx` export (ONNX Runtime) or
`.safetensors` weights (LibTorch).

```java
try (var detector = YoloModels.detect(Path.of("yolo26n.onnx"))) {
    DetectionResult result = detector.predict(Path.of("street.jpg"));
    for (Detection d : result.detections()) {
        System.out.println(d.label() + " " + d.confidence() + " " + d.box());
    }
    BufferedImage annotated = YoloVisualizer.draw(ImageIO.read(new File("street.jpg")), result);
}
```

Options such as the confidence threshold, device and precision are in `YoloConfig`:

```java
var config = YoloConfig.builder()
        .confidenceThreshold(0.3f)
        .device(Device.CUDA())
        .build();
var segmenter = YoloModels.segment(Path.of("yolo26n-seg.safetensors"), config);
```

| Task | Factory | Result |
|------|---------|--------|
| Detection | `YoloModels.detect` | boxes |
| Instance segmentation | `YoloModels.segment` | boxes and masks (`toFullMask()` on demand) |
| Classification | `YoloModels.classify` | top classes and all probabilities |
| Pose | `YoloModels.pose` | boxes and keypoints |
| Oriented boxes | `YoloModels.obb` | rotated boxes |
| Semantic segmentation | `YoloModels.semantic` | class of every pixel |
| Depth | `YoloModels.depth` | depth of every pixel |

### Model files

- `.onnx`: the metadata keys `task`, `names`, `imgsz`, `end2end`, `args` and `kpt_shape` of the
  common exports are read. Without `task`, set it in `YoloConfig`.
- `.safetensors`: the tensor names of the checkpoint (`model.0.conv.weight`, ...) with the
  metadata keys `yolo.task`, `yolo.names` (JSON), `yolo.input_size` (`height,width`),
  `yolo.end2end` and, for pose, `yolo.kpt_shape`. The network is built from the weight shapes, so
  every model size loads. Only the non-maximum-suppression-free heads are run.

#### ONNX export flags

The `nms` flag of the Ultralytics ONNX export decides the output layout, and the flag is not
always mirrored in the `end2end` metadata:

| Export | `output0` | SMILE decoding |
|--------|-----------|----------------|
| `nms=False` (recommended) | `(1, 1000, 6)` final rows, NMS-free head | rows filtered by score |
| `nms=True` | `(1, 1000, 6)` final rows, NMS inside the graph | rows filtered by score |
| default (`nms` unset) | `(1, 84, 8400)` raw anchors | NMS runs in SMILE |

Rows and raw anchors can share a shape family, so SMILE reads `args.nms` and `end2end` together
and never guesses from the tensor shape. Prefer `nms=False` for bring-your-own exports: it keeps
`conf` and `iou` configurable at prediction time, which `nms=True` bakes into the graph. See the
[Ultralytics ONNX output guide](https://docs.ultralytics.com/integrations/onnx#output-format)
for the layouts of every task.

### Evaluation

`smile.vision.yolo.eval` computes average precision for boxes, masks, rotated boxes and keypoints,
classification accuracy, mean IoU and the depth errors.

## Tools

The Python scripts in [tools](tools) are AGPL-3.0 like the rest of this module and use the
`ultralytics` package, which you install yourself. They download nothing. Loading a `.pt`
file runs code stored in it, so use only checkpoints that you trust.

```shell
# .pt to .safetensors for the LibTorch backend
python tools/convert.py model/yolo/models/*.pt

# Expected outputs of the integration tests, from model/yolo/models/yolo26n*.pt
python tools/reference.py model/yolo --aerial-image boats.jpg
```

The integration tests read `model/yolo` under the SMILE root directory (git-ignored) and are
skipped without it. `model/yolo/models` needs the `.pt`, `.onnx` and `.safetensors` files of
the seven nano models and the `yolo26s` `.pt`, `.onnx` and `.safetensors` for detection;
`model/yolo/reference` is written by the script above.

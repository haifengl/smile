# Migration Guide

Changes to `smile.deep` and `smile.vision` that can break existing code or change its behavior.

## Optimizers

`Optimizer` is now an abstract class with one implementation per algorithm in `smile.deep.optim`.
Its factories take a `Layer` and return a builder. For a `Model`, pass `model.net()`.

| Before | After |
|--------|-------|
| `Optimizer.SGD(model, lr)` | `Optimizer.sgd(model.net(), lr).build()` |
| `Optimizer.Adam(model, lr)` | `Optimizer.adam(model.net(), lr).build()` |
| `Optimizer.AdamW(model, lr)` | `Optimizer.adamW(model.net(), lr).weightDecay(0).build()` |
| `Optimizer.RMSprop(model, lr)` | `Optimizer.rmsprop(model.net(), lr).build()` |
| `optimizer.reset()` | `optimizer.zeroGrad()` |

The long factory signatures are gone. Set the other hyper-parameters by name:

```java
var sgd = Optimizer.sgd(model.net(), 0.01)
        .option("momentum", 0.9)
        .option("nesterov", 1)
        .weightDecay(1e-4)
        .build();
```

`adamW` decays weights by 0.01 unless told otherwise, as PyTorch does. The old
`AdamW(model, lr)` did not decay them, hence `weightDecay(0)` in the table above.

## Training with Model

- `setLearningRateSchedule(TimeFunction)` is replaced by `setScheduler(LRScheduler)`. To keep a
  `TimeFunction`, use
  `model.setScheduler(LRScheduler.schedule(optimizer, rate))`. The scheduler must belong to the
  optimizer passed to `train`, and `ReduceLROnPlateau` is rejected; use `Trainer` for it.
- `train` now runs on `Trainer`:
  - Validation happens after each epoch only, no longer also every 1000 batches.
  - Log messages are formatted differently, and the validation loss is reported as well.
  - `System.gc()` is no longer called.
  - Checkpoints are named `<path>-<epoch>.safetensors` instead of `<path>-<epoch>.pt`.

## Saving and loading

- `load` and `save` choose the format by the file extension: `.safetensors`, or the deprecated
  `.pt` and `.pth`. Other extensions are rejected.
- Loading a missing or unreadable file throws an exception.
- Loading safetensors weights restores buffers too, and throws if names or shapes do not match.
- `EfficientNet` loads `.safetensors` weights by default. Convert torchvision weights with
  `bin/convert-efficientnet.py`.
- TorchScript modules are not supported.

## Data

- `DatasetImpl` is no longer public. Use `Dataset.of`.
- `Dataset.of` takes its shuffling seed from `MathEx` when the dataset is created, not when it is
  iterated. Call `MathEx.setSeed` first for a reproducible order.
- `Dataset.of` rejects data and targets of different lengths.
- `ImageDataset` reads files in sorted order and prepares batches ahead of use. An image that
  cannot be read now throws an exception; before, it was logged and the epoch ended early.

## Layers

Composite layers call their children through `apply`, which runs forward hooks. A custom layer
should call `child.apply(x)` rather than `child.forward(x)`, or hooks on the child do not fire.

## Metrics

`Model.eval` and the trainer report everything in `Metric.results()`, which is one value named
`name()` by default. Custom metrics need no change.

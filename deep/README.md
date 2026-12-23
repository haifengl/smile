# SMILE — Deep Learning

The `smile-deep` module provides idiomatic Java API for deep learning
on the JVM while still reaching CPU, CUDA, and MPS backends by wrapping
the PyTorch / LibTorch C++ runtime. It also provides tiktoken BPE tokenizer,
LLaMA-3 inference, EfficientNet-V2, an image classification pipeline, and
ONNX Runtime inference (`smile.onnx`) out of the box — plus ONNX GenAI
(`smile.onnx.genai`) for generative models.

## Related guides

| Guide | Covers |
|---|---|
| [MIGRATION.md](MIGRATION.md) | Upgrading code that trains or saves models: what changed in `smile.deep` |
| [LLM.md](LLM.md) | `smile.llm` — tokenizer, LLaMA-3, Qwen3.5, MiniMax-M3, DeepSeek-V4.1, inference engine, KV cache, quantization, tensor parallelism |
| [VISION.md](VISION.md) | `smile.vision` — transforms, `ImageDataset`, EfficientNet-V2, ImageNet labels |
| [ONNX.md](ONNX.md) | `smile.onnx` — ONNX Runtime sessions, tensors, execution providers |
| [ONNX_GENAI.md](ONNX_GENAI.md) | `smile.onnx.genai` — generate loop, chat model, multimodal |

---

## Table of Contents

1. [Prerequisites & Dependencies](#prerequisites--dependencies)
2. [Module Structure](#module-structure)
3. [Quick Start](#quick-start)
4. [Tensors](#tensors-smiledeeptensor)
5. [Layers](#layers-smiledeeplayer)
6. [Activation Functions](#activation-functions-smiledeepactivation)
7. [Loss Functions](#loss-functions-smiledeeploss)
8. [Optimizers and Schedules](#optimizers-and-schedules)
9. [Training](#training)
10. [Mixed Precision](#mixed-precision-smiledeepamp)
11. [Autograd](#autograd)
12. [Metrics](#metrics-smiledeepmetric)
13. [Data Loading](#data-loading-smiledeepdataset)
14. [Persistence](#persistence)
15. [Reproducibility](#reproducibility)
16. [CUDA](#cuda)
17. [A LeNet on MNIST](#a-lenet-on-mnist)

---

## Prerequisites & Dependencies

```kotlin
// build.gradle.kts (consumer module)
dependencies {
    implementation("com.github.haifengl:smile-deep:6.x.x")
}
```

Runtime requirements:

- Java 25 or newer.
- `smile_torch` built from the same source version, against LibTorch 2.16.0. A function missing
  from an older build fails with `UnsupportedOperationException`.
- The native `smile_torch` shared library and its LibTorch dependencies must be
  discoverable by the platform loader:
  - **Windows:** `PATH` (the FFM bindings load by bare name, so a stale copy in
    `System32` can win the DLL search order; `smile.onnx.NativeLibrary` preloads
    the intended copy by absolute path first).
  - **Linux:** `LD_LIBRARY_PATH`
  - **macOS:** do **not** rely on `DYLD_LIBRARY_PATH`. The FFM bindings call
    `dlopen` on a bare name via `SymbolLookup.libraryLookup`, which ignores
    `java.library.path` and `LD_LIBRARY_PATH`; and macOS System Integrity
    Protection (SIP) strips `DYLD_*` variables when the JVM is started through
    the `/usr/bin/java` stub, so dyld never sees them. Smile Studio and the
    launcher instead preload these natives by absolute path
    (`smile.onnx.NativeLibrary`, and the macOS block in the launcher/predef).
- For ONNX inference (`smile.onnx`), the ONNX Runtime shared library
  (`onnxruntime.dll` / `libonnxruntime.so` / `libonnxruntime.dylib`) is resolved
  by `smile.onnx.NativeLibrary` from, in order: the `onnxruntime.native.path`
  system property, the `ONNXRUNTIME_NATIVE_PATH` environment variable, then the
  OS library search path ([ORT releases](https://github.com/microsoft/onnxruntime/releases)).
- For ONNX GenAI (`smile.onnx.genai`), place `onnxruntime-genai` likewise and
  point `onnxruntime-genai.native.path` / `ONNXRUNTIME_GENAI_NATIVE_PATH` at it
  ([GenAI releases](https://github.com/microsoft/onnxruntime-genai/releases)).
- When launching outside Gradle or Smile Studio, enable FFM access explicitly:

```text
--enable-native-access=ALL-UNNAMED
```

SMILE's own Gradle test configuration also adds:

```text
--add-opens=java.base/java.nio=ALL-UNNAMED
```

If you run `smile-deep` from a custom launcher and hit native-access or buffer
interop errors, mirror that setting as well. In this repository, tests point
the native loader at `studio/src/universal/bin` and `studio/src/universal/libtorch`.

---

## Module Structure

```
smile.deep
├── tensor/        Tensor class, Index, Device, DeviceType, ScalarType, Layout
├── layer/         Layer interface and all built-in layer implementations
├── activation/    ActivationFunction and ~14 activation modules
├── metric/        Classification, ranking, segmentation and regression metrics
├── amp/           Autocast, GradScaler, AmpMode
├── Loss.java      Loss factories (MultiLoss for more than two tensors)
├── Functional.java  Stateless operators, with PyTorch's options
├── Autograd.java, AutogradFunction.java, Checkpoint.java
├── CudaStream.java, CudaEvent.java
├── Optimizer.java Optimizer SPI and builders (optim/: algorithms, optim/lr: schedules)
├── Model.java     Abstract base class for trainable models
├── train/         Trainer, TrainStep, callbacks, resumable checkpoints
├── Dataset.java   Dataset interface, factories for arrays, tensors and MNIST
├── SampleBatch.java
├── data/          DataLoader, StreamLoader, sources, samplers, collates, batches
└── CUDA.java      GPU info helpers

smile.torch
├── smile_torch_h.java  FFM downcalls for the C ABI
└── Native.java         Cleaner/error-handling helpers over raw FFM bindings

smile.llm
├── tokenizer/     Tokenizer interface + Tiktoken (BPE) implementation
├── transformer/   Shared primitives: Attention, FeedForward,
│                  PositionalEncoding, RotaryPositionalEncoding
├── llama/         LLaMA-3: Llama, LlamaModel, LlamaBlock,
│                  GroupedQueryAttention, LlamaModelArgs, Tokenizer
├── qwen/          Qwen3.5 hybrid text stack
├── minimax/       MiniMax-M3 / M3.1-Flash multimodal MoE stack
├── deepseek/      DeepSeek-V4.1 MoE stack with Engram memory
├── Message.java   Immutable dialog message (role + content)
├── Role.java      system / user / assistant / tool
├── ChatCompletion.java  Inference result record
├── FinishReason.java    stop / length / tool_calls

smile.vision
├── transform/     Transform interface, ImageClassification pipeline
├── layer/         Vision-specific blocks: MBConv, FusedMBConv,
│                  Conv2dNormActivation, SqueezeExcitation, StochasticDepth
├── EfficientNet.java   EfficientNet-V2 architecture + pretrained factory methods
├── VisionModel.java    Model subclass coupling a LayerBlock with a Transform
├── ImageDataset.java   Folder-per-class dataset with background prefetch
└── ImageNet.java       1000-class ImageNet label/folder arrays + utilities

smile.onnx
├── foreign/       Panama FFM bindings to the ONNX Runtime C API
├── InferenceSession.java  Load and run ONNX models
├── OrtValue.java          Tensor / sequence / map containers
├── SessionOptions.java    Threads, graph opts, execution providers
├── RunOptions.java        Per-run log tag, severity, cancellation
├── Environment.java       Shared OrtEnv / thread pools
└── ModelMetadata.java, NodeInfo.java, TensorInfo.java, …

smile.onnx.genai
├── foreign/       Panama FFM bindings to onnxruntime-genai
├── Model / Tokenizer / Generator / SimpleGenAI
└── GenAiChatModel.java    LanguageModel adapter for serve
```

The native side lives in `deep/src/main/cpp` and exposes a compact C ABI
(`smile_torch`) over LibTorch. This hourglass layer keeps the Java API on top
of FFM while isolating the higher-level code from LibTorch's C++ ABI.
ONNX Runtime is linked separately through `smile.onnx.foreign`.

---

## Quick Start

A complete training run. `ReferenceExampleTest` runs this code.

<!-- reference-example -->
```java
import smile.deep.layer.Layer;
import smile.deep.layer.SequentialBlock;
import smile.deep.metric.Accuracy;
import smile.deep.optim.lr.LRScheduler;
import smile.deep.tensor.Tensor;
import smile.deep.train.EarlyStopping;
import smile.deep.train.ModelCheckpoint;
import smile.deep.train.ProgressLogger;
import smile.deep.train.Trainer;
import smile.math.MathEx;

// Two classes: whether the sum of four features is positive.
MathEx.setSeed(1);
Torch.manualSeed(1);
float[][] x = new float[2000][4];
int[] y = new int[x.length];
for (int i = 0; i < x.length; i++) {
    double sum = 0;
    for (int j = 0; j < 4; j++) {
        x[i][j] = (float) MathEx.random(-1, 1);
        sum += x[i][j];
    }
    y[i] = sum > 0 ? 1 : 0;
}

var net = new SequentialBlock(Layer.relu(4, 32), Layer.linear(32, 2));
Path best = dir.resolve("best.safetensors");

try (var train = Dataset.of(x, y, 64);
     var test = Dataset.of(x, y, 256);
     var optimizer = Optimizer.adamW(net, 0.01).weightDecay(0.01).build();
     var trainer = Trainer.<SampleBatch>builder(net)
             .optimizer(optimizer)
             .scheduler(LRScheduler.warmupCosine(optimizer, 20, 160, 0.1))
             .loss(Loss.crossEntropy())
             .epochs(5)
             .gradClipNorm(1.0)
             .callback(new ProgressLogger())
             .callback(new EarlyStopping("loss", 3, 0))
             .callback(new ModelCheckpoint(best, "Accuracy"))
             .build()) {
    trainer.fit(train, test, new Accuracy());
}

// The best weights, loaded into a fresh model.
var restored = new SequentialBlock(Layer.relu(4, 32), Layer.linear(32, 2));
restored.load(best.toString());
restored.eval();
var accuracy = new Accuracy();
try (var test = Dataset.of(x, y, 256); var guard = Tensor.noGradGuard()) {
    for (SampleBatch batch : test) {
        try (batch; Tensor output = restored.apply(batch.data())) {
            accuracy.update(output, batch.target());
        }
    }
}
```
<!-- reference-example-end -->

---

## Tensors (`smile.deep.tensor`)

`Tensor` is the central data structure — a multidimensional array backed by a
native LibTorch tensor.  It implements `AutoCloseable`; always close tensors
(or use a scope) when they are no longer needed to avoid native memory leaks.

### Factory Methods

```java
// Zeros / ones
Tensor z = Tensor.zeros(3, 4);         // shape [3,4], float32
Tensor o = Tensor.ones(2, 3);

// Random
Tensor r  = Tensor.rand(5, 5);         // uniform [0,1)
Tensor rn = Tensor.randn(5, 5);        // standard normal

// From Java arrays
float[] data = {1f, 2f, 3f, 4f};
Tensor t = Tensor.of(data, 2, 2);      // shape [2,2]

long[]  ldata = {0L, 1L, 2L};
Tensor li = Tensor.of(ldata, 3);       // Int64 tensor

// Arange
Tensor ar = Tensor.arange(0, 10, 1);   // [0,1,...,9]

// Eye (identity matrix)
Tensor eye = Tensor.eye(4);
```

### Indexing

`smile.deep.tensor.Index` provides Python-style index objects:

```java
Tensor t = Tensor.rand(4, 4);

Tensor col1 = t.get(Index.Colon, Index.of(1));  // all rows, column 1 → shape [4]
Tensor row2 = t.get(Index.of(2));               // row 2 → shape [4]
Tensor sub  = t.get(Index.slice(1, 3));         // rows 1–2 → shape [2, 4]
Tensor last = t.get(Index.Ellipsis, Index.of(3)); // last col via ellipsis
Tensor newDim = t.get(Index.None, Index.of(0)); // insert batch dim → shape [1, 4]

// Index with another tensor
int[] rows = {0, 2};
Tensor rowIdx = Tensor.of(rows, 2);
Tensor subset = t.get(rowIdx);                  // rows 0 and 2 → shape [2, 4]
```

### Arithmetic & Math

```java
Tensor a = Tensor.ones(3);
Tensor b = Tensor.ones(3).mul(2.0);

// Non-mutating (returns new tensor)
Tensor sum  = a.add(b);
Tensor diff = a.sub(1.0f);    // sub(float) or sub(double) — non-mutating
Tensor prod = a.mul(3.0);
Tensor quot = a.div(2.0);

// In-place (trailing underscore — returns 'this')
a.add_(1.0);
a.sub_(0.5f);   // sub_(float) — mutates in place
a.mul_(2.0);
a.exp_();       // e^x in place
a.fill_(0.0f);

// Reduction
double s = a.sum().doubleValue();
Tensor argmax = a.argmax(0, false);   // index of max along dim 0
Tensor topk2  = a.topk(2, 0, true, true)._1();   // top-2 values (_2(): their indices)

// Shape, combining, scan & linear algebra utilities (all autograd-safe)
long[] shape = a.shape();
int    rank  = a.dim();
long   rows  = a.size(0);
Tensor flat  = a.view(-1);
Tensor t2d   = flat.reshape(3, 1);
Tensor tr    = t2d.transpose(0, 1);            // transpose
Tensor contig = tr.contiguous();                 // force contiguous memory layout
Tensor joined = Tensor.cat(0, a, b);             // concatenate along dim
Tensor stacked = Tensor.stack(0, a, b);          // stack along new dim
Tensor[] halves = joined.chunk(2, 0);            // split / narrow / squeeze / tril / flip
Tensor padded = a.pad(new long[]{2, 0}, 0.0);    // constant n-D padding
Tensor lse = a.logcumsumexp(0);                  // cumulative log-sum-exp (and cumsum)

// Type casting
Tensor fp16 = a.to(ScalarType.Half);
Tensor onCuda = a.to(Device.CUDA((byte) 0));
```

### Tensor Scope (Memory Management)

Tensors created while a scope is pushed are closed when it is popped:

```java
Tensor result;
Tensor.push(new smile.util.AutoScope());
try {
    result = computeSomething();
    result.detachFromScopes();   // the caller keeps this one
} finally {
    Tensor.pop();                // closes the others
}
```

For inference use `Tensor.noGradGuard()`:

```java
try (var guard = Tensor.noGradGuard()) {
    Tensor output = model.forward(input);
    // no gradient graph is built → lower memory usage
}
```

### dtype / device Control

```java
// Set global defaults (affects all subsequent factory calls)
Tensor.setDefaultOptions(new Tensor.Options()
        .dtype(ScalarType.Float)
        .device(Device.CPU()));

// Per-tensor override
Tensor t = Tensor.ones(new Tensor.Options().dtype(ScalarType.Double), 3, 3);
```

---

## Layers (`smile.deep.layer`)

All layers implement the `Layer` interface:

```java
public interface Layer extends Function<Tensor, Tensor> {
    Tensor forward(Tensor input);
    MemorySegment module();      // native ST_Module handle
    String name();               // native/fallback module name
    Layer to(Device device);     // move to another device
}
```

### Dense / Activation Shortcuts

`Layer` provides convenience factories that combine a `LinearLayer` with an
activation in a single `SequentialBlock`:

```java
LinearLayer fc   = Layer.linear(128, 64);        // no activation
SequentialBlock r  = Layer.relu(128, 64);         // Linear + ReLU
SequentialBlock rd = Layer.relu(128, 64, 0.2);   // Linear + ReLU + Dropout(0.2)
SequentialBlock g  = Layer.gelu(128, 64);
SequentialBlock s  = Layer.silu(128, 64);
SequentialBlock t  = Layer.tanh(128, 64);
SequentialBlock sg = Layer.sigmoid(128, 64);
SequentialBlock ls = Layer.logSoftmax(128, 64);
SequentialBlock lk = Layer.leaky(128, 64, 0.01); // LeakyReLU
```

### Convolutional Layers

```java
// 1D convolution over (N, C, L) or (C, L)
Conv1dLayer c1d = Layer.conv1d(16, 32, 3);
Conv1dLayer causal = Layer.conv1d(16, 16, 4, true); // strictly causal left-padded Conv1d
Conv1dLayer depthwise = Layer.causalConv1d(16, 16, 4, 1, 16, false);

// 2D convolution over (N, C, H, W)
Conv2dLayer c1 = Layer.conv2d(3, 32, 3);
Conv2dLayer c2 = Layer.conv2d(3, 32, 3, 1, 1, 1, 1, true, "zeros"); // same padding
Conv2dLayer c3 = Layer.conv2d(3, 32, 3, 1, "same", 1, 1, true, "zeros");
```

### Pooling Layers

```java
MaxPool2dLayer       mp = Layer.maxPool2d(2);        // 2×2 max pooling
AvgPool2dLayer       ap = Layer.avgPool2d(2);
AdaptiveAvgPool2dLayer aa = Layer.adaptiveAvgPool2d(1); // output 1×1 (global)
```

### Normalization Layers

```java
BatchNorm1dLayer bn1 = Layer.batchNorm1d(64);
BatchNorm2dLayer bn2 = Layer.batchNorm2d(32);

// Group Norm — 4 groups over 32 channels
GroupNormLayer gn = Layer.groupNorm(4, 32);

// Layer Norm — normalizes trailing normalizedShape dimensions
LayerNormLayer ln = Layer.layerNorm(64);

// RMS Norm — normalizes last dimension
RMSNormLayer rms = Layer.rmsNorm(64);
```

### Sequence & Attention Layers

All sequence and attention layers implement `Layer.forward(Tensor)` for drop-in
composition inside `SequentialBlock` and custom `LayerBlock` stacks, while
recurrent/stateful layers also expose `forwardWithState(Tensor)` and
`forward(Tensor, State)` returning `AutoCloseable` records (leaving caller
states immutable):

| Layer | Factory | Notes |
|---|---|---|
| `GRULayer` | `Layer.gru(...)` | Native `torch::nn::GRU`; 2D/3D, bidirectional, `PackedSequence` |
| `LSTMLayer` | `Layer.lstm(...)` | Native `torch::nn::LSTM`; `projSize`, 2D/3D, `PackedSequence` |
| `MultiheadAttentionLayer` | `Layer.multiheadAttention(...)` | Native SDPA (FlashAttention/cuDNN), self/cross-attention, GQA/MQA (`numKvHeads`), causal & padding masks |
| `MinGRULayer` | `Layer.minGru(...)` | Log-space parallel prefix scan ($L > 1$) + $O(1)$ direct step ($L = 1$), multi-layer, bidirectional, `expansionFactor` |
| `GatedDeltaNetLayer` | `Layer.gatedDeltaNet(...)` | Gated delta-rule linear attention: chunkwise WY autograd training + CUDA eval fast path |
| `Mamba2Layer` | `Layer.mamba2(...)` | Structured State Space Duality (4-step chunked SSD matmuls + $O(1)$ streaming step) |

```java
// Classic RNNs & variable-length batches
GRULayer gru   = Layer.gru(GRULayer.options(64, 128).numLayers(2).batchFirst(true));
LSTMLayer lstm = Layer.lstm(LSTMLayer.options(64, 128).projSize(64).batchFirst(true));

// Multi-head / Grouped-Query Attention
MultiheadAttentionLayer mha = Layer.multiheadAttention(
    MultiheadAttentionLayer.options(128, 8).numKvHeads(2).batchFirst(true).causal(true));

// Modern linear-time sequence mixers
MinGRULayer minGru     = Layer.minGru(MinGRULayer.options(64, 128).numLayers(2).batchFirst(true));
GatedDeltaNetLayer gdn = Layer.gatedDeltaNet(GatedDeltaNetLayer.options(128, 4, 32));
Mamba2Layer mamba2     = Layer.mamba2(Mamba2Layer.options(128).stateSize(64).headDim(32));
```

### Dropout & Embedding

```java
DropoutLayer  drop = Layer.dropout(0.3);
EmbeddingLayer emb = Layer.embedding(50000, 256);        // vocab=50k, dim=256
EmbeddingLayer emb2 = Layer.embedding(50000, 256, 1.0);  // with scale alpha
```

### Modules, hooks and more layers

Besides the layers above there are `Conv3d`, transposed convolutions, 1-D and 3-D pooling,
upsampling, padding, `Fold`/`Unfold`, `InstanceNorm`, `BatchNorm3d`, `RNN` and recurrent cells,
`Bilinear`, `PReLU`, `EmbeddingBag` and more. Parameter names are PyTorch's, so a PyTorch
`state_dict` saved as safetensors loads into them.

```java
Map<String, Tensor> params = net.namedParameters();    // "0.0.weight", ...
long count = net.numParameters(true);                  // trainable only
net.freeze();                                          // net.unfreeze()

try (var hook = net.registerForwardHook((layer, input, output) -> null)) {
    net.apply(x);                                      // hooks run through apply, not forward
}
```

Stateless operators are in `smile.deep.Functional` (`interpolate`, `pad`, `oneHot`, convolutions,
losses, ...), and `smile.deep.tensor.Linalg` and `Fft` mirror `torch.linalg` and `torch.fft`.

### Sequential Composition

```java
// Build a small MLP
SequentialBlock mlp = new SequentialBlock(
    Layer.relu(784, 256),
    Layer.relu(256, 128),
    Layer.logSoftmax(128, 10)
);

Tensor output = mlp.forward(input);   // or mlp.apply(input)

// Add layers dynamically
SequentialBlock seq = new SequentialBlock();
seq.add(Layer.linear(64, 32));
seq.add(Layer.relu(32, 10));
```

---

## Activation Functions (`smile.deep.activation`)

All activations implement `ActivationFunction` (which extends `Layer`).
They can be used standalone or placed inside a `SequentialBlock`:

| Class | Activation |
|---|---|
| `ReLU` | max(0, x) |
| `LeakyReLU` | max(αx, x) |
| `GELU` | Gaussian-error linear unit |
| `SiLU` | x·σ(x) (Swish) |
| `Tanh` | tanh(x) |
| `Sigmoid` | σ(x) |
| `Softmax` | softmax along last dim |
| `LogSoftmax` | log-softmax |
| `LogSigmoid` | log(σ(x)) |
| `GLU` | Gated linear unit |
| `HardShrink` | x if |x| > λ else 0 |
| `SoftShrink` | sign(x)·max(0,|x|−λ) |
| `TanhShrink` | x − tanh(x) |

```java
Tensor x = Tensor.randn(8, 16);

ReLU relu = new ReLU(true);          // inplace=true
Tensor y = relu.forward(x);

GELU gelu = new GELU(false);
Tensor z = gelu.forward(x);
```

---

## Loss Functions (`smile.deep.Loss`)

`Loss` is a `BiFunction<Tensor, Tensor, Tensor>` of a prediction and a target. Without arguments a
factory follows PyTorch's defaults:

```java
Loss ce    = Loss.crossEntropy();    // logits; class indices or class probabilities
Loss nll   = Loss.nll();             // log probabilities
Loss bce   = Loss.bce();             // probabilities
Loss bceL  = Loss.bceWithLogits();   // logits
Loss mse   = Loss.mse();
Loss l1    = Loss.l1();
Loss huber = Loss.huber(0.5);        // also smoothL1, kl, hingeEmbedding, poissonNll,
                                     // softMargin, multiLabelSoftMargin, multiMargin

Loss weighted = Loss.crossEntropy(Loss.CrossEntropyOptions.defaults()
        .withWeight(classWeights)    // on the device of the logits
        .withLabelSmoothing(0.1)
        .withIgnoreIndex(-100)
        .withReduction(Reduction.NONE));
```

A loss of more than two tensors is a `MultiLoss`:

```java
MultiLoss ctc = Loss.ctc(0, Reduction.MEAN, true);     // blank, reduction, zeroInfinity
Tensor loss = ctc.apply(logProbs, targets, inputLengths, targetLengths);
Tensor triplet = Loss.tripletMargin(1.0, 2.0, Reduction.MEAN).apply(anchor, positive, negative);
```

---

## Optimizers and Schedules

```java
Optimizer adamW = Optimizer.adamW(net, 1e-3).weightDecay(0.05)
        .group(p -> p.isBias() || p.isNorm(), g -> g.set("weight_decay", 0))
        .build();
// also sgd, adam, rmsprop, adagrad, adadelta, adamax, nadam, radam, lbfgs, lion

adamW.zeroGrad();
loss.backward();
GradClip.clipNorm(net.parameters(), 1.0, 2.0, false).close();   // smile.deep.optim
adamW.step();

LRScheduler schedule = LRScheduler.warmupCosine(adamW, 500, 10_000, 0.01);   // smile.deep.optim.lr
schedule.step();                                                             // after each step
```

`LBFGS` needs a closure: `optimizer.step(() -> ...)`. Extend `Optimizer` for your own algorithm,
and use `state()`/`loadState` to save its state.

---

## Training

### Model (`smile.deep.Model`)

Compose a `Model` from a `LayerBlock` to define custom architectures:

```java
LayerBlock net = new LayerBlock("MyCNN") {
    private final Conv2dLayer conv1 = Layer.conv2d(1, 32, 3);
    private final LinearLayer fc = Layer.linear(32 * 13 * 13, 10);

    {
        add("conv1", conv1);
        add("fc", fc);
    }

    @Override
    public Tensor forward(Tensor input) {
        Tensor h = conv1.forward(input);
        h = new ReLU(true).forward(h);
        h = Layer.maxPool2d(2).forward(h);
        h = h.view(h.size(0), -1);
        return fc.forward(h);
    }
};

Model model = new Model(net);
```

#### Training Loop

```java
Optimizer optimizer = Optimizer.adam(model.net(), 1e-3).build();
Loss criterion = Loss.crossEntropy();

model.train(
    10,                        // epochs
    optimizer,
    criterion,
    dataset,                   // training dataset
    testDataset,               // optional validation dataset
    null,                      // optional checkpoint path
    new Accuracy()             // metric(s) to track during validation
);
```

The `Model.train(...)` method handles:
- one pass over the dataset per epoch (`Dataset.of` shuffles each epoch)
- optimizer reset / forward / backward / step
- metric accumulation and logging per epoch

It is a shorthand for `Trainer`.

### Trainer (`smile.deep.train`)

```java
model.net().to(device);                       // before creating the optimizer
try (var trainer = Trainer.<SampleBatch>builder(model.net())
        .optimizer(optimizer)
        .loss(Loss.crossEntropy())
        .epochs(10)
        .accumulate(4)                        // mini-batches per optimizer step
        .gradClipNorm(1.0)
        .ema(0.999, 2000)                     // evaluate the average of the weights
        .checkpointDir(Path.of("checkpoints"))
        .callback(new ProgressLogger())
        .callback(new EarlyStopping("loss", 3, 0))
        .callback(new ModelCheckpoint(Path.of("best.safetensors"), "Accuracy"))
        .build()) {
    trainer.fit(train, validation, new Accuracy());
}
```

For a model whose loss isn't `loss(model(data), target)`, give a `TrainStep<B>`
with your own `Batch` type instead of `loss`.

To continue an interrupted run, configure a new trainer the same way and call
`trainer.resume(Path.of("checkpoints"))` before `fit`. Resuming in the middle of
an epoch needs training data that is `Resumable`, such as a `DataLoader`,
`Dataset.of(...)` or `ImageDataset`.
The random number generator of `MathEx`, which some image transforms use, isn't
saved.

A step that isn't `loss(model(data), target)` looks like this. Override `evaluate` too if you
pass metrics:

```java
TrainStep<PaddedBatch> step = (context, batch) ->
        criterion.apply(context.model().apply(batch.data()), batch.target());
```

---

## Mixed Precision (`smile.deep.amp`)

With the trainer, `.amp(AmpMode.BF16)` or `.amp(AmpMode.FP16)`. By hand:

```java
var scaler = new GradScaler();                          // only FP16 needs one
try (var cast = Autocast.enable(DeviceType.CUDA, ScalarType.Half)) {
    loss = criterion.apply(net.apply(x), y);
}
scaler.scale(loss).backward();
scaler.step(optimizer);                                 // skipped if a gradient overflowed
scaler.update();
```

---

## Autograd

```java
// Gradients without touching .grad(), and a gradient of a gradient
Tensor dx = Autograd.grad(new Tensor[] {y}, new Tensor[] {x}, null, true, true, false)[0];
dx.square().sum().backward();                           // e.g. a gradient penalty

// Recompute activations in backward to save memory
Tensor out = Checkpoint.sequential(blocks, 4, x);

// Hooks, and the gradient of a tensor that isn't a leaf
hidden.retainGrad();
var handle = x.registerHook(grad -> grad.mul(0.5));     // close() removes it
linear.registerFullBackwardHook((layer, gradInput, gradOutput) -> null);

try (var anomaly = Autograd.detectAnomaly(true)) {      // names the operator that made a NaN
    loss.backward();
}
```

An operator with its own gradient extends `AutogradFunction`:

```java
class Exp extends AutogradFunction {
    @Override
    protected Tensor[] forward(Context context, Tensor... inputs) {
        Tensor y = inputs[0].exp();
        context.saveForBackward(y);
        return new Tensor[] {y};
    }

    @Override
    protected Tensor[] backward(Context context, Tensor... grads) {
        return new Tensor[] {grads[0].mul(context.saved()[0])};
    }
}
Tensor y = new Exp().apply(x)[0];
```

Limits: `Checkpoint` works with `backward()` only, not `Autograd.grad` or `createGraph`, and runs
the segment twice, so batch normalization updates its statistics twice. Anomaly detection is on
for all threads. Tensors that hooks and `AutogradFunction` receive are released when they return.

---

## Metrics (`smile.deep.metric`)

A `Metric` accumulates over batches: `update(output, target)`, then `compute()`; `reset()` starts
over. `results()` returns several values by name, and `merge` combines metrics evaluated on parts
of the data.

| Class | Measures |
|---|---|
| `Accuracy`, `Precision`, `Recall`, `F1Score` | Classification; multi-class takes an `Averaging` |
| `TopKAccuracy`, `ConfusionMatrix` | Multi-class classification |
| `AUROC`, `AveragePrecision`, `PrecisionRecallCurve` | Ranking; they keep every score until reset |
| `IoU`, `Dice` | Segmentation, per class and their mean |
| `MeanSquaredError`, `MeanAbsoluteError`, `R2Score` | Regression |
| `Perplexity` | Language models |
| `MetricCollection` | Several of the above as one |

```java
var metrics = new MetricCollection(new Accuracy(), new IoU(3));
Map<String, Double> results = trainer.evaluate(test, metrics);   // "Accuracy", "IoU", "IoU[0]", ...
```

`EarlyStopping` and `ModelCheckpoint` can monitor any of those names, or `"loss"`.

---

## Data Loading (`smile.deep.Dataset`)

A `Dataset` yields `SampleBatch`es. Each pass over it is an epoch, and the caller
closes the batches.

```java
MathEx.setSeed(42);                                  // reproducible shuffling
Dataset data = Dataset.of(features, labels, 64);     // float[][] or double[][] with int[] labels
for (SampleBatch batch : data) {
    try (batch) {
        Tensor x = batch.data();
        Tensor y = batch.target();
        // ... train step
    }
}
```

For other data, implement `SampleSource<T>` (random access by index) and a
`Collate<T, SampleBatch>` that turns a list of samples into a batch:

```java
DataLoader<BufferedImage, SampleBatch> loader = DataLoader.builder(source, collate)
        .batchSize(64)
        .shuffle(42)
        .dropLast(true)
        .build();
Dataset data = Dataset.of(loader);
```

The shuffled order depends only on the seed and the epoch, so training can stop
and resume mid-epoch:

```java
DataLoaderState state = loader.state();   // after any batch
// ... later, with a loader over the same source and batch size
loader.restore(state);                    // the next iterator yields the remaining batches
```

By default, samples are loaded on the calling thread. Worker threads prepare
whole batches ahead of time and deliver them in the same order, so the source
and the collate must be thread-safe:

```java
var loader = DataLoader.builder(sequences, Collates.padded(0))  // PaddedBatch: data, lengths, target
        .batchSize(64)
        .shuffle(42)
        .numWorkers(4)        // 2 batches ahead per worker: prefetchFactor
        .pinMemory(true)      // for asynchronous copies to CUDA
        .build();
```

Close the loader to release the batches prepared ahead.

With `.device(Device.CUDA())` batches arrive on the GPU. While one is in use, the next is copied
on a side stream, if a worker has it ready. A batch type of your own must then implement
`Batch.tensors()`, and you close the batches: no `AutoScope` tracks them.

| Need | Use |
|---|---|
| Stack, pad or keep ragged targets | `Collates.stack()`, `padded(value)`, `list()` |
| Transform, pick, join or split sources | `source.map`, `source.subset`, `SampleSource.concat`, `source.split(seed, 0.9, 0.1)` |
| Balance classes, or visit a subset | `.sampler(Sampler.weighted(weights, n), seed)`, `Sampler.subset(indices, shuffle)` |
| Data that can only be read in order | `StreamSource` and `StreamLoader` (no shuffling or resume) |

The random number generator of `MathEx` isn't coordinated between workers:
random transforms don't repeat from run to run.

---

## Persistence

Weights are saved as [safetensors](https://github.com/huggingface/safetensors):

```java
model.save("model.safetensors");
model.load("model.safetensors");                     // shapes and names must match

Map<String, Tensor> weights = net.weights();         // parameters and buffers, by name
net.loadWeights(weights, false);                     // false: ignore missing and unexpected ones
SafeTensors file = SafeTensors.read("other.safetensors", Device.CPU());
net.loadWeights(file.tensors(), true);
```

`.pt` files of LibTorch can still be read and written with a deprecation warning. Read them only
from a source you trust, and convert them. A trainer's `checkpointDir` holds the whole training
state (model, optimizer, schedule, random state, data position); see [Training](#training).

---

## Reproducibility

```java
Torch.manualSeed(42);                    // LibTorch: initialization, dropout
MathEx.setSeed(42);                      // smile: Dataset shuffling, random transforms
Generator g = Generator.of(Device.CPU(), 7);
Tensor noise = Tensor.randn(g, 3, 4);    // a stream of its own
```

`Trainer.Builder.seed` and `.deterministic(true)` set these for a run. Results can still differ
between devices and library versions.

---

## CUDA

```java
boolean available = CUDA.isAvailable();
long    count     = CUDA.deviceCount();
long    free      = CUDA.freeMemory(0);              // bytes
boolean bf16      = Tensor.isBF16Supported();        // Ampere or newer
```

`CudaStream` and `CudaEvent` run work side by side, and time it:

```java
try (var side = new CudaStream(Device.CUDA()); var done = new CudaEvent();
     var main = CudaStream.current(Device.CUDA())) {
    Tensor copy;
    try (var guard = side.use()) {
        copy = pinned.to(Device.CUDA(), true);       // runs beside the work of the main stream
        done.record(side);
    }
    main.waitFor(done);                              // before the main stream reads it
    copy.recordStream(main);                         // or its memory may be reused too early
}
```

---

## A LeNet on MNIST


```java
LayerBlock net = new LayerBlock("LeNet") {
    private final Conv2dLayer conv1 = Layer.conv2d(1, 6, 5);
    private final Conv2dLayer conv2 = Layer.conv2d(6, 16, 5);
    private final LinearLayer fc1 = Layer.linear(16 * 4 * 4, 120);
    private final LinearLayer fc2 = Layer.linear(120, 84);
    private final LinearLayer fc3 = Layer.linear(84, 10);
    private final MaxPool2dLayer pool = Layer.maxPool2d(2);

    {
        add("conv1", conv1); add("conv2", conv2);
        add("fc1", fc1); add("fc2", fc2); add("fc3", fc3);
    }

    @Override
    public Tensor forward(Tensor input) {
        // [N,1,28,28] → [N,6,12,12]
        Tensor x = pool.forward(new ReLU(true).forward(conv1.forward(input)));
        // → [N,16,4,4]
        x = pool.forward(new ReLU(true).forward(conv2.forward(x)));
        x = x.view(x.size(0), -1);        // flatten
        x = new ReLU(true).forward(fc1.forward(x));
        x = new ReLU(true).forward(fc2.forward(x));
        return new LogSoftmax().forward(fc3.forward(x));
    }
};

// Train on MNIST dataset
Model lenet = new Model(net);
lenet.train(
    10,
    Optimizer.sgd(lenet.net(), 0.01).option("momentum", 0.9).build(),
    Loss.nll(),
    mnistTrainDataset,
    mnistTestDataset,
    null,
    new Accuracy()
);
```

---

*SMILE — Copyright © 2010–2026 Haifeng Li. GNU GPL v3 licensed.*


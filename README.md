# Statistical Machine Intelligence & Learning Engine <img align="left" width="40" src="/studio/src/main/resources/smile/studio/images/smile.png" alt="SMILE">
[![Maven Central](https://img.shields.io/maven-central/v/com.github.haifengl/smile-core)](https://central.sonatype.com/artifact/com.github.haifengl/smile-core)
[![CI](https://github.com/haifengl/smile/actions/workflows/ci.yml/badge.svg)](https://github.com/haifengl/smile/actions/workflows/ci.yml)
[![CodeQL](https://github.com/haifengl/smile/actions/workflows/codeql.yml/badge.svg)](https://github.com/haifengl/smile/actions/workflows/codeql.yml)

SMILE (**Statistical Machine Intelligence & Learning Engine**) is a comprehensive,
high-performance machine learning and AI platform for the JVM. Built on **Java 25**
with idiomatic APIs for **Kotlin** and **Scala** (v4.x supports Java 21; earlier
versions support Java 8), SMILE covers the entire lifecycle of machine intelligence:
building models with agentic AutoML, embedding algorithms directly in your
application, and serving classical ML, ONNX graphs, and LLMs on your own machines.

### Vision: Intelligence Where the Work Is

A decision should not require a cloud round-trip or a fragile bridge to an external
Python stack. The score, the explanation, and the model update belong on the machine
that already holds the facts: inside a JVM microservice, a branch server, a payment
terminal, a vehicle gateway, or an air-gapped node. SMILE makes real-time,
autonomous machine intelligence native to the systems enterprises already run, from
resource-constrained edge gateways to multi-GPU clusters.

### What We Value

- **Sovereign & Self-Hosted by Default:** Your data, models, API keys, and telemetry stay on your machines and your network. Everything is built to run locally and keep working when the external link is down.
- **Zero-Bloat Craftsmanship:** The core engine is pure, self-contained JVM bytecode built on compact, cache-friendly data structures. You get deterministic low latency and a tiny memory footprint by default, with optional plug-and-play native acceleration (OpenBLAS/LAPACK, ONNX Runtime, LibTorch/CUDA) when hardware is available.
- **Explainable & Auditable in Place:** High-stakes decisions cannot be black boxes. SMILE provides both exact **TreeSHAP** for tree ensembles and model-agnostic **KernelSHAP** for any classifier or regressor, computing local feature attributions in-process alongside predictions, while AutoML workflows generate readable Java, Scala, Kotlin, or Python notebooks you can inspect line by line.
- **Open Source with Enterprise Backing:** SMILE is always free for open-source projects, personal learning, and academic research, while commercial licensing from [HALO.AI](https://www.aihalo.dev/) removes copyleft and source-disclosure obligations for proprietary, embedded, and mission-critical production deployments.

### Key Strengths

- **Comprehensive Breadth in One Engine:** Hundreds of algorithms spanning classification, regression, clustering, manifold learning, time series (`ARIMA`, `SARIMA`, `ETS`, `VAR`), anomaly detection, streaming drift sketches, NLP, statistical testing, linear algebra, deep learning, computer vision, and native LLM inference (`Qwen4`, `DeepSeek-V4.1`, `GLM-5.3-Flash`, `Inkling-2`, `MiniMax-M3.1-Flash`, `Llama-3`, tiktoken, Radix KV cache, MTP & DSpark speculative decoding).
- **State-of-the-Art Speed & Footprint:** Engineered with primitive-backed memory layouts, Panama FFM, and the Java Vector API (SIMD), SMILE routinely outperforms R, Python, Spark, and H2O while scaling down to a **0.2 GB** GraalVM native micro-container that boots in **0.4 s** and idles at **~80 MiB RAM**.
- **On-Device Training & Adaptation:** Unlike static inference-only runtimes, SMILE trains and updates models (Random Forests, Gradient Boosting, K-Means, DBSCAN, anomaly detectors) directly on live edge or application data.
- **Built for Agentic & Production Workloads:** Continuous batching, prefix-preserving Radix KV caches, and speculative decoding that retains its speedup under full batch load, paired with atomic model hot-swapping, Kubernetes health probes, and Prometheus metrics.

### Three Pillars of SMILE

#### 1. Core Engine: Embed in Your Application
Call classification, regression, clustering, deep learning, NLP, and visualization directly in-process from Java, Scala, or Kotlin with no separate service to operate.

#### 2. SMILE Serve: Unified Inference Runtime
A production-ready, Quarkus-based inference server (available as JVM, CUDA GPU, and GraalVM native containers) that brings together three complementary inference capabilities in a single process:

| Capability | API prefix | Description                                                    |
|---|---|----------------------------------------------------------------|
| **Classic ML** | `/v1/smile` | Serialized SMILE models (`.sml`) — classification, regression, clustering (`ClusteringModel`), vector quantization (`VectorQuantizerModel`), and anomaly detection (`AnomalyModel`), with local SHAP explanations (`TreeSHAP` & `KernelSHAP`) |
| **ONNX Runtime** | `/v1/onnx` | Any model in the ONNX open format (`.onnx`)                    |
| **LLM Chat** | `/v1/chat` | OpenAI-compatible chat completions, tool calling, and SSE streaming |
| **Models** | `/v1/models` | OpenAI-compatible list and retrieve for every loaded model — chat, ONNX, and SMILE |
| **Metrics** | `/q/metrics` | Prometheus scrape for classic, ONNX, and LLM models |

A React-based web UI is bundled and served from the same process.
See [serve/README.md](serve/README.md) for how to build and run the service.

#### 3. SMILE Agent Studio: AI Agent Workspace, Autonomous Bot Hub & Polyglot IDE
A local-first desktop workspace that unites a coordinated team of 10 specialized AI agents (spanning executive chief-of-staff, product management, developer evangelism, B2B sales, data science, software architecture, Java/Python engineering, UX engineering, and desktop GUI automation), the always-on **Agent Hub** (`smile hub`) for scheduled and event-driven background bots with human-in-the-loop approval queues, and a polyglot IDE with interactive notebooks (Java, Scala, Kotlin, and Python/Jupyter) and code/data explorers. Studio is fully extensible: drop custom agent specs (`AGENT.md`), skills, MCP servers, or plugins into your workspace to add domain-specific specialists and routines with zero code changes.
See [studio/README.md](studio/README.md) and [studio/BOT.md](studio/BOT.md) to get your workspace and bots running in minutes.

---

## Table of Contents

1. [Features](#features)
2. [Module Map](#module-map)
3. [Installation](#installation)
   - [Maven](#maven)
   - [SBT (Scala)](#sbt-scala)
   - [Gradle (Kotlin)](#gradle-kotlin)
   - [Native Libraries (BLAS / LAPACK)](#native-libraries-blas--lapack)
4. [Quick Start](#quick-start)
5. [SMILE Agent Studio & CLI](#smile-agent-studio--cli)
6. [Model Serialization](#model-serialization)
7. [Visualization](#visualization)
8. [License](#license)
9. [Issues & Discussions](#issues--discussions)
10. [Contributing](#contributing)
11. [Maintainers](#maintainers)
12. [Gallery](#gallery)

---

## Features

| Area | Highlights |
|---|---|
| **LLM** | Qwen4, DeepSeek-V4.1, GLM-5.3-Flash, Inkling-2-Mini / Small, MiniMax-M3.1-Flash / M3, Qwen3.8 / 3.5, and LLaMA-3 inference (multimodal vision/video, FP8/NVFP4/MXFP4/MXFP8/Marlin quantization, Engram memory, Radix KV cache, MTP & DSpark speculative decoding, tensor/expert parallelism), EmbeddingGemma 2 embeddings, Qwen3 rerankers, Nemotron decision models, MiniCPM-OCR, Whisper speech-to-text, tiktoken BPE tokenizer, OpenAI-compatible REST server, SSE chat streaming |
| **Deep Learning** | PyTorch-style `smile.deep` in Java: autograd with custom functions and activation checkpointing, optimizers (SGD, Adam, AdamW, RMSprop, Adagrad, Adadelta, Adamax, NAdam, RAdam, LBFGS, Lion), LR schedulers, mixed precision, Trainer with callbacks and resumable checkpoints, DataLoader with workers/pinned memory, CUDA streams, sequence layers (LSTM, GRU, MHA, MinGRU, GatedDeltaNet, Mamba2), Functional/Linalg/Fft, safetensors persistence, LibTorch/GPU backend, ONNX Runtime & GenAI, EfficientNet-V2 image classification |
| **Classification** | SVM, Decision Trees, Random Forest, AdaBoost, Gradient Boosting, Logistic Regression, Neural Networks, RBF Networks, MaxEnt, KNN, Naïve Bayes, LDA/QDA/RDA |
| **Regression** | SVR, Gaussian Process, Regression Trees, GBDT, Random Forest, RBF, OLS, LASSO, ElasticNet, Ridge |
| **Clustering** | BIRCH, CLARANS, DBSCAN, DENCLUE, Deterministic Annealing, E-Means, K-Means, X-Means, G-Means, Neural Gas, Growing Neural Gas, Hierarchical, SIB, SOM, Spectral, Min-Entropy |
| **Manifold Learning** | IsoMap, LLE, Laplacian Eigenmap, t-SNE, UMAP, PCA, Kernel PCA, Probabilistic PCA, GHA, Random Projection, ICA |
| **Time Series & Anomaly** | ARIMA, SARIMA, ARMA, ETS, VAR, backtesting, Isolation Forest, One-Class SVM, Local Outlier Factor (LOF) |
| **Feature Engineering** | Genetic Algorithm selection, Ensemble selection, TreeSHAP, KernelSHAP, SNR, Sum-Squares ratio, data transformations, formula API |
| **NLP** | Sentence / word tokenization, Bigram test, Phrase & Keyword extraction, Stemmer, POS tagging, Relevance ranking |
| **Association Rules** | FP-growth frequent itemset mining |
| **Sequence Learning** | Hidden Markov Model, Conditional Random Field |
| **Nearest Neighbor** | BK-Tree, Cover Tree, KD-Tree, SimHash, LSH |
| **Numerical Methods** | Tensors, pure-Java & native BLAS/LAPACK, numerical optimization (BFGS, L-BFGS), interpolation, wavelets, RBF, distributions, hypothesis tests |
| **Visualization** | Swing plots (scatter, line, bar, box, histogram, surface, heatmap, contour, …) and declarative Vega-Lite charts |

---

## Module Map

Each module has its own detailed user guide.  Click the **README** link for
the module overview, or drill into individual topic guides.

### `base/` — Foundation
> Data structures, math, linear algebra, statistical utilities, I/O

| Document | Topics |
|---|---|
| [README](base/README.md) | Module overview and dependency setup |
| [DATA_FRAME.md](base/DATA_FRAME.md) | DataFrame API — creation, selection, transformation |
| [DATA_IO.md](base/DATA_IO.md) | CSV, JSON, Parquet, Arrow, JDBC, Avro readers/writers |
| [DATA_TRANSFORMATION.md](base/DATA_TRANSFORMATION.md) | Scalers, encoders, imputers, feature transforms |
| [DATASET.md](base/DATASET.md) | Built-in benchmark and real-world datasets |
| [FORMULA.md](base/FORMULA.md) | R-style formula language for model matrices |
| [DISTRIBUTIONS.md](base/DISTRIBUTIONS.md) | Probability distributions (Normal, Poisson, Beta, …) |
| [HYPOTHESIS_TESTING.md](base/HYPOTHESIS_TESTING.md) | t-test, chi-squared, ANOVA, KS-test, … |
| [DISTANCES.md](base/DISTANCES.md) | Euclidean, Mahalanobis, Hamming, edit distance, … |
| [NEAREST_NEIGHBOR.md](base/NEAREST_NEIGHBOR.md) | KD-Tree, Cover Tree, BK-Tree, LSH |
| [KERNELS.md](base/KERNELS.md) | Gaussian, polynomial, Laplacian, and other kernel functions |
| [RBF.md](base/RBF.md) | Radial basis function networks |
| [INTERPOLATION.md](base/INTERPOLATION.md) | Linear, cubic spline, bilinear, bicubic |
| [GRAPH.md](base/GRAPH.md) | Adjacency list/matrix graph, BFS/DFS, spanning trees |
| [SORT.md](base/SORT.md) | Quick sort, heap sort, counting sort, index sort |
| [HASH.md](base/HASH.md) | Locality-sensitive hashing, SimHash |
| [RNG.md](base/RNG.md) | Random number generators, sampling, permutations |
| [BFGS.md](base/BFGS.md) | L-BFGS and BFGS numerical optimizers |
| [ICA.md](base/ICA.md) | Independent Component Analysis |
| [TENSOR.md](base/TENSOR.md) | N-dimensional array (CPU tensor without LibTorch) |
| [WAVELET.md](base/WAVELET.md) | DWT, CWT, and wavelet families |
| [GAP.md](base/GAP.md) | GAP statistic for optimal cluster count estimation |
| [COMPRESSED_SENSING.md](base/COMPRESSED_SENSING.md) | Compressed sensing and basis pursuit |

### `core/` — Machine Learning Algorithms
> Classification, regression, clustering, manifold learning, and more

| Document | Topics |
|---|---|
| [README](core/README.md) | Module overview |
| [CLASSIFICATION.md](core/CLASSIFICATION.md) | SVM, Random Forest, AdaBoost, GBDT, KNN, Naïve Bayes, LDA, … |
| [REGRESSION.md](core/REGRESSION.md) | SVR, Gaussian Process, LASSO, Ridge, ElasticNet, GBDT, … |
| [CLUSTERING.md](core/CLUSTERING.md) | K-Means, DBSCAN, BIRCH, SOM, Spectral Clustering, … |
| [FEATURE_ENGINEERING.md](core/FEATURE_ENGINEERING.md) | Feature selection, PCA, ICA, projection, encoding |
| [MANIFOLD.md](core/MANIFOLD.md) | t-SNE, UMAP, IsoMap, LLE, Laplacian Eigenmap |
| [ANOMALY_DETECTION.md](core/ANOMALY_DETECTION.md) | IsolationForest, one-class SVM, local outlier factor |
| [ASSOCIATION_RULE_MINING.md](core/ASSOCIATION_RULE_MINING.md) | FP-growth, association rules, frequent itemsets |
| [SEQUENCE.md](core/SEQUENCE.md) | HMM (Baum-Welch, Viterbi), CRF |
| [TIME_SERIES.md](core/TIME_SERIES.md) | ARIMA, ARMA, autocorrelation |
| [TRAINING.md](core/TRAINING.md) | Cross-validation, bootstrap, hyper-parameter search |
| [VALIDATION.md](core/VALIDATION.md) | Hold-out, k-fold, leave-one-out evaluation |
| [VALIDATION_METRICS.md](core/VALIDATION_METRICS.md) | Accuracy, AUC, F1, RMSE, MAE, confusion matrix |
| [HYPER_PARAMETER_OPTIMIZATION.md](core/HYPER_PARAMETER_OPTIMIZATION.md) | Grid search, random search, Bayesian optimization |
| [VECTOR_QUANTIZATION.md](core/VECTOR_QUANTIZATION.md) | LVQ, Neural Gas, SOM as vector quantizers |

### `deep/` — Deep Learning & LLMs
> LibTorch-backed GPU/CPU tensor operations, neural network layers, Qwen4, DeepSeek-V4.1, GLM-5.3-Flash, Inkling-2, MiniMax-M3.1, Qwen3.x, and LLaMA-3 inference, Whisper ASR, embeddings, rerankers, decision models, OCR, EfficientNet, YOLO26, ONNX Runtime & GenAI

| Document | Topics |
|---|---|
| [README](deep/README.md) | Core deep-learning guide (tensors, layers, loss, optimizer, model, metrics, data loading) |
| [LLM.md](deep/LLM.md) | `smile.llm` — tokenizer, Qwen4, DeepSeek-V4.1, GLM-5.3-Flash, Inkling-2, MiniMax-M3.1, Qwen3.x, LLaMA-3, inference engine, KV cache, quantization, tensor/expert parallelism |
| [VISION.md](deep/VISION.md) | `smile.vision` — transforms, `ImageDataset`, EfficientNet-V2, ImageNet labels |
| [ONNX.md](deep/ONNX.md) | ONNX Runtime inference (`smile.onnx`) — sessions, tensors, execution providers |
| [ONNX_GENAI.md](deep/ONNX_GENAI.md) | ONNX Runtime GenAI (`smile.onnx.genai`) — generate loop, chat model, multimodal |
| [YOLO](yolo/README.md) | `smile.vision.yolo` (separate AGPL module) — YOLO26 detection, segmentation, pose and more |

The `deep/README.md` covers:
- **`smile.deep.tensor`** — Tensor factory, indexing, arithmetic, AutoScope memory management, dtype/device
- **`smile.deep.layer`** — Linear, Conv2d, pooling, normalization (BN/GN/RMS), dropout, embedding, sequential blocks
- **`smile.deep.activation`** — ReLU, GELU, SiLU, Tanh, Sigmoid, Softmax, GLU, HardShrink, …
- **`smile.deep.Loss`** — MSE, cross-entropy, BCE, Huber, KL, hinge, and more
- **`smile.deep.optimizer`** — SGD, Adam, AdamW, RMSprop, Adagrad, Adadelta, Adamax, NAdam, RAdam, LBFGS, Lion; LR schedulers
- **`smile.deep.Trainer`** — callbacks, resumable checkpoints, mixed precision, gradient clipping, EMA
- **`smile.deep.Model`** — Abstract base class + training loop
- **`smile.deep.metric`** — Accuracy, Precision, Recall, F1Score with macro/micro/weighted averaging
- **`smile.deep.Dataset`** — Dataset interface, DataLoader, workers, pinned memory, `DataSampler`, `SampleBatch`

The `deep/LLM.md` covers:
- **`smile.llm`** — `Message`, `Role`, `FinishReason`, `ChatCompletion`, `ChatOptions`, `LanguageModel`
- **`smile.llm.tokenizer`** — `Tokenizer` interface, `Tiktoken` BPE implementation (LLaMA-3 compatible)
- **`smile.llm.model.llama`** — Full LLaMA-3 stack: `Llama.build()`, `generate()`, `chat()`, streaming
- **`smile.llm.model.qwen`** / **`smile.llm.model.qwen4`** — Qwen3.x hybrid stack and Qwen4 (hyper-connections, Gated DeltaNet, sparse attention, FP8 Marlin MoE, MTP speculation, image/video vision tower)
- **`smile.llm.model.deepseek`** — DeepSeek-V4.1 MoE stack (Engram memory, Marlin FP8/MXFP4 experts, ViT vision tower, WMMA indexer, DSpark speculation)
- **`smile.llm.model.glm`** — GLM-5.3-Flash stack (KDA + MLA/indexer, vision tower, 32-way concurrent MTP speculation, FP8 latent KV cache)
- **`smile.llm.model.inkling`** — Inkling-2-Mini & Inkling-2-Small looped AttnRes MoE stack (Marlin NVFP4/MXFP8 experts, vision tower, sharded DSpark speculation)
- **`smile.llm.model.minimax`** — MiniMax-M3.1-Flash / M3 stack (Multi-head Sparse Attention, MoE expert parallelism, DSpark speculative decoding, vision/video encoder)
- **`smile.llm.engine`** — Continuous-batching `InferenceEngine`, `GenerationRequest`/`GenerationHandle`, speculative decoding
- **`smile.llm.cache`** — Paged `KvCachePool`, `RadixCache` prefix reuse
- **`smile.llm.quant`** / **`smile.llm.parallel`** — FP8/NVFP4/MXFP8/Marlin quantization, tensor & expert parallelism, multi-node NCCL

The `deep` module also ships task packages:
- **`smile.asr`** — Whisper speech-to-text (`SpeechToTextModel`, `Transcription`)
- **`smile.embedding`** — EmbeddingGemma 2 text embeddings (`EmbeddingModel`)
- **`smile.rerank`** — Qwen3 rerankers (`RerankModel`)
- **`smile.decision`** — Nemotron decision models (`DecisionModel`, `Question`, `Answer`)
- **`smile.ocr`** — MiniCPM-OCR document understanding

The `deep/VISION.md` covers:
- **`smile.vision`** — `VisionModel`, `ImageDataset`, `EfficientNet.V2S/M/L()` pretrained models, ImageNet labels
- **`smile.vision.transform`** — `Transform` interface, `ImageClassification` pipeline, resize/crop/toTensor helpers

### `nlp/` — Natural Language Processing
> Text normalization, tokenization, POS tagging, stemming, relevance ranking

| Document | Topics |
|---|---|
| [README](nlp/README.md) | Module overview |
| [TOKENIZER.md](nlp/TOKENIZER.md) | Sentence splitter, word tokenizer, regex tokenizer |
| [POS.md](nlp/POS.md) | Part-of-speech tagging (Brill tagger, HMM tagger) |
| [STEM.md](nlp/STEM.md) | Porter, Lancaster, Lovins stemmers; lemmatization |
| [COLLOCATION.md](nlp/COLLOCATION.md) | Bigram/trigram statistical tests, phrase extraction |
| [RELEVANCE.md](nlp/RELEVANCE.md) | TF-IDF, BM25, keyword extraction |
| [TAXONOMY.md](nlp/TAXONOMY.md) | WordNet integration, synsets, hypernyms |

### `plot/` — Data Visualization
> Swing-based interactive plots and declarative Vega-Lite charts

| Document | Topics |
|---|---|
| [README](plot/README.md) | Swing plotting API — scatter, line, bar, box, histogram, heatmap, surface, contour, wireframe |
| [VEGA.md](plot/VEGA.md) | Declarative `smile.plot.vega` (Vega-Lite) — JSON spec generation, web/Jupyter rendering |

### `serve/` — Inference Server
> Quarkus-based REST inference service with OpenAI-compatible API and SSE streaming

| Document | Topics |
|---|---|
| [README](serve/README.md) | Building and running the server, `/chat/completions` endpoint, SSE streaming, configuration |

### `studio/` — AI Agent Workspace, Autonomous Bot Hub & Polyglot IDE
> Local-first multi-agent workspace, 24/7 Bot Hub (`smile hub`), and polyglot notebook/code IDE

| Document                      | Topics |
|-------------------------------|---|
| [README.md](studio/README.md) | Desktop Agent Studio UX, notebooks, editors, and AI agent team       |
| [BOT.md](studio/BOT.md)       | Always-on Agent Hub (`smile hub`), autonomous Bot routines, and approval queues |
| [CLI.md](studio/CLI.md)       | CLI entry points (`smile`, `smile hub`, `smile shell`, `smile scala`, `smile train`, `smile predict`, `smile serve`) |

### `scala/` — Scala API
> Idiomatic Scala shim — concise wrappers, symbolic operators, Scala collections integration

| Document | Topics |
|---|---|
| [README](scala/README.md) | API overview, `smile.classification`, `smile.regression`, `smile.clustering`, `smile.plot` in Scala |

### `kotlin/` — Kotlin API
> Idiomatic Kotlin shim — extension functions, named parameters, builder DSLs

| Document | Topics |
|---|---|
| [README](kotlin/README.md) | API overview, extension functions, Kotlin-style builders |
| [packages.md](kotlin/packages.md) | Full package-by-package listing of all Kotlin extension functions |

### `json/` — JSON Library (Scala)
> Lightweight zero-dependency JSON library for Scala with a clean DSL

| Document | Topics |
|---|---|
| [README](json/README.md) | Parsing, building, pattern matching, path navigation, serialization |

### `spark/` — Apache Spark Integration
> Use SMILE models inside Spark ML pipelines

| Document | Topics |
|---|---|
| [README](spark/README.md) | `SparkDataFrames`, `SmileClassifier`, `SmileRegressor`, `SparkHPO`; training and scoring in Spark DataFrames |

---

## Installation

### Maven

```xml
<!-- Core ML algorithms -->
<dependency>
  <groupId>com.github.haifengl</groupId>
  <artifactId>smile-core</artifactId>
  <version>7.5.0</version>
</dependency>

<!-- Deep learning + LLMs (requires LibTorch) -->
<dependency>
  <groupId>com.github.haifengl</groupId>
  <artifactId>smile-deep</artifactId>
  <version>7.5.0</version>
</dependency>

<!-- Natural language processing -->
<dependency>
  <groupId>com.github.haifengl</groupId>
  <artifactId>smile-nlp</artifactId>
  <version>7.5.0</version>
</dependency>

<!-- Data visualization -->
<dependency>
  <groupId>com.github.haifengl</groupId>
  <artifactId>smile-plot</artifactId>
  <version>7.5.0</version>
</dependency>

<!-- YOLO26 vision (AGPL-3.0, no commercial license) -->
<dependency>
  <groupId>com.github.haifengl</groupId>
  <artifactId>smile-yolo</artifactId>
  <version>7.5.0</version>
</dependency>
```

> **Note:** The `com.github.haifengl:smile:7.5.0` artifact on Maven Central is a
> mislabeled copy of `smile-yolo` (an artifactId bug in the 7.5.0 publish, fixed
> immediately after). It is deprecated and will not be continued; use the module
> artifacts above instead.

### SBT (Scala)

```scala
libraryDependencies += "com.github.haifengl" %% "smile-scala" % "7.5.0"
```

### Gradle (Kotlin)

```kotlin
dependencies {
    implementation("com.github.haifengl:smile-kotlin:7.5.0")
}
```

### Native Libraries (BLAS / LAPACK)

SMILE includes a built-in pure-Java BLAS and LAPACK engine (`JBlas` / `JLapack`)
so linear algebra and tensor operations work out of the box on any JVM. For
hardware-accelerated performance on large matrices and ARPACK sparse
eigensolvers, install native OpenBLAS and ARPACK:

**Linux (Ubuntu / Debian)**
```shell
sudo apt update
sudo apt install libopenblas-dev libarpack2-dev
```

**macOS (Homebrew)**
```shell
brew install arpack
```
Do **not** rely on `DYLD_LIBRARY_PATH`: macOS System Integrity Protection (SIP)
strips `DYLD_*` variables when the JVM is started through the `/usr/bin/java`
stub, so dyld never sees them. SMILE reaches `libarpack` through the FFM
bindings, whose `SymbolLookup.libraryLookup("arpack")` calls `dlopen` on the bare
name `libarpack.dylib`; this does **not** consult `java.library.path`, so
`-Djava.library.path=...` and `LD_LIBRARY_PATH` have no effect either. SMILE
therefore preloads the library by absolute path through
`smile.linalg.NativeLibrary`, which finds it under `/opt/homebrew/lib` or
`/usr/local/lib` with no copy or symlink. To point it somewhere else, set the
`arpack.native.path` system property or the `ARPACK_NATIVE_PATH` environment
variable.

**Windows** — pre-built DLLs are included in the `bin/` directory of the
[release package](https://github.com/haifengl/smile/releases).
Add that directory to `PATH`.

**GPU (CUDA)** — make sure the LibTorch CUDA native libraries are on
PATH (Windows) or LD_LIBRARY_PATH (Linux).

---

## Quick Start

```java
import smile.classification.RandomForest;
import smile.data.formula.Formula;
import smile.io.Read;

// Load data
var data = Read.csv("src/test/resources/iris.csv");

// Train a random forest
var forest = RandomForest.fit(Formula.lhs("species"), data);

// Predict
int label = forest.predict(data.get(0));
System.out.println("Predicted class: " + label);
```

For deep learning examples, see [deep/README.md](deep/README.md); for LLM and
computer-vision examples, see [deep/LLM.md](deep/LLM.md) and
[deep/VISION.md](deep/VISION.md).
For visualization examples, see [plot/README.md](plot/README.md).

---

## SMILE Agent Studio & CLI

**SMILE Agent Studio** is the local-first AI agent workspace, 24/7 autonomous Bot Hub (`smile hub`), and polyglot IDE (Java, Scala, Kotlin, and Python/Jupyter). It pairs 10 built-in specialist agents (**Frank** Chief of Staff, **Steve** Product Manager, **Julien** Evangelist, **Mike** B2B Sales, **Clair** Data Scientist, **Ada** Architect, **James** Java Guru, **Guido** Pythonista, **Aura** UX Engineer, and **Chuck** Desktop Operator), human-in-the-loop batch draft queues, and zero-code extensibility for custom agents, skills, plugins, and bot routines with interactive notebooks and code/data editors.
See [studio/README.md](studio/README.md), [studio/BOT.md](studio/BOT.md), and [studio/CLI.md](studio/CLI.md) for full documentation.

Download a pre-packaged release from the
[releases page](https://github.com/haifengl/smile/releases), then:

```shell
path/to/smile/bin/setup      # install required native dependencies
path/to/smile/bin/smile      # launch SMILE Agent Studio from your project directory
```

CLI entry points:

| Command         | Description                                                                 |
|-----------------|-----------------------------------------------------------------------------|
| `smile`         | Launch **SMILE Agent Studio** (desktop AI workspace, Bot Hub & polyglot IDE)|
| `smile hub`     | Start the always-on **Agent Hub & Bot** runtime service ([BOT.md](studio/BOT.md)) |
| `smile shell`   | Java (JShell) REPL with all SMILE packages pre-imported                     |
| `smile scala`   | Scala 3 REPL                                                                |
| `smile train`   | Train a classification, regression, clustering, VQ, or anomaly model        |
| `smile predict` | Run batch inference (with optional probabilities and SHAP explanations)     |
| `smile serve`   | Start the unified HTTP inference server (Classic ML, ONNX, and LLM chat)    |

To increase the JVM heap:
```shell
path/to/smile/bin/smile -J-Xmx30G
```

---

## Model Serialization

Most SMILE models implement `java.io.Serializable`.  You can serialize a
trained model to disk and load it in a production environment or inside a
Spark job:

```java
// Save
try (var out = new ObjectOutputStream(new FileOutputStream("model.ser"))) {
    out.writeObject(forest);
}

// Load
try (var in = new ObjectInputStream(new FileInputStream("model.ser"))) {
    var loaded = (RandomForest) in.readObject();
}
```

---

## Visualization

SMILE provides two visualization layers:

- **`smile.plot.swing`** — Swing-based interactive 2D/3D plots.  See [plot/README.md](plot/README.md).
- **`smile.plot.vega`** — Declarative Vega-Lite charts for browsers and Jupyter.  See [plot/VEGA.md](plot/VEGA.md).

```xml
<dependency>
  <groupId>com.github.haifengl</groupId>
  <artifactId>smile-plot</artifactId>
  <version>7.5.0</version>
</dependency>
```

---

## License

SMILE is always free for open-source projects, personal learning, and academic research. It uses a multi-license model so community and academic users can build freely while organizations deploying in proprietary or commercial production environments can obtain commercial licenses through **HALO.AI LLC**:

| Component | Open Source / Evaluation License | Commercial License |
|---|---|---|
| **Core Engine** (`base`, `core`, `nlp`, `deep`, `plot`, `kotlin`, `scala`) | **GPLv3** — Free for open-source projects, personal learning, and academic research | Commercial / OEM license to embed and ship in proprietary products without GPLv3 source-disclosure obligations |
| **SMILE Serve** (`serve`) | **AGPLv3** — Free for open-source use (subject to §13 network source disclosure) | Commercial license for proprietary and production deployments without AGPLv3 copyleft obligations |
| **SMILE YOLO** (`yolo`) | **AGPLv3** only — see [yolo/README.md](yolo/README.md) | Not offered |
| **SMILE Agent Studio** (`studio`) | **BSL 1.1** — Free for personal learning, academic research, and non-production evaluation (converts to AGPLv3 after 4 years) | Commercial license required for commercial production use |

See [LICENSE](https://github.com/haifengl/smile/blob/master/LICENSE) for full terms. For commercial licensing and enterprise support, visit **[aihalo.dev/licensing.html](https://www.aihalo.dev/licensing.html)** or contact **sales@aihalo.dev**.

---

## Issues & Discussions

| Channel | Purpose |
|---|---|
| [GitHub Discussions](https://github.com/haifengl/smile/discussions) | Questions, ideas, show-and-tell |
| [Stack Overflow `[smile]`](https://stackoverflow.com/questions/tagged/smile) | Technical Q&A |
| [Issue Tracker](https://github.com/haifengl/smile/issues/new) | Bug reports and feature requests |
| [Online Docs](https://www.aihalo.dev/) | Tutorials and programming guides |
| [Java API](https://www.aihalo.dev/api/java/index.html) · [Scala API](https://www.aihalo.dev/api/scala/index.html) · [Kotlin API](https://www.aihalo.dev/api/kotlin/index.html) · [Clojure API](https://www.aihalo.dev/api/clojure/index.html) | API Javadoc |

---

## Contributing

Please read [CONTRIBUTING.md](CONTRIBUTING.md) for build and test instructions.

---

## Maintainers

- Haifeng Li ([@haifengl](https://github.com/haifengl))
- Karl Li ([@kklioss](https://github.com/kklioss))

---

## Gallery
<table class="center" style="width:100%;">
  <tr>
    <td colspan="3">
      <figure>
        <a href="https://www.aihalo.dev/images/splom.png"><img src="https://www.aihalo.dev/images/splom.png" alt="SPLOM"></a>
        <figcaption style="text-align: center;"><h3>Scatterplot Matrix</h3></figcaption>
      </figure>
    </td>
  </tr>
  <tr>
    <td>
      <figure>
        <a href="https://www.aihalo.dev/images/pca.png"><img src="https://www.aihalo.dev/images/pca.png" alt="Scatter"></a>
        <figcaption style="text-align: center;"><h3>Scatter Plot</h3></figcaption>
      </figure>
    </td>
    <td>
      <figure>
        <a href="https://www.aihalo.dev/images/heart.png"><img src="https://www.aihalo.dev/images/heart.png" alt="Heart"></a>
        <figcaption style="text-align: center;"><h3>Line Plot</h3></figcaption>
      </figure>
    </td>
    <td>
      <figure>
        <a href="https://www.aihalo.dev/images/surface.png"><img src="https://www.aihalo.dev/images/surface.png" alt="Surface"></a>
        <figcaption style="text-align: center;"><h3>Surface Plot</h3></figcaption>
      </figure>
    </td>
  </tr>
  <tr>
    <td>
      <figure>
        <a href="https://www.aihalo.dev/images/bar.png"><img src="https://www.aihalo.dev/images/bar.png" alt="Scatter"></a>
        <figcaption style="text-align: center;"><h3>Bar Plot</h3></figcaption>
      </figure>
    </td>
    <td>
      <figure>
        <a href="https://www.aihalo.dev/images/box.png"><img src="https://www.aihalo.dev/images/box.png" alt="Box Plot"></a>
        <figcaption style="text-align: center;"><h3>Box Plot</h3></figcaption>
      </figure>
    </td>
    <td>
      <figure>
        <a href="https://www.aihalo.dev/images/histogram2d.png"><img src="https://www.aihalo.dev/images/histogram2d.png" alt="Histogram"></a>
        <figcaption style="text-align: center;"><h3>Histogram Heatmap</h3></figcaption>
      </figure>
    </td>
  </tr>
  <tr>
    <td>
      <figure>
        <a href="https://www.aihalo.dev/images/rolling.png"><img src="https://www.aihalo.dev/images/rolling.png" alt="Rolling"></a>
        <figcaption style="text-align: center;"><h3>Rolling Average</h3></figcaption>
      </figure>
    </td>
    <td>
      <figure>
        <a href="https://www.aihalo.dev/images/map.png"><img src="https://www.aihalo.dev/images/map.png" alt="Map"></a>
        <figcaption style="text-align: center;"><h3>Geo Map</h3></figcaption>
      </figure>
    </td>
    <td>
      <figure>
        <a href="https://www.aihalo.dev/images/umap.png"><img src="https://www.aihalo.dev/images/umap.png" alt="UMAP"></a>
        <figcaption style="text-align: center;"><h3>UMAP</h3></figcaption>
      </figure>
    </td>
  </tr>
  <tr>
    <td>
      <figure>
        <a href="https://www.aihalo.dev/images/text.png"><img src="https://www.aihalo.dev/images/text.png" alt="Text"></a>
        <figcaption style="text-align: center;"><h3>Text Plot</h3></figcaption>
      </figure>
    </td>
    <td>
      <figure>
        <a href="https://www.aihalo.dev/images/contour.png"><img src="https://www.aihalo.dev/images/contour.png" alt="Contour"></a>
        <figcaption style="text-align: center;"><h3>Heatmap with Contour</h3></figcaption>
      </figure>
    </td>
    <td>
      <figure>
        <a href="https://www.aihalo.dev/images/hexmap.png"><img src="https://www.aihalo.dev/images/hexmap.png" alt="Hexmap"></a>
        <figcaption style="text-align: center;"><h3>Hexmap</h3></figcaption>
      </figure>
    </td>
  </tr>
  <tr>
    <td>
      <figure>
        <a href="https://www.aihalo.dev/images/isomap.png"><img src="https://www.aihalo.dev/images/isomap.png" alt="IsoMap"></a>
        <figcaption style="text-align: center;"><h3>IsoMap</h3></figcaption>
      </figure>
    </td>
    <td>
      <figure>
        <a href="https://www.aihalo.dev/images/lle.png"><img src="https://www.aihalo.dev/images/lle.png" alt="LLE"></a>
        <figcaption style="text-align: center;"><h3>LLE</h3></figcaption>
      </figure>
    </td>
    <td>
      <figure>
        <a href="https://www.aihalo.dev/gallery/smile-demo-kpca.png"><img src="https://www.aihalo.dev/gallery/smile-demo-kpca-small.png" alt="Kernel PCA"></a>
        <figcaption style="text-align: center;"><h3>Kernel PCA</h3></figcaption>
      </figure>
    </td>
  </tr>
  <tr>
    <td>
      <figure>
        <a href="https://www.aihalo.dev/gallery/smile-demo-ann.png"><img src="https://www.aihalo.dev/gallery/smile-demo-ann-small.png" alt="Neural Network"></a>
        <figcaption style="text-align: center;"><h3>Neural Network</h3></figcaption>
      </figure>
    </td>
    <td>
      <figure>
        <a href="https://www.aihalo.dev/gallery/smile-demo-svm.png"><img src="https://www.aihalo.dev/gallery/smile-demo-svm-small.png" alt="SVM"></a>
        <figcaption style="text-align: center;"><h3>SVM</h3></figcaption>
      </figure>
    </td>
    <td>
      <figure>
        <a href="https://www.aihalo.dev/gallery/smile-demo-agglomerative-clustering.png"><img src="https://www.aihalo.dev/gallery/smile-demo-agglomerative-clustering-small.png" alt="Hierarchical Clustering"></a>
        <figcaption style="text-align: center;"><h3>Hierarchical Clustering</h3></figcaption>
      </figure>
    </td>
  </tr>
  <tr>
    <td>
      <figure>
        <a href="https://www.aihalo.dev/gallery/smile-demo-som.png"><img src="https://www.aihalo.dev/gallery/smile-demo-som-small.png" alt="SOM"></a>
        <figcaption style="text-align: center;"><h3>SOM</h3></figcaption>
      </figure>
    </td>
    <td>
      <figure>
        <a href="https://www.aihalo.dev/gallery/smile-demo-dbscan.png"><img src="https://www.aihalo.dev/gallery/smile-demo-dbscan-small.png" alt="DBSCAN"></a>
        <figcaption style="text-align: center;"><h3>DBSCAN</h3></figcaption>
      </figure>
    </td>
    <td>
      <figure>
        <a href="https://www.aihalo.dev/gallery/smile-demo-neural-gas.png"><img src="https://www.aihalo.dev/gallery/smile-demo-neural-gas-small.png" alt="Neural Gas"></a>
        <figcaption style="text-align: center;"><h3>Neural Gas</h3></figcaption>
      </figure>
    </td>
  </tr>
  <tr>
    <td>
      <figure>
        <a href="https://www.aihalo.dev/gallery/smile-demo-wavelet.png"><img src="https://www.aihalo.dev/gallery/smile-demo-wavelet-small.png" alt="Wavelet"></a>
        <figcaption style="text-align: center;"><h3>Wavelet</h3></figcaption>
      </figure>
    </td>
    <td>
      <figure>
        <a href="https://www.aihalo.dev/gallery/smile-demo-mixture.png"><img src="https://www.aihalo.dev/gallery/smile-demo-mixture-small.png" alt="Mixture"></a>
        <figcaption style="text-align: center;"><h3>Exponential Family Mixture</h3></figcaption>
    </figure>
    </td>
      <td>
      <figure>
        <a href="https://www.aihalo.dev/images/teapot.png"><img src="https://www.aihalo.dev/images/teapot.png" alt="Teapot"></a>
        <figcaption style="text-align: center;"><h3>Teapot Wireframe</h3></figcaption>
      </figure>
    </td>
  </tr>
  <tr>
    <td colspan="3">
      <figure>
        <a href="https://www.aihalo.dev/images/grid-interpolation2d.png"><img src="https://www.aihalo.dev/images/grid-interpolation2d.png" alt="Interpolation"></a>
        <figcaption style="text-align: center;"><h3>Grid Interpolation</h3></figcaption>
      </figure>
    </td>
  </tr>
</table>

# SMILE Serve User Guide

<p align="center">
  <img src="https://github.com/haifengl/smile/blob/master/serve/llama.jpg" width="400"/>
</p>

SMILE Serve is a production-ready inference server built on [Quarkus](https://quarkus.io/)
that brings together three complementary inference capabilities on the JVM:

| Capability | API prefix | Description                                                    |
|---|---|----------------------------------------------------------------|
| **Classic ML** | `/v1/smile` | Serialized SMILE models (`.sml`) — classification, regression, clustering, vector quantization, and anomaly detection |
| **ONNX Runtime** | `/v1/onnx` | Any model in the ONNX open format (`.onnx`)                    |
| **LLM Chat** | `/v1/chat` | Stateless OpenAI-compatible chat completions |
| **Models** | `/v1/models` | OpenAI-compatible list and retrieve for every loaded model — chat, ONNX, and SMILE |
| **Metrics** | `/q/metrics` | Prometheus scrape for classic, ONNX, and LLM models (when built with the optional `metrics-prometheus` plugin in `serve/plugins/`) |

SMILE Serve (`serve/`) is a **pure stateless inference engine** with zero database, zero authentication state, and zero conversation persistence. For the full web/mobile AI app with persistent conversation history, user authentication (Google/Microsoft OAuth & OIDC), multimedia blob storage, and Kirin assistant, run the companion **`smile-chat`** service (`../chat`) alongside `smile-serve` via [`docker-compose.yml`](./docker-compose.yml) or `smile serve --with-chat`.

> **Architecture & API Notes**
> - **Stateless inference engine (`serve/`) vs. stateful web app (`chat/`):** `/v1/smile/*`, `/v1/onnx/*`, `/v1/models/*`, and `/v1/chat/completions` are served statelessly by `smile-serve`. Stateful application endpoints (`/api/v1/auth/*`, `/api/v1/users/*`, `/api/v1/conversations/*`, `/api/v1/media/*`) and `/chat/` live in `smile-chat`, which proxies `/v1/*` to `smile-serve` (or any OpenAI-compatible backend).
> - **Clean model slugs & explicit versioning:** `.sml` model IDs no longer append `-<version>` (for example `iris_random_forest` instead of `iris_random_forest-1`), matching ONNX model IDs. Multiple versions of the same slug can be co-served via `/v1/{smile,onnx}/{slug}/versions/{version}` and `/v1/{smile,onnx}/{slug}/aliases/{alias}` (see [§5.6](#56-model-ids-versions-aliases-and-modelsjson)).

---

## Table of Contents

1. [Quick Start](#1-quick-start)
   - [Run with Docker](#11-run-with-docker)
   - [GPU Build & Run](#12-gpu-build--run)
   - [Test Run a Model](#13-test-run-a-model)
   - [Health and Metrics Endpoints](#14-health-and-metrics-endpoints)
2. [LLM Decode Benchmarks](#2-llm-decode-benchmarks)
   - [DeepSeek-V4.1-Flash](#21-deepseek-v41-flash)
   - [GLM-5.3-Flash](#22-glm-53-flash)
   - [MiniMax-M3.1-Flash](#23-minimax-m31-flash)
   - [Inkling-2-Mini and Inkling-2-Small](#24-inkling-2-mini)
   - [Qwen3.8 27B](#25-qwen38-27b)
   - [Llama 3.1 8B Instruct](#26-llama-31-8b-instruct)
   - [Qwen4-35B-A3B](#27-qwen4-35b-a3b)
3. [Building and Running](#3-building-and-running)
   - [Dev Mode](#31-dev-mode)
   - [Packaging as a JAR](#32-packaging-as-a-jar)
   - [Uber-JAR](#33-uber-jar)
   - [Native Executable](#34-native-executable)
4. [Configuration Reference](#4-configuration-reference)
5. [Classic ML Inference API](#5-classic-ml-inference-api)
   - [Model Format](#51-model-format)
   - [Get Model Metadata](#52-get-model-metadata)
   - [Single Inference (JSON)](#53-single-inference-json)
   - [Streaming Inference (CSV / JSON-lines)](#54-streaming-inference-csv--json-lines)
   - [Online Learning Updates](#55-online-learning-updates)
   - [Model IDs, Versions, Aliases, and `models.json`](#56-model-ids-versions-aliases-and-modelsjson)
   - [Model Health and Metrics](#57-model-health-and-metrics)
   - [Model Lifecycle Control (Reload & Unload)](#58-model-lifecycle-control-reload--unload)
6. [ONNX Inference API](#6-onnx-inference-api)
   - [Model Format](#61-model-format)
   - [Get ONNX Model Info](#62-get-onnx-model-info)
   - [Single Inference (JSON)](#63-single-inference-json)
   - [Streaming Inference](#64-streaming-inference)
   - [Tensor Types and Shape Resolution](#65-tensor-types-and-shape-resolution)
   - [ONNX Model Health and Metrics](#66-onnx-model-health-and-metrics)
   - [ONNX Model Lifecycle Control (Reload & Unload)](#67-onnx-model-lifecycle-control-reload--unload)
7. [LLM Chat API](#7-llm-chat-api)
   - [Supported Models](#71-supported-models)
   - [List models](#72-list-models)
   - [Retrieve model](#73-retrieve-model)
   - [Dynamic Model Loading](#74-dynamic-model-loading)
   - [Chat Completions](#75-chat-completions)
   - [Conversation History API](#76-conversation-history-api)
   - [LLM Serving Metrics](#77-llm-serving-metrics)
8. [Web UI](#8-web-ui)
9. [Database](#9-database)
10. [Testing](#10-testing)

---

## Mistral 5 Flash (research preview)

Point `smile.chat.model` at a directory with the Mistral-format checkpoint and give it 8 GPUs of 80 GB
(`smile.chat.devices=0,1,2,3,4,5,6,7`). Reasoning effort (`low`, `high`, `max`), streaming and tool calls work;
a follow-up turn prefills only what is new; there is no image input yet. A lone request is decoded speculatively with the checkpoint's multi-token
predictor (`smile.chat.speculative=false` turns it off) at 48-77 tok/s; concurrent requests are batched (4 total
85-95 tok/s). Mistral recommends temperature 1.0 with `min_p` 0.005. Use is limited by the Mistral 5 licence; see `deep/LLM.md`.

## Speech to Text

Set `smile.asr.model` to a Whisper large-v3 checkpoint directory or Hugging Face repository id to serve
`POST /v1/audio/transcriptions`, compatible with the OpenAI API. It runs on one GPU (`smile.asr.device`) in float16.

```sh
curl http://localhost:8080/v1/audio/transcriptions -F model=openai/whisper-large-v3 -F file=@speech.wav
```

| Field | Values |
|---|---|
| `file` | required. **WAV only** (PCM or float, any rate and channels); up to 25 MB and 30 minutes |
| `model` | required; the served model |
| `language` | ISO 639 code; detected if absent |
| `prompt` | earlier text or words to expect |
| `response_format` | `json` (default), `text`, `verbose_json`, `srt`, `vtt` |
| `temperature` | only `0` |
| `stream` | `true` sends `transcript.text.delta` and `transcript.text.done` events; only with `json` |
| `timestamp_granularities[]` | `segment`, with `verbose_json` |

Requests that arrive while the model is busy are then transcribed together, up to `smile.asr.max-batch-size` (8) 30-second
chunks, the oldest first and then any that fit in the room left; a streaming request is transcribed alone. Up to `smile.asr.max-pending` (32) requests are admitted and more get
429. A recording over 30 seconds is cut at quiet points. A decode stuck repeating a phrase is retried, except when streaming, where the
text has already been sent. Silence may produce invented text. In `verbose_json`, `language` is the ISO 639 code.
`/v1/audio/translations` and word timestamps are not supported.

## Embeddings

Set `smile.embedding.model` to an [EmbeddingGemma 2](https://huggingface.co/google/embeddinggemma-2) checkpoint
directory or Hugging Face repository id to serve `POST /v1/embeddings`, compatible with the OpenAI API. Only text is
supported. It runs on one GPU (`smile.embedding.device`) in bfloat16; float16 overflows with this model. Read the
model's licence before using it.

```sh
curl http://localhost:8080/v1/embeddings -H 'Content-Type: application/json' \
  -d '{"model": "google/embeddinggemma-2", "input": "how do heat pumps work?", "prompt_name": "query"}'
```

| Field | Values |
|---|---|
| `input` | required: a string, an array of strings, an array of token ids or an array of such arrays; up to 2048 items |
| `model` | required; the served model |
| `dimensions` | `128`, `256`, `512` or `768` (default); a shorter vector is cut and normalized again |
| `encoding_format` | `float` (default) or `base64` (little-endian float32) |
| `prompt_name` | extension: put a prompt of the model before each text, such as `query` or `document` |

The model was trained with prompts, and the OpenAI API cannot say whether a text is a query or a document. The server
adds none by default: pass `prompt_name`, or write the prompt into the text. An input over 8192 tokens
(`smile.embedding.max-input-tokens`) gets 400 and is never cut; all inputs of a request may have up to 300,000 tokens.

One thread runs the model. It takes inputs of waiting requests up to `smile.embedding.max-batch-tokens` (16384) a
round, so that a short request does not wait for a long one to finish. Up to `smile.embedding.max-pending` (64)
requests are admitted and more get 429. GPU memory is kept after use and grows with the longest input seen: about
17 GB after inputs of 8192 tokens. Lower `max-input-tokens` and `max-batch-tokens` to share a GPU with a chat model.

## Reranking

Set `smile.rerank.model` to a [Qwen3-Reranker](https://huggingface.co/Qwen/Qwen3-Reranker-0.6B) checkpoint (`0.6B`,
`4B` or `8B`) directory or Hugging Face repository id to serve Jina's `POST /v1/rerank` and Cohere's
`POST /v2/rerank`. Each document is scored against the query by itself; the score is the probability, 0 to 1, that the
model answers "yes" to whether it meets the query. It runs on one GPU (`smile.rerank.device`) in bfloat16. The
checkpoint needs `1_LogitScore/config.json`, which also tells it apart from a `Qwen3` chat model.

```sh
curl http://localhost:8080/v1/rerank -H 'Content-Type: application/json' -d '{
  "query": "What is the capital of China?",
  "documents": ["Paris is the capital of France.", "The capital of China is Beijing."],
  "top_n": 1
}'
```

| Field | `/v1/rerank` (Jina) | `/v2/rerank` (Cohere) |
|---|---|---|
| `query`, `documents` | required; a document is a string or `{"text": ...}`, at most 1,000 | the same, strings only |
| `top_n` | default: all | the same |
| `model` | optional; if given it must be the served model | the same |
| `instruction` | what relevance means; default: web search | the same |
| Tokens of one document | `max_doc_length`, 1 to 8,192 (default 8,192) | `max_tokens_per_doc` (default 4,096) |
| `return_documents` | default `true` | not accepted |
| Response | `model`, `results`, `usage.total_tokens` | `id`, `results`, `meta.tokens` |

Results are sorted from the highest score; `index` is the position in the request. `priority`, `cache_salt`,
`request_id` and `user` are accepted and ignored, any other field gets 400. A document that does not fit in a read of
`smile.rerank.max-input-tokens` (8,192, at most 40,960) with the query is cut at its end. A request whose reads have
more than 1,048,576 tokens in total (`max-request-tokens`) gets 400. The documents of a request share forward passes
(`max-batch-tokens`, 16,384); requests run one at a time, up to `max-pending` (64) are admitted and more get 429.

Measured on one A100 40GB (time of one request; tokens are those of all its reads):

| Request | `0.6B` | `4B` | `8B` |
|---|---|---|---|
| 10 documents, 1,800 tokens | 29 ms | 103 ms | 159 ms |
| 100 documents, 18,000 tokens | 0.24 s | 0.91 s | 1.5 s |
| 100 documents, 58,000 tokens | 0.76 s | 2.9 s | 4.6 s |
| 1,000 documents, 186,000 tokens | 2.3 s | 9.1 s | 15 s |
| 100 documents, 208,000 tokens | 3.0 s | 11 s | 17 s |
| Requests/s of 10 documents (1,800 tokens) | 35 | 10 | 6.3 |
| GPU memory: loaded / after these | 1.6 / 2.8 GB | 8.2 / 11 GB | 16 / 18 GB |

## Decisions

Set `smile.decision.model` to an
[NVIDIA Nemotron 3.5 Decision 8B](https://huggingface.co/nvidia/NVIDIA-Nemotron-3.5-Decision-8B-BF16) checkpoint
directory or Hugging Face repository id to serve `POST /v1/systemone`, the System One API of TypeSafe. A request
gives a `state` and named `questions`; the answer is a probability for every allowed answer. No text is generated. It
runs on one GPU (`smile.decision.device`) in bfloat16. Read the model's licences before using it.

```sh
curl http://localhost:8080/v1/systemone -H 'Content-Type: application/json' -d '{
  "state": "Cabinet 4 has been down since 09:00 and no traffic flows.",
  "questions": {
    "team": {"type": "choice", "instructions": "Who should handle this?",
             "criteria": {"billing": "invoices and refunds", "operations": "outages and hardware"}},
    "urgent": {"type": "noul", "instructions": "Is the customer blocked?"},
    "severity": {"type": "score", "instructions": "How severe?", "criteria": ["cosmetic", "degraded", "outage"]}
  }
}'
```

| Field | Values |
|---|---|
| `state` | required: a string, an object or an array |
| `questions` | required: 1 to 512 questions by name. `type` is `choice` (`criteria`: names and descriptions, up to 256), `noul` (optional `criteria.true` and `criteria.false`) or `score` (`criteria`: 2 to 256 levels) |
| `model` | optional; if given it must be the served model |
| `read_kwargs` | `{"decision_attention_layout": ...}`, see below |
| `priority`, `cache_salt`, `request_id` | accepted and ignored |

`images`, `audio`, `videos`, a top-level `instructions` and any other field get 400. `box` questions are not
supported. Probabilities are not calibrated.

| Layout (`smile.decision.attention-layout`) | Reads | Effect |
|---|---|---|
| `state_sees_own_question` (default) | one per question | the state is read again for every question |
| `state_sees_no_questions` | one per request | the state is read once: much faster with several questions on a long state, and answers can differ |

A read (the state and one question) over 32,768 tokens (`smile.decision.max-input-tokens`, at most 131,072) gets 400,
as does a request whose reads have more than 1,048,576 tokens in total (`max-request-tokens`). Nothing is cut.
Requests run one at a time in the order of arrival, so requests are not batched with each other; up to
`smile.decision.max-pending` (64) are admitted and more get 429.

Measured on one A100 40GB (state plus question tokens; time of one request):

| Request | `state_sees_own_question` | `state_sees_no_questions` |
|---|---|---|
| 1 question, 150 tokens | 48 ms | 40 ms |
| 8 questions, state of about 150 tokens | 138 ms | 100 ms |
| 8 questions, state of about 1,100 tokens | 0.81 s | 0.22 s |
| 8 questions, state of about 4,500 tokens | 3.4 s | 0.64 s |
| 8 questions, state of about 18,000 tokens | 19.5 s | 3.0 s |
| 1 question, state of about 37,000 tokens | 7.7 s | 7.7 s |

The attention of a read grows with the square of its length. The GPU holds 16.8 GB once loaded and 21 GB after a read
of 32,000 tokens (31 GB after reads of 59,000). Short requests run at about 26 a second.

## OCR

[MiniCPM-OCR 1.0](https://huggingface.co/openbmb/MiniCPM-OCR-1.0) reads the text of an image through the chat API. Set
`smile.chat.model` to a checkpoint directory or to the repository id; SMILE is checked with revision
`883ca368d17335b9ce5aa6fef4d000ef0684fcaa`. It runs on one GPU in bfloat16. Read the model's licence before using it.

```sh
curl http://localhost:8080/v1/chat/completions -H 'Content-Type: application/json' -d @- <<EOF
{"model": "openbmb/MiniCPM-OCR-1.0", "temperature": 0, "max_tokens": 2048, "messages": [{"role": "user", "content": [
  {"type": "image_url", "image_url": {"url": "data:image/png;base64,$(base64 < page.png | tr -d '\n')"}},
  {"type": "text", "text": "Text Recognition:"}]}]}
EOF
```

The text of the message selects the task:

| Text | Result |
|---|---|
| `Text Recognition:` | the text in reading order, as markdown |
| `Table Recognition:` | a table in OTSL (`<fcel>`, `<nl>`, ...) |
| `Formula Recognition:` | LaTeX |
| `Chart Recognition:` | the data of a chart as a table |
| `OCR:`, `Seal Recognition:`, `Spotting:` | further tasks of the model |

- Use `temperature` 0.
- `finish_reason` `length` means that the text is cut off. Raise `max_tokens` (and `smile.chat.max-seq-len`) for dense
  pages. A model may also repeat a phrase until it reaches the limit.
- Images must be `data:` URLs (PNG, JPEG and the other formats of Java ImageIO), up to 64 million pixels and an aspect
  ratio of 200. A large image is cut into slices. A request body may have up to 27 MB
  (`quarkus.http.limits.max-body-size`). `smile.serve.allow-remote-media` and `smile.serve.allow-local-media`
  allow `http(s)` and file URLs; enable them only if every client is trusted.
- Tools, audio and video are rejected.
- This is page and region recognition. There is no layout detection, PDF input or document assembly: render the pages
  of a document to images and send one request each.

## 1. Quick Start

### 1.1 Run with Docker

The fastest way to run SMILE Serve is via the pre-built Docker image.
Mount a local directory containing your model files and map the port:

```shell
docker run -it \
  -v /path/to/model/folder:/model \
  -p 8888:8080 \
  ghcr.io/haifengl/smile-serve:latest
```

The service starts on port 8080 inside the container (mapped to 8888 on the host).
Place your `.sml` and `.onnx` model files in `/path/to/model/folder`; they are
discovered automatically at startup.

#### Local AI Turnkey Stack (`docker-compose.yml`)

To launch the full Local AI stack (stateless `smile-serve-gpu` + stateful `smile-chat` with `/chat/`, `/infer/`, conversation history, OAuth/OIDC, attachments, and Kirin):

```shell
# Default embedded H2 database in ./data
docker compose up -d

# Departmental PostgreSQL mode (SMILE_CHAT_TAG selects the prod-baked chat image)
CHAT_DB_PROFILE=prod SMILE_CHAT_TAG=latest-postgres SMILE_DB_PASSWORD=change-me docker compose --profile postgres up -d
```

#### Image flavors

The release workflow publishes five container repositories to the GitHub Container Registry under
`ghcr.io/haifengl/`, each tagged with `latest` and semantic versions (e.g. `7.5.0`):

| Repository | Image | Role | Web UI | Size |
|---|---|---|---|---|
| `smile-serve-micro` | GraalVM native executable, CPU | Stateless `.sml` & `.onnx` inference | `/` (`serve-infer`: `.sml`/`.onnx` only) | ~0.2 GB |
| `smile-serve-native` | GraalVM native executable, CPU | Stateless `.sml`, `.onnx`, & ONNX GenAI | `/` (`serve-infer`: `.sml`/`.onnx` only) | ~0.35 GB |
| `smile-serve` | JVM (OpenJDK 25), CPU | Stateless `.sml`, `.onnx`, & ONNX GenAI | `/` (`serve-jvm`: `.sml`/`.onnx` + stateless chat box) | ~0.55 GB |
| `smile-serve-gpu` | JVM, NVIDIA CUDA 13.4 + LibTorch + FlashInfer | Unified stateless GPU inference (Local AI & Cluster) | None (pure API `/v1/*`) | ~8.8 GB |
| `smile-chat` | JVM (OpenJDK 25), CPU | Stateful Web/Mobile AI app (auth, blobs, Kirin); `-postgres` tags carry the PostgreSQL binding (db-kind is build-time fixed) | `/chat/` (LLMs + Kirin) & `/infer/` (`.sml`/`.onnx`) | ~0.25 GB |

All four `smile-serve*` flavors are 100% stateless (zero Hibernate/JDBC/auth/blob dependencies) and expose `/v1/*` and `/q/health` (plus `/q/metrics` when built with `metrics-prometheus`). Put `smile-serve` behind `smile-chat`, an API gateway, or a reverse proxy when exposing inference endpoints over a network.
models (a random forest, LDA and a small ONNX model), after startup had settled; your numbers depend on your models.

| | `smile-serve-micro` | `smile-serve-native` | `smile-serve` (JVM) | `smile-serve-gpu` |
|---|---|---|---|---|
| Startup (no chat model) | 0.4 s | 0.5 s | 3.4 s | 3.3 s |
| Idle memory | ~80 MiB | ~115 MiB | ~600 MiB | |
| With a chat model loaded | n/a | 8 s, 3 GiB (Phi-4-mini, 4.6 GB package) | 11 s, 3.5 GiB (same) | 15 s, ~34 GiB of GPU memory (Llama-3.1-8B-Instruct, BF16, one GPU) |
| S3 blob storage plugin | no | no | no | yes |
| Platforms | `linux/amd64`, `linux/arm64` | `linux/amd64`, `linux/arm64` | `linux/amd64`, `linux/arm64` | NVIDIA GPU, driver for CUDA 13.4, NVIDIA Container Toolkit (`linux/amd64` only) |
| Native CPU baseline | x86-64-v3 (AVX2) on amd64; armv8-a on arm64 | same | any x86-64 or arm64 CPU | — |

**`smile-serve-micro`: inference only.** The smallest and fastest to start. It serves SMILE and ONNX models and the
inference pages of the web UI; there is no chat, no user accounts or conversation history, and no database, so the
chat and user endpoints return 404 (and loading a chat model returns 503). Best for resource-constrained or latency-sensitive deployments: edge devices,
sidecars, serverless or scale-to-zero platforms, and fleets of many small replicas.

**`smile-serve-native`: the full feature set on CPU, as a native executable.** Adds user accounts, conversation storage
(H2) and CPU chat, with about 5x less memory than the JVM image and sub-second startup (before a chat model loads). Chat on CPU serves pre-converted ONNX Runtime GenAI packages only, for example
`-e SMILE_CHAT_MODEL=microsoft/Phi-4-mini-instruct-onnx`; Llama and Qwen checkpoints need the GPU image. Best for a small single-node deployment with the web UI,
and for CPU-only machines.

**`smile-serve`: the JVM image.** The same features as `smile-serve-native` on a conventional JVM: JIT-compiled, runs on any
x86-64 or arm64 CPU, usable with the usual JVM tooling. It uses far more memory (it sizes its heap to 80% of the container limit,
so set a memory limit) and takes a few seconds to start. It is the image to pick for small ONNX Runtime GenAI models on
CPU, for example embeddings, when the CPU does not support the native executables or you prefer a JVM deployment.

**`smile-serve-gpu`: LLM serving on NVIDIA GPUs.** Runs the LibTorch/CUDA engine for Llama and Qwen checkpoints with CUDA
graphs, FlashInfer attention and tensor parallelism, plus everything the JVM image does. It needs an NVIDIA GPU, a driver
that supports CUDA 13.4 and the NVIDIA Container Toolkit (`docker run --gpus all`). GPU memory is set by the model: for
example Qwen 27B in BF16 needs two 40 GB GPUs. The image is large (about 8.8 GB) and startup is dominated by loading the
model. The engine itself is stateless; when your deployment stores conversation history in PostgreSQL, run
`ghcr.io/haifengl/smile-chat:latest-postgres` (the chat image with the prod database binding) in front of it — see
[§1.1](#11-run-with-docker). See [§1.2](#12-gpu-build--run).

Notes for the CPU images: `smile-serve`, `smile-serve-native` and `smile-serve-micro` are published for both
`linux/amd64` and `linux/arm64`; `smile-serve-gpu` is `linux/amd64` only. On amd64 the native executables
are compiled for x86-64-v3 (AVX2), so they do not run on CPUs without AVX2 (before Intel Haswell,
2013); use the JVM image there. On arm64 they target the armv8-a baseline and run on any 64-bit ARM
Linux CPU with glibc. To build one architecture directly, pass `--platform` (and, for the native
images, run the build on a machine of that architecture, since GraalVM does not cross-compile).

### 1.2 GPU Build & Run

Build the JVM+GPU image from source and run it. Decode CUDA graphs and FlashInfer attention are on by default
(`SMILE_DECODE_CUDA_GRAPH=0` turns the graphs off).
To enable Google login, add `-Dsmile.auth.google.client-id=...
-Dsmile.auth.google.client-secret=... -Dsmile.auth.google.redirect-uri=...` to
`JAVA_OPTS_APPEND` yourself (see [§7.6](#authentication)); keep those values
out of shell history / `docker inspect` by sourcing them from environment
variables rather than inlining literals.

```shell
sudo docker build -f serve/src/main/docker/Dockerfile.gpu -t quarkus/smile-serve-gpu .
sudo docker run -i --rm --gpus all -p 8888:8080 \
  -e JAVA_OPTS_APPEND="-Dsmile.chat.model=Qwen/Qwen3.8-27B -Dsmile.chat.devices=0 -Dsmile.chat.max-batch-size=48 -XX:ErrorFile=/model/hs_err_%p.log" \
  -u root -v "/llm/model":/model quarkus/smile-serve-gpu
```

> **Database Profile & Dependencies:**
> The image builds the Quarkus app inside Docker with the `local` profile by
> default (`--build-arg QUARKUS_PROFILE=local`), which configures it to use an
> embedded H2 database (`jdbc:h2:file:/model/smile_serve`), minimizing runtime
> dependencies by storing conversation history directly inside the mounted model
> directory. This is best for personal, local development, or standalone testing.
>
> If you want to build an image for production usage, pass
> `--build-arg QUARKUS_PROFILE=prod`. Under the `prod` profile, `SMILE Serve` will use
> `PostgreSQL`, which requires running an additional `PostgreSQL` container.

Debug variant (adds `CUDA_LAUNCH_BLOCKING=1` for synchronous CUDA error
reporting; slower, use only when diagnosing a CUDA graph issue):

```shell
sudo docker run -i --rm --gpus all -p 8888:8080 \
  -e CUDA_LAUNCH_BLOCKING=1 \
  -e JAVA_OPTS_APPEND="-Dsmile.chat.model=Qwen/Qwen3.8-27B -Dsmile.chat.devices=0 -Dsmile.chat.max-batch-size=48 -XX:ErrorFile=/model/hs_err_%p.log" \
  -u root -v "/llm/model":/model quarkus/smile-serve-gpu
```

#### Running with PostgreSQL in Kubernetes

When deploying in production with `"-Dquarkus.profile=prod"`, you can run
`smile-serve` and `postgresql` together in a single Kubernetes Pod so they
share the network namespace (`localhost`):

```yaml
apiVersion: v1
kind: Pod
metadata:
  name: smile-serve
  labels:
    app: smile-serve
spec:
  containers:
    - name: smile-serve
      image: quarkus/smile-serve-gpu:latest
      ports:
        - containerPort: 8080
          name: http
      env:
        - name: SMILE_DB_HOST
          value: "localhost"
        - name: SMILE_DB_PORT
          value: "5432"
        - name: SMILE_DB_NAME
          value: "smile_serve"
        - name: SMILE_DB_USER
          value: "smile"
        - name: SMILE_DB_PASSWORD
          valueFrom:
            secretKeyRef:
              name: smile-db-secret
              key: password
        - name: JAVA_OPTS_APPEND
          value: >-
            -Dsmile.chat.model=Qwen/Qwen3.8-27B
            -Dsmile.chat.devices=0
            -Dsmile.chat.max-batch-size=16
            -Dquarkus.log.level=INFO
      livenessProbe:
        httpGet:
          path: /q/health/live
          port: 8080
        initialDelaySeconds: 15
        periodSeconds: 10
      readinessProbe:
        httpGet:
          path: /q/health/ready
          port: 8080
        initialDelaySeconds: 15
        periodSeconds: 10
      resources:
        limits:
          nvidia.com/gpu: "1"
      volumeMounts:
        - name: model-storage
          mountPath: /model

    - name: postgresql
      image: postgres:17-alpine
      ports:
        - containerPort: 5432
          name: postgres
      env:
        - name: POSTGRES_DB
          value: "smile_serve"
        - name: POSTGRES_USER
          value: "smile"
        - name: POSTGRES_PASSWORD
          valueFrom:
            secretKeyRef:
              name: smile-db-secret
              key: password
      resources:
        requests:
          cpu: "250m"
          memory: "512Mi"
        limits:
          cpu: "1"
          memory: "2Gi"
      volumeMounts:
        - name: postgres-data
          mountPath: /var/lib/postgresql/data

  volumes:
    - name: model-storage
      persistentVolumeClaim:
        claimName: smile-model-pvc
    - name: postgres-data
      persistentVolumeClaim:
        claimName: smile-postgres-pvc
```

### 1.3 Test Run a Model

You can quickly test run a model in development mode using the Gradle wrapper:

```shell
./gradlew :serve:quarkusDev "-Dsmile.chat.model=microsoft/Phi-4-mini-instruct-onnx"
```

The service starts in dev mode on port 8888 (with live reload enabled and the
Quarkus Dev UI accessible at <http://localhost:8888/q/dev/>).

Refer to [deep/README.md](../deep/README.md#prerequisites--dependencies) for how
to setup Prerequisites & Dependencies. For this example, you should have ONNX
Runtime and ONNX-GENAI native libraries installed and configured; see
[deep/ONNX_GENAI.md](../deep/ONNX_GENAI.md) for details.

### 1.4 Health and Metrics Endpoints

Operational endpoints follow the Quarkus `/q/` convention, separate from the
inference API under `/v1` and the application/UI API under `/api/v1`. Health probes are provided by SmallRye Health;
Prometheus metrics (`/q/metrics`) are exposed when a metrics plugin (such as
`metrics-prometheus`) is included in `serve/plugins/`.

**Health** (SmallRye Health / MicroProfile Health):

```
GET /q/health          # aggregate of all checks
GET /q/health/live     # liveness  — process is up
GET /q/health/ready    # readiness — ready to serve requests
GET /q/health/started  # startup   — application has started
```

**Example:**

```shell
curl http://localhost:8080/q/health
```

```json
{
  "status": "UP",
  "checks": [
    { "name": "smile-serve-liveness", "status": "UP" },
    { "name": "smile-serve-readiness", "status": "UP",
      "data": { "smile_models": 1, "onnx_models": 1 } }
  ]
}
```

The liveness check never touches model state, so a failed model load does not
trigger a container restart. The readiness check reports DOWN (HTTP 503) until
at least one model is active, and reports the loaded and active model counts.
In dynamic-load mode (`smile.serve.allow-empty=true`) it reports UP with an empty
catalog so clients can reach the load endpoint. Use `/q/health/live` for Kubernetes `livenessProbe` and
`/q/health/ready` for `readinessProbe`.

**Metrics** (Prometheus text format, via optional metrics plugin):

```
GET /q/metrics
```

A single scrape target covers every model — classic SMILE, ONNX, and LLM — so
DevOps does not need per-model URLs. See
[§5.7](#57-model-health-and-metrics) and [§6.6](#66-onnx-model-health-and-metrics)
for the per-model series, and [§7](#7-llm-chat-api) for the LLM series.

---

## 2. LLM Decode Benchmarks

Steady-state continuous-batching decode on NVIDIA A100 with FlashInfer,
`smile.chat.max-batch-size=48`, `max_tokens: 512`, greedy sampling
(`temperature: 0`), and a uniform decode cohort
(`smile.chat.admit-coalesce-ms=50` for parallel load tests). **Step** is
engine decode-step throughput (`batch / step_ms`); **aggregate** is
`AggregateTokenThroughput` over a ~3 s window (includes streaming / logging
overhead).

### 2.1 DeepSeek-V4.1-Flash

DeepSeek-V4.1-Flash (a 475 GB checkpoint: MoE with 384 routed experts, Hyper-Connections, Engram memory and compressed-KV attention) runs on 8 A100 80 GB in
one JVM, one thread per GPU: routed experts (MXFP4, Marlin) are split over the GPUs, attention and the dense layers are replicated.
The checkpoint ships a draft head under `mtp.*` (DSpark: three window-attention stages with their own 128-expert MoE, a Markov head
that conditions each drafted token on the previous one, and a confidence head). It drafts 5 tokens per round from the main
model's hidden states; the target verifies them in one CUDA-graph pass and keeps the longest prefix that matches, plus one token
of its own, so the output distribution is unchanged (greedy output can differ from plain decoding only at bf16 near-ties, and
two runs of the same prompt differ in the same way: the reductions are not deterministic). Sampled requests (temperature,
top-p) use speculative sampling against the draft. Speculation is on by default when the checkpoint has the `mtp.*` tensors
(`smile.chat.speculative=false` or `SMILE_DS_DRAFT=0` turns it off; either also skips loading the head, which would otherwise cost about 9 GB on its GPU).

The draft's routed experts are 91 % of its weights (6.7 of 7.4 GiB in DeepSeek-V4.1-Flash-1017), so by default they are sharded over the GPUs like the main model's:
every rank holds its share of the experts plus the small replicated attention and Markov head (about 1.5 GB per GPU instead of 9 GB on one), and the ranks run the draft
pass together, with the experts' outputs all-reduced. All eight GPUs then carry the same load (71.8 GB each after a benchmark on 8x A100 80 GB, against 78.4 GB on the
GPU that hosted a whole draft). The all-reduces cost a little speed: 88.8 tok/s decode for one request against 92.6 tok/s with the whole draft on one GPU (4 % slower;
the mean of 12 prompts in two launches each, 87.8 and 89.7 against 93.2 and 91.9), and 40 tok/s without speculation (four prompts, one run). The gap sits in the
prompts that speculate best (code 100 against 123 tok/s, math 102 against 111); the other ten agree within about 3 %. To trade the memory for that speed, pin the draft
to one GPU with `smile.chat.dspark.device=<id>` (a rank of `smile.chat.devices` or an external GPU outside them); it is then hosted whole on that device.

Setup: 8x A100 80 GB, `smile.chat.max-batch-size=32`, `max-seq-len=8192`, default sampling, short prompts ("Explain X briefly."),
128 new tokens per request, all requests started together, through the HTTP API (non-streaming; prefill, request handling and
JSON included). Warm: the second of two passes, after the Engram tables are mapped (about 4 minutes after start). Aggregate
tok/s over the whole run; no errors in any run.

| Concurrent requests | Plain decode | DSpark | Speedup | Latency p50 (DSpark) |
|---|---|---|---|---|
| 1 | 39.9 tok/s | **92.8 tok/s** | 2.33x | 1.4 s |
| 4 | 137 tok/s | **242 tok/s** | 1.77x | 1.8 s |
| 8 | 258 tok/s | **415 tok/s** | 1.61x | 2.1 s |
| 16 | 447 tok/s | **652 tok/s** | 1.46x | 2.8 s |
| 32 | 745 tok/s | **888 tok/s** | 1.19x | 4.1 s |

Tokens per verify step (including the one the model adds itself) depend on the text: prose 1.9-2.8, code 3.6-4.5, JSON and other
structured output 5.7-6.0 (up to the 6 of a full block). The service lets up to 32 requests speculate at once
(`smile.chat.speculative-max-concurrency`, default `0` = 32 for DeepSeek); the rest use batched plain decode.

How the time splits (one request, 8 GPUs): a round is about 36 ms, of which the draft takes 5 ms (a CUDA graph), the verify pass 29 ms
(the same graph machinery as a plain decode step, which takes 24 ms for one token) and the host-side accept and commit 2 ms.
Verifying a block of 6 rows therefore costs little more than one row at small batch; at 32 requests the verify pass is about 58 ms
for about 116 rows, and the number of drafts verified per sequence is chosen from the confidence head (its output is calibrated: the
hit rate of a draft position given the earlier ones were accepted follows `sigmoid(confidence)`) so that the rows that fill a graph
bucket are the most probable ones. `SMILE_DS_SPEC_DYNAMIC=0` verifies the full block instead.

Plain decode, for reference (the whole step is one CUDA graph per GPU; 128 sequences is the largest graph): step time
24 ms for 1 sequence, 27 ms for 4, 28 ms for 16 and 31 ms for 32 (larger batches were not re-measured).
Prefill of one prompt: 99 ms for 16 tokens, 351 ms for 1024, 621 ms for 2048, 1165 ms for 4096 (3.3-3.5k prompt tokens/s); waiting
prompts are prefilled together (32 short prompts in about 0.6 s instead of 3-5 s one by one).

The attention over the selected keys (64 query heads sharing one KV head, window plus top-512 compressed positions) runs on tensor
cores from 8 query rows up: one block per row and 32 heads keeps the queries in registers and reads each key row once for scores and
values, so the sparse attention is 150 ms of a 4096-token prompt (about 300 ms with gather + GEMM) and 1.6 ms of a 32-sequence decode
step (13 ms with the per-head kernel). The memory-bound prefill kernels (hyper-connection pre/post, activation fake-quantisation, rope,
swiglu) move eight values per thread. `SMILE_DS_ATTN_TC=0` and `SMILE_DS_VEC=0` select the earlier kernels.

Start-up and memory: loading the checkpoint (475 GB) takes about 4 minutes; a background thread then reads the two 94 GB Engram
tables into the page cache and maps them into the process (about 3 minutes, `SMILE_DS_ENGRAM_PREFETCH=0` skips it; the first requests
are slower until it finishes, and the host needs about 190 GB of free page cache for the tables). About 47 GB of each 80 GB GPU
is in use after loading; CUDA graphs add 0.1-1.5 GB each (captured on first use of a batch size or row count, 0.3-3 s). Other switches: `SMILE_DS_GRAPH=0` (eager decode, much slower), `SMILE_FUSED_OPS=0`, `SMILE_DS_ATTN_GEMM=0`
(per-head attention kernels in prefill), `SMILE_DS_MAX_GRAPH_BATCH` (largest decode graph, default 128).

### 2.2 GLM-5.3-Flash

GLM-5.3-Flash (a 321B FP8 checkpoint: hybrid Kimi-Delta-Attention (KDA) and sparse-MLA layers with a top-k indexer, hyper-connections
(mHC), a MoE with 288 routed experts and a shared expert, a vision tower and an MTP layer) runs on 8 A100 80 GB in one
JVM, one thread per GPU: attention and dense weights are tensor-parallel, the routed experts are split over the GPUs (TP8 + EP8) and
run as weight-only FP8 with the Marlin MoE kernel (no FP8 tensor cores needed). Decode, the speculative verify window and the MTP
draft are CUDA graphs. Loading takes about 55 s and leaves about 37.7 GB free on each GPU for the KV caches and snapshots.
The model is served under the id it was loaded with: `zai-org/GLM-5.3-Flash` for `smile.chat.model=zai-org/GLM-5.3-Flash` (downloaded on first start, 62 shards,
285 GiB), or the directory name for a local checkout (`smile.chat.served-model-name` overrides it).

Decode, through the HTTP API (8x A100 80 GB, `smile.chat.max-batch-size=32`, temperature 0.6, 256-token essays, all requests
started together, warm graphs; aggregate tok/s with prefill and request handling included):

| Concurrent requests | Plain decode | MTP speculation (3 drafts) | Speedup |
|---|---|---|---|
| 1 | 66 tok/s | **95 tok/s** | 1.44x |
| 8 | 325 tok/s | **475 tok/s** | 1.46x |
| 16 | 519 tok/s | **681 tok/s** | 1.31x |
| 32 | 787 tok/s | **906 tok/s** | 1.15x |

A plain decode step takes 13.6 ms for one sequence, 19.1 ms for 8 and 25.6 ms for 32. Speculation uses the checkpoint's MTP layer:
it drafts 3 tokens per round, the target verifies them in one CUDA-graph window and keeps the longest matching prefix, so the output
distribution is unchanged (greedy output can differ from plain decoding at bf16 near-ties). It is **on by default**: the MTP layer is
loaded unless `smile.chat.speculative=false` (or `SMILE_GLM_MTP=0`, `-Dsmile.glm.speculative=false`), which also frees its memory
(`smile.chat.speculative-tokens` sets the drafts, default 3). Up to 32 requests speculate at once; the graphs are captured at start-up.

The latent KV cache is bf16 up to `smile.chat.max-seq-len=262144` and **fp8 above it** (528 bytes per token and layer instead of 1024,
46 % less; the logged line "GLM latent KV cache: fp8" confirms it). `SMILE_GLM_KV_FP8=1` / `-Dsmile.glm.kv.fp8=true` force it on,
`=0` / `false` off. The A100 has no fp8 hardware, so every read of an fp8 row costs a few extra instructions: with the cheap conversion in
the kernels, fp8 prefills 17 % slower than bf16 (8.2 / 18.6 s against 7.0 / 15.7 s for 28k / 98k-token prompts) and decodes 6 % slower
(17 against 16 ms per token) on 8 x A100-80GB, for 46 % less cache memory, which only matters for very long contexts (it was 24 ms and
10.0 / 23.8 s with the library's software conversion). Quality was checked with fp8 against bf16 (both with MTP): the HTTP suite passes (14/14),
needle-in-a-haystack 12/12 up to 99k tokens, and the answers to the nine test prompts (English, Chinese, code, summaries, retrieval) are
equally correct but not token-identical (greedy output flips at bf16 near-ties, as between two bf16 runs). With MTP, 8 slots, 131,072 tokens
and the fp8 cache: 101 / 302 / 470 tok/s for 1 / 4 / 8 concurrent requests.

Prefill and long context (same machine):

| | |
|---|---|
| 2048-token chunk at 32k context | **321 ms** (about 6.4k prompt tok/s; 620 ms before the prefill kernels below) |
| 115k-token prompt through HTTP | **10.8 s** (73 s before) |
| Needle-in-a-haystack, 12 positions up to 115k tokens | 12/12 retrieved |
| Image prompt (7,951 tokens), first request | about 11 s (fp32 vision tower about 7 s, CPU decode and resize about 1 s) |
| Same image, another question | 2.6 s |
| Same image and question | 1.8 s |

The prefill speed comes from a tensor-core single-pass kernel for the sparse latent attention (7.6 -> 3.2 ms per layer), a two-kernel
KDA prep and scan, a bf16x3 tensor-core GEMM for the router and hyper-connection projections (fp32 accuracy), and a fused MoE
top-k combine. A 524k-token prompt also completes (348 s, measured before these kernels). With fp8 KV, 2 slots and `smile.chat.max-seq-len=1048576`, an 862k-token
prompt completes in 322 s (2.7k prompt tok/s, 67.5 GB used per GPU) and the model finds the needle in it.
GLM always thinks: the checkpoint's chat template has only a reasoning-effort line (`reasoning_effort` low/high, default max) and no thinking
switch, so `thinking: disabled` is ignored. `reasoning_content` of earlier assistant messages is used for the prompt like the template does.
A CUDA out of memory (a very large prefill chunk or too many long requests) fails only that request with HTTP 503 and releases the cached
GPU memory; other requests are not affected (checked: `smile.chat.prefill-token-budget=200000` with a 150k-token prompt, short requests before and after answer).
Prefix reuse keeps whole-request snapshots per GPU (KDA state plus the sparse-attention caches, `-Dsmile.glm.prefix.cache.mb`,
default 4096; `-Dsmile.glm.prefix.min.tokens`, default 512); the KDA state cannot be rewound, so a prompt resumes from the longest
stored snapshot that is a prefix of it. Image prompts take part: the cache key replaces each image by an id derived from its pixels,
and every GPU keeps an LRU of encoded images, so a follow-up turn skips the vision tower.

Fidelity against an fp32 Hugging Face reference: 98-99.8 % on short prompts (two runs of the same code differ by 97.7-99.8 %) and
99.5-99.7 % on long ones; the HTTP suite (plain and multi-turn chat, tools with a tool-result round trip, streaming, 16 concurrent requests, a
6.5k-token retrieval prompt) passes.

Notes and switches:
- `smile.chat.prefill-token-budget` defaults to 2048 rows per scheduler tick (about 320 ms during which decode waits); 4096 prefills
  long prompts about 10 % faster but each tick takes about 580 ms.
- About 64 ms of a 320 ms chunk is waiting at the 90 all-reduces; neither expert load balancing (at most about 2 %) nor a bf16
  all-reduce (2.5 %, but it rounds the partial sums) was worth it.
- `SMILE_GLM_GRAPH=0` (eager decode), `SMILE_GLM_MTP_WINDOW=0` (verify without the one-replay MTP absorb), `GLM_ATTEND_TC=0` and
  `GLM_X3_GEMM=0` (earlier prefill attention and GEMM), `SMILE_KDA_ONE_PASS=1` (single-kernel KDA prefill).

### 2.3 MiniMax-M3.1-Flash

MiniMax-M3.1-Flash ships a small draft model (`dspark/`, 2.3 GB) that proposes 7 tokens per round; the target verifies them in one
CUDA-graph forward and keeps the longest matching prefix, so the output distribution is unchanged (greedy output can differ from
plain decoding only through bf16 near-ties, which this model has plenty of). It is on by default when the checkpoint has the
`dspark/` folder (`smile.chat.speculative=false` or `SMILE_MINIMAX_DSPARK=0` turns it off). It works with prefix reuse, sampling,
chunked prefill and image requests (exercised through `InferenceEngine`).

Setup: 8x A100 80 GB, NVFP4 experts expert-parallel, `smile.chat.max-seq-len=70000`, CUDA graphs. The block-sparse attention scores
and attends on tensor cores for prompts (each key block is read once for a run of consecutive tokens) and scores the 128 keys of a
block in parallel for decode; the MoE combine is one kernel and the fp32 router GEMM runs on bf16 tensor cores for prompts.

Model only, chunked prefill (2048), one request:

| Prompt tokens | 1024 | 4096 | 8192 |
|---|---|---|---|
| Prefill | 153 ms (6.7k tok/s) | 557 ms (7.4k tok/s) | 1137 ms (7.2k tok/s) |

| Decode batch | 1 | 8 | 32 |
|---|---|---|---|
| Step time | 19.7 ms | 22.9 ms | 29.2 ms |

Through the HTTP API, 128 new tokens per request on reasoning-style prompts, aggregate tok/s with 1 / 2 / 4 / 8 / 16 concurrent requests:

| Concurrent requests | 1 | 2 | 4 | 8 | 16 |
|---|---|---|---|---|---|
| Plain decode | 45.9 | 73.7 | 145.2 | 246.6 | 375.0 |
| DSpark (7 drafts) | **64.1** | **103.0** | **156.6** | 147.8 | 203.3 |

DSpark pays off at low concurrency: 1.4x for one request, 1.4x for two, 1.1x for four. Beyond that the batched plain decode is
more efficient and speculation is slower (at most 4 requests speculate at once unless `smile.chat.speculative-max-concurrency`
says otherwise), so set `smile.chat.speculative=false` for services that routinely run 8 or more requests at the same time.
Image and video requests speculate as well.

Long prompts, wall time of one request that asks for one record of a long list (48 new tokens, DSpark on, warm):

| Prompt tokens | 7k | 16.6k | 34k | 62.6k |
|---|---|---|---|---|
| Wall time | 2.2 s | 4.0 s | 7.0 s | 13.6 s |
| Prompt tokens / s | 3.3k | 4.1k | 4.9k | 4.6k |

The prompt cost is close to linear up to 62k tokens and every answer was correct. A repeat of the 62k-token prompt takes 3.9 s
instead of 12.8 s with prefix reuse. With `smile.chat.max-seq-len=200000` and batch 4 (the model's native context is 1M; the KV pool of 8 x A100 80 GB
holds about 0.9M positions) a 60k-token prompt takes 13 s and a 156k-token prompt 34 s (~4.5k tok/s), both answered correctly; four concurrent ~145k-token
prompts finish together in 102 s; a prompt that fills the whole context window is refused with HTTP 400. Image prompts reuse prefixes too (keyed by
the image content): a repeated image request takes 0.6 s instead of 2.4 s, and a follow-up turn with the image in the history 0.4 s.
A request that does not fit in the GPU memory left after loading (for instance a long prompt prefilled in one pass with a very large
`smile.chat.prefill-token-budget`) fails alone with HTTP 503 and a message; the GPU caches are released and the other requests are not affected. An 18-check HTTP script (plain, repeated request, multi-turn, tool call and tool-result round
trip, streaming, 4 and 16 concurrent requests, retrieval from a 7k and a 62k prompt, prefix cache) passes with speculation on.

The draft is only loaded when `smile.chat.speculative=true`. It lives on rank 1 by default (the vision tower on rank 2, nothing extra on rank 0; `smile.chat.dspark.device` and
`smile.chat.vision.device` move them) and costs about 1.7 GB there after loading and about 4.8 GB after a run of requests, once its contexts fill: lower `smile.chat.mem-fraction-static`
accordingly or set `SMILE_MINIMAX_VISION=0` (with `speculative=false` nothing is loaded and the old settings apply). Other knobs: `SMILE_MINIMAX_DSPARK_SNAPSHOTS` (draft contexts kept for prefix
reuse, default 8), `SMILE_MINIMAX_SPARSE_KERNEL=0` (reference attention path, slower), `SMILE_MM_TC=0` (per-token sparse-attention kernels),
`SMILE_MM_FUSED_COMBINE=0` and `SMILE_MM_ROUTER_X3=0` (composed MoE combine and fp32 router GEMM).

### 2.4 Inkling-2-Mini

[thinkingmachines/Inkling-2-Mini](https://huggingface.co/thinkingmachines/Inkling-2-Mini) (a looped MoE with relative-bias attention; NVFP4 / MXFP8 experts, text and
images, 1M-token context) runs on **one A100-40GB** (`smile.chat.model=thinkingmachines/Inkling-2-Mini` or a local directory, `smile.chat.devices=0`).
The GPU image builds the fused kernels into `libsmile_torch`; nothing else is needed. The image needs a writable `/model` (`-v /path/to/model_dir:/model`) and the
build needs `--build-arg GRADLE_ARGS=-Pserve.agent=false` when `studio/lib` holds an `ioa-agent` jar that does not match `serve/src/agent`.

| Greedy, one A100-40GB | Throughput |
|---|---|
| Plain decode, 1 request (CUDA graph, MXFP8 dense weights) | 100 tok/s in process, 78 over HTTP |
| DSpark speculation, 1 request, chat / code | about 150 tok/s (x1.5) |
| DSpark speculation, 1 request, open prose | x1.14 |
| Plain, 2 / 4 concurrent requests (HTTP, prose) | 144 / 233 tok/s aggregate |
| Prefill | 1900 tok/s at 8k tokens, 1030 at 131k, 715 at 250k |

Speculation (`smile.chat.speculative=true`, 7 drafts) is lossless and helps latency at low concurrency (x1.2 at 4 requests on chat text, x0.93 on open prose)
(`smile.chat.speculative-max-concurrency`). It needs the checkpoint's `mtp.safetensors`; `SMILE_INKLING_SPECULATE=0` disables the draft, `SMILE_INKLING_FP8=0` the
MXFP8 copies of the dense weights (about 1.9 GB more GPU memory with them), `SMILE_INKLING_VISION=0` the image tower.

Long prompts: `smile.chat.max-seq-len` up to the model's 1,048,576. Global-layer KV costs 32 KB per token in bf16, so add `-Dsmile.inkling.kv.fp8=true`
(16 KB per token, no measurable quality change) beyond ~120k tokens; one 40 GB GPU holds about 300k tokens with it. For more, spill the caches of the last global layers to a second
GPU with `-Dsmile.inkling.kv.spill.device=1 -Dsmile.inkling.kv.spill.apps=7`. Decode slows with the context (14 ms per token at 35k, 33 ms at 131k, 53 ms at 250k, 214 ms at 980k with the spill, measured before the fp8 attention kernel below; on one A100-80GB with the fp8 cache Mini now needs 11 / 13 / 15 ms per token at 45k / 112k / 188k, it was 19 / 30 / 43 ms); a 980k-token prompt prefills at 245 tok/s (67 min) and the needle test passes.
The implementation and the knobs are in [deep/LLM.md](../deep/LLM.md#inkling-2-mini-smilellmmodelinkling).

#### Inkling-2-Small on 8 GPUs

[thinkingmachines/Inkling-2-Small](https://huggingface.co/thinkingmachines/Inkling-2-Small) (594 B parameters, 17 B active; 48 layers, hidden 4608, 384 experts;
NVFP4 experts in layers 0-39 and MXFP8 in 40-47, 394 GB; text and images, 1M-token context) runs sharded over **8 x A100-80GB** (about 60 GB per GPU after loading;
NVLink recommended): attention by head, experts by block, everything else replicated, one thread per GPU. Set `smile.chat.devices=0,1,2,3,4,5,6,7` (env
`SMILE_CHAT_DEVICES`) and `smile.chat.model=thinkingmachines/Inkling-2-Small` or a local directory; several devices select the sharded model, one device is
refused for Small. The GPU image needs NCCL (it has it) and peer access between the GPUs; loading takes about 2 minutes from the page cache (119 s measured; 3.3 minutes for the first, cold load). Useful settings:
`smile.chat.max-seq-len` (up to 1,048,576; global-layer KV costs 4 KiB per token per GPU), `smile.chat.max-batch-size` (8: decode, verify and draft CUDA graphs are
captured for up to 8 requests at load). The draft model (`mtp.safetensors`, 3.4 GB) and the vision tower (about 0.6 GB) are on by default and each lives on **one**
GPU, not on every GPU: the draft on rank 1 and the vision tower on rank 2, which keeps them off rank 0 (`smile.chat.dspark.device` and `smile.chat.vision.device` move
them, see section 4). `smile.chat.speculative=false` does not load the draft: 3.4 GB less on its GPU, and 0.7 GB less on every GPU because the verify graphs are not
captured. Prefix reuse is on by default. With a 32k context and a batch of 4 the GPUs hold 57.2 GB (59.9 GB on the draft's GPU, 57.7 GB on the vision tower's) and at
least 21 GB are free after the CUDA graphs are captured.

| Greedy, 8 x A100-80GB, HTTP | 1 request | 2 | 4 | 8 |
|---|---|---|---|---|
| Plain decode, prose (tok/s aggregate) | 62 | 95 | 135 | 252 |
| DSpark speculation, prose | 88 | 140 | 190 | 299 |
| DSpark speculation, code | 219 | 351 | 552 | 754 |

Decode is 13 ms per step at one request (graph replay, 96 all-reduces included) and 14 / 20 / 37 ms per token at 35k / 261k / 1M tokens of context.
Prefill (4096-token chunks through the fused kernels, flash attention for the far global keys): 3.3 k tok/s at 8k tokens, 4.4 k at 33k, 5.1 k at 261k, 4.1 k at 1.02M;
a needle-in-a-haystack prompt of 131k tokens answers in 27 s over HTTP, a 1.02M-token one prefills in 250 s. A repeated or continued conversation reuses the
stored state of the longest cached prefix (snapshots at 1024, 2048, 4096 tokens and then every 4096, and at the end of every request): a 50k-token second turn takes 2.6 s
instead of 40 s. Speculation is lossless; it gains most on code and copy-like text, and after a prefix hit the draft starts without the reused part of the context.

Launch (same pattern as the other GPU models; `--ipc=host` and unlimited locked memory help NCCL and the peer-to-peer all-reduce):

```shell
sudo docker run -i --rm --gpus all --ipc=host --ulimit memlock=-1 -p 8888:8080 \
  -e JAVA_OPTS_APPEND="-Dsmile.chat.model=/llm/Inkling-2-Small -Dsmile.chat.devices=0,1,2,3,4,5,6,7 -Dsmile.chat.max-batch-size=8 -Dsmile.chat.max-seq-len=262144" \
  -u root -v "/llm/model":/model -v /llm/Inkling-2-Small:/llm/Inkling-2-Small:ro quarkus/smile-serve-gpu
```

(The measurements here were made with the same kernels and serve jar in a hand-made CUDA 13 / torch 2.14 image on 8 x A100-80GB. The stock `Dockerfile.gpu` image
has since been built and run for Small on 8 x A100-80GB (`smile.chat.max-batch-size=4`, `max-seq-len=1048576`): it loads in about 2.5 minutes from a warm Hugging Face cache and
answers text requests; the throughput above was not measured again on it.)

Knobs (environment, or `-D` system properties): `SMILE_INKLING_SPECULATE=0` (no draft), `SMILE_INKLING_VISION=0`, `SMILE_INKLING_GRAPH=0` / `SMILE_INKLING_FUSED=0`
(eager decode), `SMILE_INKLING_FUSED_PREFILL=0` (reference prefill, 3-5x slower), `smile.inkling.chunk.tp` (prefill chunk, 4096; 8192 does not fit),
`smile.inkling.prefix.cache.mb` (prefix snapshots per GPU, 4096), `smile.inkling.prefix.every`, `smile.inkling.draft.maxctx` (longest request that gets a draft context, 262144), `smile.inkling.draft.budget.mb` (draft contexts of all requests together, per GPU, 5120; a request that does not fit decodes without a draft), `smile.inkling.draft.shard` (default `true`: the draft is split over the TP ranks, 6 of 48 query heads, 1 of 8 key/value heads and 1/8 of the FFN columns each, with an all-reduce after the attention and the FFN of every draft layer; `false` keeps the whole draft on one GPU, which is also what pinning it with `smile.chat.dspark.device` does) and `smile.inkling.draft.ring` (default `true`: the four sliding draft layers keep a fixed ring of 1040 slots instead of one row per position). With both on a draft context costs 0.5 KB per token per GPU (20 KB per token on one GPU without them). Measured on 8 x A100-80GB (stock image): four concurrent requests of 198k tokens keep their drafts and every GPU peaks at 69 GB (the draft's GPU alone reached 81 GB and lost the drafts before); one 198k request decodes at 82 tok/s, a 99k one at 70 tok/s (57 without a draft), short stories at about 190 tok/s. A draft whose GPU runs out of memory is dropped and the request goes on without it), `smile.inkling.min.free.mb` (free GPU memory below which the allocator caches are emptied before a prefill
chunk, 6144), `smile.inkling.nccl.only=true` (no peer-to-peer all-reduce), `smile.inkling.prefill.flash.min` (far keys from which flash attention is used, 2048).
Not supported on the sharded model yet: video; image requests take no prefix snapshots and no speculation.
Implementation and measurements: [deep/LLM.md](../deep/LLM.md#inkling-2-small-sharded-over-8-gpus).

### 2.5 Qwen3.8 27B

Qwen3.8/3.5 checkpoints ship a native multi-token-prediction (MTP) head. With
`smile.chat.speculative=true` the engine drafts `speculative-tokens` tokens with
that head and verifies them in one target forward pass; accepted tokens are
byte-for-byte what greedy decoding would have produced (the output is lossless,
up to rare bf16 near-tie flips between a 3-token window and single-token
decode). **MTP is a latency feature for low concurrency**: it speeds up a lone
request about 2-3x, and it automatically stays out of the way once several
requests are active.

Setup: [Qwen/Qwen3.8-27B-FP8](https://huggingface.co/Qwen/Qwen3.8-27B-FP8) (block FP8, 29 GB) runs on a single A100-40GB through
the weight-only FP8 Marlin kernel (`smile.chat.devices=0`, `mem-fraction-static=0.93`, FlashInfer attention, decode CUDA
graphs, no tensor parallelism). Greedy, batch 1, 11 different prompts x 256 new tokens, wall time per request:

| Setup | Throughput | Draft accept rate |
|---|---|---|
| Plain decode | 36.3 tok/s | n/a |
| MTP, 3 draft tokens (default) | **80.7 tok/s (2.2x)** | 66 % |
| MTP, 4 draft tokens | **82.8 tok/s (2.3x)** | 57 % |

An MTP round takes about 34 ms: 5.7 ms to draft, 28.0 ms to verify, 0.6 ms of state replay. The draft reads the vocabulary projection once per
draft step, so its head runs in MXFP8 (a one-time copy of `lm_head`, 1.3 GB, built before the KV pool is sized; the accept rate is unchanged,
the draft head was 2.5 GB of bf16 reads per step before; `SMILE_QWEN_MTP_FP8_HEAD=0` keeps the bf16 head and gives the earlier 77.8 tok/s). Marlin plus the lm_head
GEMM read the weights in about 22 ms, so a plain step cannot go much below that (about 44 tok/s). With 2 / 4 concurrent
requests (200 tokens each) the aggregate is 70 / 129 tok/s with MTP and 35 / 74 tok/s without; those cohorts sit at
different positions, so they run eagerly (the decode graph needs equal positions) with no loss against `=0`.

The path from the first working build (eager, ~22 tok/s plain) to the numbers above, each step measured on one prompt
set, plain decode:

| Step | Plain tok/s |
|---|---|
| Decode CUDA graphs (FlashInfer build; page tables kept at fixed addresses between replays) | 25.6 |
| DeltaNet recurrent kernel: state in registers, split over the value dimension (122 -> 10 us per layer) | 28.6 |
| Fused DeltaNet decode core (conv + split + gates + recurrent in two launches), persistent Marlin workspace | 33.2 |
| Fused residual-add + RMSNorm, SiLU-mul, vectorized RMSNorm | 33.9 |
| Fused a/b projection, strided QK norm + RoPE, gate multiply and KV write in the 16 attention layers | 36.4 |

The verify window got the matching fusions (conv + gates + recurrent with per-position checkpoints in two launches, the
fused attention ops): 29.8 -> 28.1 ms per round.

Notes:

- Comparisons on a handful of prompts are noisy: a 1-ulp change flips a greedy token, the text diverges, and the accept
  rate follows the text (moves of +-7 points on three prompts). Compare on 10+ prompts.
- `SMILE_GATED_DELTA_UNFUSED=1` goes back to the multi-kernel DeltaNet path, `SMILE_GATED_DELTA_REFERENCE=1` to the
  original recurrent kernel and `SMILE_FUSED_OPS=0` disables all fused elementwise kernels (A/B and debugging only).
- With MTP the draft depth matters little: 2 / 3 / 4 / 5 drafts gave 65 / 72 / 74 / 73 tok/s on a 3-prompt set.

### 2.6 Llama 3.1 8B Instruct

| Checkpoint | Weight path | Step | Aggregate | Step time | Forward / sample |
|---|---|---|---|---|---|
| [meta-llama/Llama-3.1-8B-Instruct](https://huggingface.co/meta-llama/Llama-3.1-8B-Instruct) | BF16 dense | **2087 tok/s** | ~2036 tok/s | 23 ms | 22 / 1 ms |
| [hugging-quants/Meta-Llama-3.1-8B-Instruct-AWQ-INT4](https://huggingface.co/hugging-quants/Meta-Llama-3.1-8B-Instruct-AWQ-INT4) | AWQ INT4 (Marlin) | **2667 tok/s** | ~2543 tok/s | 18 ms | 17 / 0 ms |

Both runs used a full batch of 48 active requests at locked positions
(e.g. `positions=[417..417]`). AWQ is ~28% faster at the same concurrency;
lighter weights also leave more free KV slots for longer context.

---

### 2.7 Qwen4-35B-A3B

Qwen4-35B-A3B-FP8 (`Qwen/Qwen4-35B-A3B-FP8`, 57B parameters of which 35B are the model proper: 40 layers, 30 Gated DeltaNet and 10 sparse-attention
layers, every layer followed by a 256-expert MoE (top 8 plus a shared expert), a residual stream of 4 hyper-connection branches, and an n-gram embedding
layer with a 20.5 GB fp8 table) runs on **one A100-80GB**: 38 GB of weights on the GPU, the n-gram table in host memory, the rest for caches. It is detected from
`config.json` (`model_type` `qwen4_moe`) or a repo id containing `qwen4-`; the chat format is the checkpoint's own (`reasoning_effort` `xhigh` / `high` /
`low` / `off`, or `thinking: disabled`; OpenAI-style `none`, `minimal`, `medium` and `max` are mapped to the nearest), the model thinks before it answers and the
reasoning is hidden like for the other reasoning models. Prefix reuse keeps whole-request snapshots of the state (the DeltaNet states cannot be rewound; `-Dsmile.qwen4.prefix.cache.mb`,
default 4096; `-Dsmile.qwen4.prefix.min.tokens`, default 512): a second question about the same 9,021-token document takes 1.1 s instead of 8.7 s. Images are supported (the checkpoint's 27-layer vision tower with 3-axis rotary positions: 18 of 18 generated image questions correct, colours, counting, OCR, sums, positions, a bar chart; image prompts take part in prefix reuse, keyed by the image source: a repeated image prompt resumes from a snapshot, a different image never hits); video input takes a directory of frames, an animated GIF or (with `ffmpeg` on the PATH) a video file, sampled like the checkpoint's processor (2 fps, 4 to 768 frames, one 3-D resize, midpoint timestamps in the prompt); MTP speculation uses the checkpoint's predictor layer (one request at a time, 2 drafts: 1.15-1.35x).

Measured on one A100-80GB, through HTTP unless noted:

| | |
|---|---|
| Decode, one request | 13 ms per token (about 77 tok/s) from the second token on: the decode step is a CUDA graph per request (fused hyper-connection, MoE-align, shared-expert, DeltaNet and sparse-attention decode kernels) |
| Prefill | 3,334 tokens 1.0 s, 16,000 tokens 3.2 s (about 5k tok/s: rows below position 2,051 attend densely, the others through a fused sparse-attention kernel; the DeltaNet recurrence is sequential) |
| Concurrent decode | aggregate 77 / 114 / 167 / 220 tok/s for 1 / 2 / 4 / 8 long requests: the requests that decoded before form one batch with one CUDA graph over all their rows (weights are read once; only the sparse attention and the n-gram layer loop over the rows), rebuilt when the set of requests or a cache size changes; `SMILE_QWEN4_BATCH=0` falls back to one graph per request (overlapped on the GPU: 77 / 105 / 138 / 163), `SMILE_QWEN4_OVERLAP=0` runs them one after the other |
| Long prompts | a needle in the middle is retrieved at 26,787, 93,773 and 187,437 prompt tokens (prefill 8.4 s, 25 s, 51 s: about 3.7k tok/s; the GPU holds 67 GB at the end) |
| Quality | HumanEval 158 / 164 (vLLM 156) and GSM8K 391 / 400 (vLLM 389) with the same greedy prompts, per-layer activations within bf16 noise; a prefill is bit-identical from run to run (the MoE row order is fixed), decoding is too |
| Memory | allocated device memory is flat across requests (38.3 GB after load; 564 benchmark requests at 8 concurrent left it at 40 GB reserved); the allocator cache is returned to the driver when finished requests leave more than 1.5 GB cached (`-Dsmile.qwen4.trim.mb`) |

The request caches start small and grow on demand (`smile.chat.max-seq-len`, default model maximum 1,048,576); full attention costs about 24 KB per token over its
10 layers. `SMILE_QWEN4_GRAPH=0` keeps the decode step eager.

**Reasoning in streams.** The prompt leaves the reasoning block open, so the model writes its reasoning first and ends it with `</think>`. A non-streamed reply returns only the answer (`content`). A streamed reply sends the reasoning as `reasoning_content` deltas (the field vLLM and DeepSeek use; clients that ignore it see only the answer) and then the answer as `content`; the closing tag and the whitespace after it are cut, also when the tag is split between chunks. With `reasoning_effort: off` only answer text streams.

**Speculation and plain steps.** A request that took plain steps (another request joined and the batched graph ran) keeps the streams of those steps (up to 2,048) and the predictor catches up on them when speculation resumes, so a request that is alone again after others finished speculates again at full acceptance. A request with a prefix hit that carries no predictor state, an image prompt, or a gap above 2,048 steps decodes plainly to the end.

### Speculation settings

Speculation pays for few requests: with many, the verify rows cost more than they save and the batched plain decode is faster.
Each model therefore has a measured limit, which `smile.chat.speculative-max-concurrency=0` (auto) selects; the requests beyond it
decode plainly. The start-up log shows the effective value, its source and the mode, for example
`Speculation: model=m drafts=2 threshold mode: ... up to 1 request(s) (model default)`.

| Model | Auto limit | Why |
|---|---|---|
| Qwen4 | 1 | x1.35 for one request; the batched decode graph is faster for two or more |
| MiniMax-M3.x | 4 | DSpark drafts one request at a time (about 6 ms each) |
| Inkling-2 | 4 (sharded: 8) | x1.2 at 4 requests; the sharded verify graphs are captured for up to 8 |
| DeepSeek-V4.1, GLM | 32 | 2.1x for one request, 1.25x at 8, 1.05x at 32 aggregate |
| Qwen3.5 / 3.8 | `max-batch-size` | faster at every concurrency up to 48; about 0.1 GB of DeltaNet checkpoint memory per speculating request |

Two modes, fixed by the model: in **slot mode** the first N requests that reach decode speculate for their whole life (a plain step
would lose their draft history) and later arrivals decode plainly; in **threshold mode** (Qwen4, GLM) all requests speculate at
the steps when at most N are decoding and decode plainly together otherwise (a Qwen4 request that decoded plainly takes one plain
token per round afterwards). `1` speculates only for a lone request; raise the value only after measuring your workload.

**Adding a model family.** `ChatService` starts every model with the speculative flag set from `smile.chat.speculative`
(`true` by default), whether or not the model can speculate. A flagged request leaves the batched decode path, so a model
without a draft head then decodes one request at a time, with no error. A new family must therefore check "do I actually
have a draft head?" and override the flag in `ChatService.finishModelSetup`:

```java
} else if (model instanceof NewModel newModel) {
    this.speculative = config.speculative() && newModel.hasDraft();  // false if the family never speculates
}
```

Check the checkpoint, not only the family: a Qwen checkpoint may come without MTP weights (MiniCPM-OCR). To verify, load such
a checkpoint, confirm that the start-up log says `Speculation: off`, and confirm that concurrent requests run faster in
aggregate than one at a time.

## 3. Building and Running

All commands use the Gradle wrapper from the project root.

### 3.1 Dev Mode

Live-reload development mode — changes to Java sources are reflected without
restarting. The Quarkus Dev UI is available at <http://localhost:8888/q/dev/>.

```shell
./gradlew :serve:quarkusDev \
  --jvm-args="--add-opens java.base/java.lang=ALL-UNNAMED"
```

> The `--add-opens` flags are required by ONNX Runtime's Foreign Function Interface.
> The dev-mode HTTP port defaults to **8888** (configured via `%dev.quarkus.http.port`).

### 3.2 Packaging as a JAR

```shell
./gradlew :serve:build
```

This produces a Quarkus layered application in `build/quarkus-app/`.
The entry point is `build/quarkus-app/quarkus-run.jar`; the dependencies
live in `build/quarkus-app/lib/` and must be distributed together.

Run it with:

```shell
java \
  --add-opens java.base/java.lang=ALL-UNNAMED \
  --add-opens java.base/java.nio=ALL-UNNAMED \
  --enable-native-access ALL-UNNAMED \
  -jar build/quarkus-app/quarkus-run.jar
```

To run on a custom port:

```shell
java \
  --add-opens java.base/java.lang=ALL-UNNAMED \
  --add-opens java.base/java.nio=ALL-UNNAMED \
  --enable-native-access ALL-UNNAMED \
  -Dquarkus.http.port=3801 \
  -jar build/quarkus-app/quarkus-run.jar
```

### 3.3 Uber-JAR

A single self-contained JAR (slower to start, simpler to deploy):

```shell
./gradlew :serve:build -Dquarkus.package.jar.type=uber-jar
java \
  --add-opens java.base/java.lang=ALL-UNNAMED \
  --add-opens java.base/java.nio=ALL-UNNAMED \
  --enable-native-access ALL-UNNAMED \
  -jar build/smile-serve-runner.jar
```

### 3.4 Native Executable

Compile to a native binary with GraalVM (sub-millisecond startup, lower memory):

```shell
./gradlew :serve:build -Dquarkus.native.enabled=true
./build/smile-serve-*-runner
```

Without a local GraalVM installation, use a Docker-based build:

```shell
./gradlew :serve:build \
  -Dquarkus.native.enabled=true \
  -Dquarkus.native.container-build=true
```

See the [Quarkus native build guide](https://quarkus.io/guides/gradle-tooling) for details.

### Native image variants

Both Dockerfiles build in-container (context = repository root) and need no host-side build:

| Dockerfile | Contents | Size |
|---|---|---|
| `Dockerfile.native` | Full CPU image: SMILE, ONNX, CPU chat (ONNX Runtime GenAI packages), auth and the embedded H2 database. No LibTorch | ~375 MB |
| `Dockerfile.micro` | Inference only: SMILE and ONNX models plus the web UI's inference pages. No chat, auth/users, database, LibTorch or GenAI | ~205 MB |

Both Dockerfiles build in-container with the `local` Quarkus profile by default (embedded H2 database, no
PostgreSQL); override it with `--build-arg QUARKUS_PROFILE=prod` for `Dockerfile.native` (`native-micro` is always
the inference-only `micro` profile, which has no database). The GPU image (`Dockerfile.gpu`) likewise builds the
Quarkus app inside Docker and takes the same `QUARKUS_PROFILE` build argument. The profiles in
`application.properties` are:

| Profile | Use | Database |
|---|---|---|
| `local` | standalone deployments, the Docker images' default | embedded H2 file in the model directory |
| `prod` | the default for a plain Gradle build | PostgreSQL |
| `micro` | inference-only native image | none (no chat or auth) |
| `dev` / `test` | `quarkusDev` / unit tests | H2 (file / in-memory) |

`native-micro` builds with `-Dquarkus.profile=micro` (see the `%micro.*` block in `application.properties`).
Chat and auth endpoints return 404, and `POST /v1/models/load` with a chat model returns 503. The chat
page of the web UI therefore shows errors; the SMILE and ONNX inference pages work.

`native-micro` can be built smaller still with `--build-arg GRADLE_ARGS="-Dquarkus.native.additional-build-args-append=-Os"`
(about 19 MB less, same startup time, but SHAP explanations run ~1.75x and LDA ~1.25x slower; plain tree prediction is unchanged).

None of the images ship ARPACK (or FlexiBLAS/EPEL, which it needed): ARPACK is only used by fit-time code
(`smile.manifold` and `SpectralClustering`), never by the model families `serve` loads, so inference never touches it.
Native BLAS/LAPACK comes from OpenBLAS (`openblas-openmp`).

On CPU the chat engine only serves pre-converted ONNX Runtime GenAI packages (for example
`microsoft/Phi-4-mini-instruct-onnx`); LibTorch chat requires CUDA.

GraalVM needs FFM, serialization and reflection metadata that the build cannot infer. It is generated into
`serve/src/main/resources/META-INF/native-image/smile/serve/reachability-metadata.json` by
`python3 serve/src/main/scripts/gen-ffm-metadata.py` (after `./gradlew :core:classes`); re-run it when the
jextract bindings or serializable model classes change. Add `--check` to verify, without writing, that the committed file is up to date (non-zero exit if it is stale).

### Plugins

Optional plugins (such as commercial/enterprise storage backends and Prometheus telemetry) can be placed in `serve/plugins/*.jar` before running `./gradlew :serve:build`. Plugins implement the in-tree SPI interfaces (`smile.chat.blob.BlobStoreProvider`, `smile.serve.ModelMetricsBinder`, and `smile.serve.chat.LlmMetrics`) as `@ApplicationScoped` CDI beans and ship an empty `META-INF/beans.xml` so ArC indexes them at build time. The active blob backend is selected at runtime by `smile.blob.storage` (default: `local`), while metrics binders and sinks are discovered automatically via CDI (`@All`). Pass `-Pserve.plugins=false` to build without any staged plugin JARs.

---

## 4. Configuration Reference

Configuration is managed in `src/main/resources/application.properties`.
Quarkus profile prefixes (`%dev.`, `%test.`) override the base values in
the corresponding profiles.

| Property | Default | Description |
|---|---|---|
| `quarkus.http.port` | `8080` | HTTP listen port (`%dev` default: `8888`) |
| `quarkus.http.host` | `0.0.0.0` | HTTP bind address (use `127.0.0.1` for loopback-only) |
| `quarkus.http.domain-socket-enabled` | `false` | Enable Unix domain socket listener on Linux (`quarkus.vertx.native-transport=if-available` is enabled by default) |
| `quarkus.http.domain-socket` | `/var/run/smile-serve.sock` | Unix domain socket path when `quarkus.http.domain-socket-enabled=true` |
| `smile.serve.model` | `/model` | Path to a `.sml` file or directory of `.sml` models (flat, versioned `<slug>/<version>/`, or with `models.json`) |
| `smile.serve.served-model-id` | _(unset)_ | Optional explicit slug override when serving a single `.sml` model without `models.json` |
| `smile.serve.manifest` | _(unset)_ | Optional explicit path to a `models.json` manifest (auto-detected at `<model>/models.json` when unset) |
| `smile.onnx.model` | `/model` | Path to a `.onnx` file or directory of `.onnx` models (flat, versioned `<slug>/<version>/`, or with `models.json`) |
| `smile.onnx.served-model-id` | _(unset)_ | Optional explicit slug override when serving a single `.onnx` model without `models.json` |
| `smile.onnx.manifest` | _(unset)_ | Optional explicit path to a `models.json` manifest (auto-detected at `<model>/models.json` when unset) |
| `smile.chat.model` | `../model/Llama3.1-8B-Instruct` | Local HF-layout checkpoint directory, or Hugging Face repo id (`owner/name`). Tokenizer is resolved next to the checkpoint (`original/tokenizer.model`, `tokenizer.model`, or HF `tokenizer.json` for AWQ/GPTQ cards) |
| `smile.chat.max-seq-len` | `0` (auto) | Max context (prompt+output), like vLLM `--max-model-len` / SGLang `--context-length`. `<=0` uses `max_position_embeddings` from the model config; set explicitly (e.g. `8192`) to cap large-window models such as Qwen3.5 |
| `smile.chat.max-batch-size` | `1` | Max in-flight chat generations (`InferenceEngine` Fluid Injection cap). Values `>1` enable continuous batching. A waiting request is admitted only when free KV can reserve its full `prompt + max_tokens` window (capped by `max-seq-len`); otherwise it stays queued. |
| `smile.chat.max-decode-batch` | `0` (same as max-batch-size) | Cap on requests per GPU `decodeStep`; `0` means use `max-batch-size` |
| `smile.chat.prefill-token-budget` | `2048` | Max prompt tokens prefilled per scheduler tick (chunked prefill so long prompts do not stall decode) |
| `smile.chat.admission-timeout-ms` | `120000` | Max ms a job may wait for KV admission before failing (`0` = wait indefinitely) |
| `smile.chat.admit-coalesce-ms` | `0` | When idle, delay first admission up to this many ms so a parallel burst can fill the queue; stops early once `queued >= max-batch-size`. `0` disables (default). Use e.g. `50` for `curl --parallel` load tests |
| `smile.chat.admission-timeout-ms` | `120000` | Fail a waiting job if KV cannot admit it within this many ms (`0` = wait until Instant Eviction frees capacity) |
| `smile.chat.mem-fraction-static` | `0.9` | SGLang `--mem-fraction-static`: fraction `y` of **total** GPU memory for the static region (weights + DeltaNet + KV). Leaves ~(1−y)×total free for activations (plus a small soft margin). Idle use near `y×total` is expected. Short-prompt OOM usually means activation peak/leak during forward — try `0.75` and/or a lower `max-seq-len` on 40GB TP=2 Qwen desktops. Pool is static (no per-request growth); when free KV is exhausted, generation stops early with partial output (`finish_reason=length`) |
| `smile.chat.model-loader-threads` | `0` (auto) | Concurrent model download and shard loading threads. Peak host RAM ≈ `threads × shard size`. `0` = `min(8, CPUs)`, capped by number of files. Use `1`–`2` on RAM-tight desktops |
| `smile.chat.devices` | `0` | CUDA device index, or comma-separated TP list (`0,7`). `%dev` default: `0`. **MiniMax-M3.x:** the list is the expert-parallel device set (routed experts are sharded across it) |
| `smile.chat.tensor-parallel-size` | `1` | TP world size; with a single `devices` entry expands to consecutive GPUs |
| `smile.chat.speculative` | `true` | Speculative decoding with the checkpoint's own draft head (MTP of Qwen3.5/3.8, Qwen4 and GLM; DSpark of DeepSeek, MiniMax and Inkling). `false` turns it off **and the draft head is not loaded**, which frees its memory (DeepSeek-V4.1-Flash: about 9 GB; MiniMax: about 3 GB). GLM's MTP head follows the same switch (`SMILE_GLM_MTP=0` also turns it off), Qwen4's predictor also `SMILE_QWEN4_MTP=0`. See "Speculation settings" below |
| `smile.chat.speculative-tokens` | `0` | Drafts per round; `0` = the model's default (3 for Qwen3.5/3.8 and GLM, 2 for Qwen4, the draft block for DSpark). Capped at what the model supports (7 for Qwen3.5/3.8, 4 for Qwen4) |
| `smile.chat.speculative-max-concurrency` | `0` | Requests that may speculate at once. `0` = auto: the limit measured for the model (table below), at most `max-batch-size`; a positive value overrides it |
| `smile.chat.dspark.device` | _(auto)_ | CUDA device for the DSpark draft head (env `SMILE_CHAT_DSPARK_DEVICE`): a rank of `devices`, or an external GPU outside them. Unset on a multi-GPU group, the draft stays off rank 0 and apart from the vision tower: rank 1 (with the vision tower on rank 2, or on rank 0 with two GPUs). **DeepSeek** shards the draft's experts over all ranks instead (see 2.1) unless this is set. Pinned, the whole draft lives on that device. Not used by GLM (its MTP layer is sharded over `devices`) |
| `smile.chat.vision.device` | _(auto)_ | CUDA device for the vision tower (env `SMILE_CHAT_VISION_DEVICE`) of MiniMax, GLM and Inkling; same rules as `smile.chat.dspark.device`. Ignored, with an info log, for checkpoints without a vision encoder (DeepSeek-V4.1) |
| `smile.chat.temperature` | _(unset)_ | Default temperature for requests that set none (env `SMILE_CHAT_TEMPERATURE`; `0` is greedy). Without it the checkpoint's `generation_config.json` `temperature` applies, else `1.0`. A request's own value always wins. |
| `smile.chat.top-p` | _(unset)_ | Default nucleus threshold in `(0, 1]` for requests that set none (env `SMILE_CHAT_TOP_P`); same fallbacks as `smile.chat.temperature` (`generation_config.json` `top_p`, else `1.0`). |
| `smile.chat.pipeline-parallel-size` | `1` | Must stay `1` until multi-node PP |
| `smile.chat.kv-cache.dtype` | `auto` | KV-cache element dtype (`auto`, `bfloat16`, `float16`, `float32`, `fp8_e4m3`, `fp8_e5m2`, …). When `auto` or unset, uses `torch_dtype` from the model `config.json`. Set `fp8_e4m3` for ~2× KV capacity (longer context); attention dequants to BF16/FP16. Independent of weight quant. |
| `smile.chat.quantization` | `auto` | Weight GEMM: `auto` / `dense` / `fp8` / `marlin_fp8` / `nvfp4` / `marlin`. **MiniMax-M3.x (MXFP8):** `auto` = native block-FP8 GEMM on Hopper+ (after a self-check) else Marlin; `marlin`, `fp8` (Hopper+) force a path, `dense` dequantizes to bf16 while loading; `nvfp4` is rejected. `auto` selects FP8/NVFP4 on Hopper/Blackwell for native checkpoints, Marlin on Ampere/Ada for GPTQ/AWQ. GPTQ/AWQ on Hopper+ fails fast (no silent Marlin). **Qwen hybrid:** native FP8 (e.g. Qwen3.8-FP8) on H100+ (`sm_90+`) uses block-128 `weight_scale_inv` via LibTorch `_scaled_mm_v2` (`Fp8BlockLinear`); rebuild `libsmile_torch` after pulling. Vision tower and `lm_head` stay BF16. **On Ampere/Ada (A100) block-FP8 Qwen checkpoints run through `marlin_fp8`** (selected by `auto`): the FP8 weights stay resident and a weight-only Marlin kernel multiplies them with bf16 activations; Qwen3.8-27B-FP8 (~29 GB of weights) loads on one 40 GB A100 with `smile.chat.mem-fraction-static=0.93` and `smile.chat.speculative=false` (about 22 tok/s; MTP speculation with `smile.chat.speculative-max-concurrency=1`, `max-batch-size=2` and `mem-fraction-static=0.95` reaches ~49 tok/s). Per-tensor-scale FP8 on Ampere is not supported. GPTQ/AWQ/Marlin INT4 for Qwen remain unsupported. Marlin AWQ/GPTQ install batch-reads each safetensors shard once and packs linears in parallel (direct int4→Marlin, no FP16 round-trip); expect on the order of tens of seconds for 8B AWQ on A100 rather than multi-minute phase-1 loads. GPTQ act-order (`g_idx`) is rejected. |
| `smile.chat.kv-cache.page-size` | `16` | Tokens per radix / KV pool page (prefix match and insert are page-aligned) |
| `smile.chat.kv-cache.prefix-reuse` | `true` | Match/insert prompts in the radix KV tree (SGLang-style). Hybrid Qwen also needs `hybrid-prefix-replay` |
| `smile.chat.kv-cache.hybrid-prefix-replay` | `true` | On a hybrid Qwen prefix hit, replay the matched prefix to restore DeltaNet state while sharing KV pages. Set `false` to force-disable hybrid prefix reuse |
| `smile.chat.oga.enabled` | `true` | When Torch path is not selected, try ORT GenAI for GenAI-ready models (incl. nested HF packages / Olive cache) |
| `smile.chat.oga.precision` | _(auto)_ | Cache-key / offline Olive `optimize --precision`; empty/`auto` uses cascade default (`int4` — `optimize` does not accept `fp8`) |
| `smile.chat.oga.cache-dir` | `{SMILE_CACHE}/olive` | Olive output cache root (never writes into `HF_HOME` hub trees); serve opens hits at startup |
| `smile.chat.oga.olive-command` | `olive` | Olive CLI executable for **offline** conversion only (not run at startup) |
| `smile.chat.oga.device` / `provider` | _(cascade)_ | Optional Olive overrides for offline convert / cache key; default from `GenAI.resolveOliveTarget()` |
| `quarkus.datasource.db-kind` | `postgresql` | Database backend for chat history |
| `quarkus.datasource.jdbc.url` | `jdbc:postgresql://localhost:5432/smile` | JDBC connection URL |
| `quarkus.hibernate-orm.active` | `false` | Enable ORM (set `true` when database is available) |

**Override at runtime** with `-D` system properties, for example:

```shell
java ... -Dsmile.serve.model=/data/models/rf_classifier.sml -jar quarkus-run.jar
```

---

## 5. Classic ML Inference API

### 5.1 Model Format

Classic ML models are serialized Java objects saved in `.sml` files by the
SMILE `smile.model.Model` framework. Supported model types are:

- `ClassificationModel` — supervised classifiers (`random-forest`, `gradient-boost`, `ada-boost`, `cart`, `logistic`, `fisher`, `lda`, `qda`, `rda`, `mlp`, `svm`, `rbf`)
- `RegressionModel` — supervised regressors (`random-forest`, `gradient-boost`, `cart`, `ols`, `lasso`, `ridge`, `elastic-net`, `gaussian-process`, `mlp`, `svm`, `rbf`)
- `ClusteringModel` — centroid-based clustering (`kmeans`, `emeans`, `xmeans`, `gmeans`, `deterministic-annealing`)
- `VectorQuantizerModel` — online vector quantizers and competitive learning models (`som`, `neural-gas`, `growing-neural-gas`, `neural-map`, `birch`)
- `AnomalyModel` — anomaly and novelty detectors (`isolation-forest`, `lof`, `ocsvm`)

Each `.sml` file carries:

- The trained algorithm and optional feature transformation pipeline (`Transform`)
- The input feature schema (field names and data types) and formula
- Training / validation / test metrics or model summary statistics
- Optional metadata tags (`id`, `version`, user-defined properties)

At startup, `InferenceService` scans the path specified by the property
`smile.serve.model`. If the path is a regular `.sml` file only that model
is loaded; if it is a directory every `.sml` file in the directory is loaded.

### 5.2 Get Model Metadata

Returns the algorithm name, input schema, online-learning capability, response variable metadata (for supervised models), and tags for a model.
Use `GET /v1/models` to discover loaded model IDs.

```
GET /v1/smile/{id}
```

**Example:**

```shell
curl http://localhost:8080/v1/smile/iris_random_forest
```

```json
{
  "id": "iris_random_forest",
  "algorithm": "random-forest",
  "schema": {
    "petallength": { "type": "float", "nullable": false },
    "petalwidth":  { "type": "float", "nullable": false },
    "sepallength": { "type": "float", "nullable": false },
    "sepalwidth":  { "type": "float", "nullable": false }
  },
  "online": false,
  "response": "class",
  "responseType": "integer",
  "tags": {
    "smile.random_forest.trees": "200"
  }
}
```

- `schema` — lists every input feature in alphabetical order (the **column order** used by the CSV streaming endpoints).
- `online` — `true` if the model supports online learning updates via `POST /v1/smile/{id}/update` (e.g. `VectorQuantizerModel` or online supervised models such as `logistic`, `mlp`, `ols --recursive`).
- `response` / `responseType` — response variable name and type (`"integer"` for classification, `"double"` for regression); omitted (`null`) for unsupervised models (`ClusteringModel`, `VectorQuantizerModel`, `AnomalyModel`).

### 5.3 Single Inference (JSON)

Send one sample as a JSON object and receive the prediction synchronously.

```
POST /v1/smile/{id}
Content-Type: application/json
```

The request body is a flat JSON object whose keys are the feature names
defined in the model schema. **All non-nullable fields are required.**

**Classification example (`ClassificationModel`):**

```shell
curl -X POST http://localhost:8080/v1/smile/iris_random_forest \
  -H "Content-Type: application/json" \
  -d '{
    "sepallength": 5.1,
    "sepalwidth":  3.5,
    "petallength": 1.4,
    "petalwidth":  0.2
  }'
```

```json
{
  "prediction": 0,
  "probabilities": [0.960, 0.021, 0.019]
}
```

**Unix domain socket example (Linux, when started with `-Dquarkus.http.domain-socket-enabled=true -Dquarkus.http.domain-socket=/var/run/smile-serve.sock`):**

```shell
curl --unix-socket /var/run/smile-serve.sock \
  -X POST http://localhost/v1/smile/iris_random_forest \
  -H "Content-Type: application/json" \
  -d '{"sepallength":5.1,"sepalwidth":3.5,"petallength":1.4,"petalwidth":0.2}'
```

**Clustering example (`ClusteringModel`):**

```shell
curl -X POST http://localhost:8080/v1/smile/iris_kmeans \
  -H "Content-Type: application/json" \
  -d '{
    "sepallength": 5.1,
    "sepalwidth":  3.5,
    "petallength": 1.4,
    "petalwidth":  0.2
  }'
```

```json
{
  "prediction": 0,
  "centroid": [5.006, 3.418, 1.464, 0.244]
}
```

**Vector quantization example (`VectorQuantizerModel`):**

```shell
curl -X POST http://localhost:8080/v1/smile/iris_som \
  -H "Content-Type: application/json" \
  -d '{
    "sepallength": 5.1,
    "sepalwidth":  3.5,
    "petallength": 1.4,
    "petalwidth":  0.2
  }'
```

```json
{
  "prediction": [0, 2],
  "centroid": [5.012, 3.421, 1.461, 0.241],
  "error": 0.142
}
```

**Anomaly detection example (`AnomalyModel`):**

```shell
curl -X POST http://localhost:8080/v1/smile/iris_iforest \
  -H "Content-Type: application/json" \
  -d '{
    "sepallength": 5.1,
    "sepalwidth":  3.5,
    "petallength": 1.4,
    "petalwidth":  0.2
  }'
```

```json
{
  "prediction": false,
  "score": 0.384
}
```

**Response fields by model type:**

- `prediction` — the predicted class label (`int`), regression value (`double`), cluster index (`int`), prototype index (`int` or `[row, col]` array for `som`), or anomaly flag (`boolean`: `true` = anomaly, `false` = normal).
- `probabilities` — posterior class probabilities for **soft classifiers** (e.g. random forest, logistic regression). Absent for hard classifiers, regressors, and unsupervised models.
- `centroid` — cluster centroid or nearest prototype coordinates (`double[]`) for `ClusteringModel` and `VectorQuantizerModel`.
- `error` — quantization error (Euclidean distance to prototype) for `VectorQuantizerModel`.
- `score` — anomaly or decision score for `AnomalyModel`.
- `explanations` — optional model explanation object (present when requested).

#### Explanations (TreeSHAP & KernelSHAP)

Explanations can be requested by passing `"enableExplanations": true` in the JSON body, or appending `?explain=true` to the URL.

```shell
curl -X POST "http://localhost:8080/v1/smile/iris_random_forest?explain=true" \
  -H "Content-Type: application/json" \
  -d '{
    "sepallength": 5.1,
    "sepalwidth":  3.5,
    "petallength": 1.4,
    "petalwidth":  0.2
  }'
```

```json
{
  "prediction": 0,
  "probabilities": [0.960, 0.021, 0.019],
  "explanations": {
    "shap": [
      [0.012, -0.045, 0.123, -0.002],
      [-0.034, 0.056, -0.210, 0.015],
      [0.022, -0.011, 0.087, -0.013]
    ]
  }
}
```

- For **classification models** (tree ensembles via TreeSHAP, and logistic regression, LDA/QDA/RDA/FLD, MLP, SVM, RBF networks via KernelSHAP), `shap` is a 2D array of floats with dimension `[classes][features]`, formatted to 3 decimal places.
- For **regression models** (tree ensembles via TreeSHAP, linear models via exact linear SHAP, and Gaussian Process, MLP, SVM, RBF networks via KernelSHAP), `shap` is a 1D array of floats with dimension `[features]`.
- For custom models that do not support SHAP, `shap` returns `"Not supported"`.

For models using **KernelSHAP**, optional per-request parameters can be passed as query parameters (`?samples=N&ridge=R`) or in the JSON request body (`shapSamples`, `shapRidge`, or `"shap": {"samples": N, "ridge": R}`):

| Query param | JSON field | Type | Default | Description |
|---|---|---|---|---|
| `samples` | `shapSamples` / `shap.samples` | `int` | `0` (auto: `2 * M + 2048`) | Maximum number of feature coalitions to evaluate per instance (`>= 0`). |
| `ridge` | `shapRidge` / `shap.ridge` | `double` | `1e-8` | L2 regularization penalty for weighted least squares (`>= 0`, finite). |

```shell
curl -X POST "http://localhost:8080/v1/smile/iris_lda?explain=true&samples=256&ridge=1e-6" \
  -H "Content-Type: application/json" \
  -d '{
    "sepallength": 5.1,
    "sepalwidth":  3.5,
    "petallength": 1.4,
    "petalwidth":  0.2
  }'
```

**Error responses:**

| HTTP | Cause |
|---|---|
| `400 Bad Request` | Missing required field, malformed JSON, or invalid SHAP parameters (`samples < 0` or `ridge < 0` / non-finite) |
| `404 Not Found` | Unknown model ID |

### 5.4 Streaming Inference (CSV / JSON-lines)

Process many samples in a single request. The server returns results as a
[Server-Sent Events](https://developer.mozilla.org/en-US/docs/Web/API/Server-sent_events)
stream emitting structured JSON objects — one `data:` line per input sample.
Append `?explain=true` to include explanations in each streaming event.

```
POST /v1/smile/{id}/stream
Content-Type: text/plain          ← CSV mode
Content-Type: application/json   ← JSON-lines mode
```

#### CSV mode (`text/plain`)

Each non-blank line is a comma-separated row of feature values in the **same
column order as the model schema** (alphabetical by field name, as shown by
`GET /v1/smile/{id}`).

```shell
cat iris.csv | curl -X POST \
  -H "Content-Type: text/plain" \
  --data-binary @- \
  http://localhost:8080/v1/smile/iris_random_forest/stream
```

Where `iris.csv` might contain:

```
5.1,3.5,1.4,0.2
6.7,3.0,5.2,2.3
5.8,2.7,4.1,1.0
```

The response stream (SSE format emitting JSON payloads):

```
data: {"prediction":0,"probabilities":[0.960,0.021,0.019]}

data: {"prediction":2,"probabilities":[0.012,0.051,0.937]}

data: {"prediction":1,"probabilities":[0.031,0.752,0.217]}
```

#### JSON-lines mode (`application/json`)

Each non-blank line must be a complete JSON object (one per line).
This is more verbose but supports named fields in any order. Each sample can also independently include `"enableExplanations": true`.

```shell
cat iris.jsonl | curl -X POST \
  -H "Content-Type: application/json" \
  --data-binary @- \
  http://localhost:8080/v1/smile/iris_random_forest/stream
```

Where `iris.jsonl` contains:

```json
{"sepallength":5.1,"sepalwidth":3.5,"petallength":1.4,"petalwidth":0.2}
{"sepallength":6.7,"sepalwidth":3.0,"petallength":5.2,"petalwidth":2.3,"enableExplanations":true}
```

### 5.5 Online Learning Updates

Models that support online learning (`model.isOnline() == true`, reported as `"online": true` by `GET /v1/smile/{id}`) can be updated incrementally at runtime without full retraining. This includes all `VectorQuantizerModel` algorithms (`som`, `neural-gas`, `growing-neural-gas`, `neural-map`, `birch`) as well as online supervised models (such as `logistic`, `mlp`, and `ols --recursive`).

Online update endpoints are restricted to `localhost` (`127.0.0.1` / `::1`) via `@LocalhostOnly`. Non-localhost requests are rejected with **HTTP 403 Forbidden**. Calling `/update` on a model that does not support online learning returns **HTTP 400 Bad Request**.

#### Single observation update (JSON)

```
POST /v1/smile/{id}/update?persist=false
Content-Type: application/json
```

- `persist` *(optional, default `false`)*: When `true`, writes the updated in-memory model back to its `.sml` file on disk after applying the update.
- For **unsupervised online models** (`VectorQuantizerModel`), the JSON object contains the input feature fields defined in the model schema.
- For **supervised online models** (`ClassificationModel`, `RegressionModel`), the JSON object must also include the target value under the response column name (or `"y"` / `"target"`).

```shell
# Unsupervised online update (SOM vector quantizer) and persist to disk
curl -X POST "http://localhost:8080/v1/smile/iris_som/update?persist=true" \
  -H "Content-Type: application/json" \
  -d '{
    "sepallength": 5.1,
    "sepalwidth":  3.5,
    "petallength": 1.4,
    "petalwidth":  0.2
  }'
```

```json
{
  "status": "updated",
  "id": "iris_som",
  "updated": 1,
  "persisted": true,
  "timestamp": 1728087390
}
```

```shell
# Supervised online update (Logistic Regression with response column "class")
curl -X POST http://localhost:8080/v1/smile/iris_logit/update \
  -H "Content-Type: application/json" \
  -d '{
    "sepallength": 5.1,
    "sepalwidth":  3.5,
    "petallength": 1.4,
    "petalwidth":  0.2,
    "class":       0
  }'
```

#### Batch / streaming online update (CSV / JSON-lines)

```
POST /v1/smile/{id}/update/stream?persist=false
Content-Type: text/plain          ← CSV mode
Content-Type: application/json   ← JSON-lines mode
```

Processes multiple observations sequentially and optionally persists the model once at the end of the batch. In CSV mode (`text/plain`), features must appear in alphabetical schema column order; for supervised models, the target value must be in the column immediately following the schema fields.

```shell
cat new_samples.csv | curl -X POST \
  -H "Content-Type: text/plain" \
  --data-binary @- \
  "http://localhost:8080/v1/smile/iris_som/update/stream?persist=true"
```

```json
{
  "status": "updated",
  "id": "iris_som",
  "updated": 2,
  "persisted": true,
  "timestamp": 1728087395
}
```

### 5.6 Model IDs, Versions, Aliases, and `models.json`

Every `.sml` and `.onnx` model is identified by a structured `(slug, version)` pair:

- **Slug** (`^[a-zA-Z0-9][a-zA-Z0-9._-]{0,127}$`): the public model identifier used in `/v1/models`, `/v1/smile/{slug}`, and `/v1/onnx/{slug}`.
- **Version** (`^[a-zA-Z0-9][a-zA-Z0-9._+-]{0,63}$`): numeric or SemVer version string (default `"1"`), ordered with numeric/SemVer precedence (`2 < 10`, `1.2.0-rc1 < 1.2.0 < 1.10.0`).
- **Resolution precedence**:
  1. Explicit override via `POST /v1/models/load` (`slug`, `version`) or single-model `served-model-id`
  2. Declarative `models.json` manifest
  3. Versioned directory structure (`<dir>/<slug>/<version>/<file>.(sml|onnx)`)
  4. Embedded metadata (`Model.ID` / `Model.VERSION` for `.sml`; custom metadata `id`/`name` & `version` or protobuf `model_version > 0` for `.onnx`)
  5. File name stem and version `"1"` (e.g. `iris_random_forest.sml` → slug `iris_random_forest`, version `"1"`)

#### Versioned directory layout & `models.json`

A model directory may mix flat files, versioned subdirectories (`<slug>/<version>/<artifact>`), and an optional `models.json` manifest:

```json
{
  "auto_discover": true,
  "models": [
    {
      "slug": "fraud",
      "kind": "sml",
      "versions": {
        "1": "fraud_rf.sml",
        "2": "fraud_gb.sml"
      },
      "default": "1",
      "aliases": {
        "stable": "1",
        "canary": "2"
      }
    },
    {
      "slug": "vision-cls",
      "kind": "onnx",
      "path": "squeezenet.onnx",
      "version": "1.0"
    }
  ]
}
```

Set `"auto_discover": false` to restrict loading strictly to models declared in `models.json`.

#### Addressing versions and mutable aliases

| Route | Behavior |
|---|---|
| `/v1/{smile,onnx}/{slug}` | Routes to the slug's `default` alias (pinned version, or highest loaded version `latest` when unpinned) |
| `/v1/{smile,onnx}/{slug}/versions` | Lists loaded `versions`, `default`, `latest`, and `aliases` |
| `/v1/{smile,onnx}/{slug}/versions/{version}` | Pins a specific version (also supports `/health`, `/stream`, `/reload`, `/unload`, and `/update`) |
| `/v1/{smile,onnx}/{slug}/aliases/{alias}` | Routes via `default`, reserved `latest`, or a custom alias (`canary`, `stable`, …) |
| `PUT /v1/{smile,onnx}/{slug}/aliases/{alias}` | Assigns or promotes an alias (`{"version": "2"}`), including `default` (`@LocalhostOnly`) |
| `DELETE /v1/{smile,onnx}/{slug}/aliases/{alias}` | Removes a custom alias, or unpins `default` back to tracking `latest` (`@LocalhostOnly`) |

Every inference and metadata response includes `X-Model-Id` and `X-Model-Version` headers identifying the concrete artifact served.

### 5.7 Model Health and Metrics

Inspect the operational health, in-flight request concurrency, throughput, and
inference latency of a loaded SMILE model.

#### Health status

```
GET /v1/smile/{id}/health
```

```shell
curl http://localhost:8080/v1/smile/iris_random_forest/health
```

```json
{
  "id": "iris_random_forest",
  "status": "ACTIVE",
  "in_flight_requests": 0,
  "uptime_seconds": 182
}
```

- `status`: `ACTIVE`, `UNLOADING`, or `UNLOADED`. When `UNLOADING` or `UNLOADED`, incoming requests receive `503 Service Unavailable`.
- `in_flight_requests`: Number of active inference calls currently executing against this model.
- `uptime_seconds`: Time elapsed since the model was loaded.

#### Metrics and latency

Per-model metrics are exposed through the unified Prometheus endpoint
`GET /q/metrics` (see [§1.4](#14-health-and-metrics-endpoints)), not a
per-model JSON endpoint. Every series carries a `model_id` label.

```shell
curl http://localhost:8080/q/metrics | grep 'serve_smile_.*iris_random_forest'
```

| Metric | Type | Description |
|---|---|---|
| `serve_smile_requests_total` | counter | Total inference requests |
| `serve_smile_failed_requests_total` | counter | Failed inference requests |
| `serve_smile_successful_requests` | gauge | Successful inference requests |
| `serve_smile_in_flight_requests` | gauge | In-flight inference requests |
| `serve_smile_uptime_seconds` | gauge | Seconds since the model was loaded |
| `serve_smile_throughput_requests_per_second` | gauge | Average requests per second since load |
| `serve_smile_mean_latency_seconds` | gauge | Mean inference latency |
| `serve_smile_min_latency_seconds` | gauge | Minimum inference latency |
| `serve_smile_max_latency_seconds` | gauge | Maximum inference latency |

ONNX models expose the same set under the `serve_onnx_*` namespace.

### 5.8 Model Lifecycle Control (Reload & Unload)

Administrative endpoints for reloading or unloading models are restricted to
`localhost` (`127.0.0.1` / `::1`) via `@LocalhostOnly` to prevent unauthorized
remote manipulation. Non-localhost requests are rejected with **HTTP 403 Forbidden**.

#### Reload model from disk

Reloads the model from its backing `.sml` file on disk. If the file was updated,
the new model atomically replaces the active instance. If the model was previously
unloaded, it is restored into active memory:

```
POST /v1/smile/{id}/reload
```

```shell
curl -X POST http://localhost:8080/v1/smile/iris_random_forest/reload
```

```json
{
  "status": "reloaded",
  "id": "iris_random_forest",
  "path": "/model/iris_random_forest.sml",
  "algorithm": "random-forest",
  "timestamp": 1728087382
}
```

#### Unload model from memory

Removes a model from active memory to free RAM. The service transitions the
model state to `UNLOADING`, stops accepting new requests (returning `503`), and
gracefully waits for in-flight requests to finish:

```
POST /v1/smile/{id}/unload?timeout=10
```

- `timeout` *(optional, default `10`)*: Maximum seconds to wait for active in-flight requests to complete.

```shell
curl -X POST "http://localhost:8080/v1/smile/iris_random_forest/unload?timeout=5"
```

```json
{
  "status": "unloaded",
  "id": "iris_random_forest",
  "drained": true,
  "timestamp": 1728087400
}
```

After unloading, subsequent inference requests to this model ID return **HTTP 404 Not Found**.
The model can be brought back into memory at any time by calling `/reload` or `/models/load`.

---

## 6. ONNX Inference API

The ONNX endpoint exposes any model in the
[ONNX open format](https://onnx.ai/) through SMILE's native ONNX Runtime
binding (`smile.onnx`). This covers models exported from PyTorch, TensorFlow,
scikit-learn (via `sklearn-onnx`), and many other frameworks.

### 6.1 Model Format

At startup, `OnnxService` scans the folder specified by the property
`smile.onnx.model`. Every `.onnx` file found is loaded into an
`InferenceSession`. The model ID is the file name without
the `.onnx` extension (e.g., `resnet50.onnx` → ID `resnet50`).

**Native library:** the ONNX Runtime shared library
(`libonnxruntime.so` / `libonnxruntime.dylib` / `onnxruntime.dll`) must be
on the OS library search path, and the JVM must
include `--enable-native-access=ALL-UNNAMED`. If the library is missing,
startup continues without ONNX models (endpoints return 404) rather than
aborting the whole serve process. Download pre-built binaries from the
[ORT releases](https://github.com/microsoft/onnxruntime/releases) page.

### 6.2 Get ONNX Model Info

Returns graph metadata and the typed, shaped input/output node descriptors.
Use `GET /v1/models` to discover loaded model IDs.

```
GET /v1/onnx/{id}
```

```shell
curl http://localhost:8080/v1/onnx/resnet50
```

```json
{
  "id": "resnet50",
  "graphName": "ResNet50",
  "description": "Image classification model",
  "version": 1,
  "inputs": [
    {
      "name": "input",
      "onnxType": "TENSOR",
      "elementType": "FLOAT",
      "shape": [1, 3, 224, 224]
    }
  ],
  "outputs": [
    {
      "name": "output",
      "onnxType": "TENSOR",
      "elementType": "FLOAT",
      "shape": [1, 1000]
    }
  ],
  "customMeta": {}
}
```

A shape value of `-1` means that dimension is **dynamic** (determined at
inference time from the input data).

### 6.3 Single Inference (JSON)

```
POST /v1/onnx/{id}
Content-Type: application/json
```

The request body is a JSON object mapping each **input name** to a **flat
JSON array** of numbers or strings. The server constructs the required ORT tensor from the
declared element type and shape.

**Example — image classification (resnet50, 1×3×224×224 = 150528 floats):**

```shell
curl -X POST http://localhost:8080/v1/onnx/resnet50 \
  -H "Content-Type: application/json" \
  -d '{"input": [0.485, 0.456, 0.406, ...]}'
```

The Infer UI image path resizes to the model’s H×W, scales to `[0, 1]`, then
applies ImageNet channel normalization `(x - mean) / std` with
`mean=[0.485, 0.456, 0.406]`, `std=[0.229, 0.224, 0.225]` (NCHW or NHWC as
declared). When posting tensors yourself, use the same layout and
normalization the model was trained with.

Response — a JSON object mapping each **output name** to a flat array of
**raw logits** (not probabilities) or strings. ImageNet classifiers from the ONNX Model
Zoo typically omit a Softmax node; apply `MathEx.softmax` before interpreting
scores as class probabilities (same as `InferenceSessionTest` in `core`).

```json
{
  "output": [0.001, 0.002, 0.872, 0.003, ...]
}
```

**Multi-input model example:**

```shell
curl -X POST http://localhost:8080/v1/onnx/bert_classifier \
  -H "Content-Type: application/json" \
  -d '{
    "input_ids":      [101, 2054, 2003, 1996, 3007, 1997, 2605, 1029, 102],
    "attention_mask": [1,   1,    1,    1,    1,    1,    1,    1,    1  ],
    "token_type_ids": [0,   0,    0,    0,    0,    0,    0,    0,    0  ]
  }'
```

**String input model example (e.g. scikit-learn pipeline with categorical string features or text inputs):**

```shell
curl -X POST http://localhost:8080/v1/onnx/pipeline_classifier \
  -H "Content-Type: application/json" \
  -d '{
    "category": ["electronics", "apparel"],
    "rating":   [4.5, 3.0]
  }'
```

**Supported input element types:**

| ONNX type | JSON values | ORT type |
|---|---|---|
| `FLOAT` | numbers | `float[]` |
| `DOUBLE` | numbers | `double[]` |
| `INT32` | integers | `int[]` |
| `INT64` | integers | `long[]` |
| `INT8` / `UINT8` / `BOOL` | integers (0/1 for bool) | `byte[]` |
| `STRING` | strings | `String[]` |

**Error responses:**

| HTTP | Cause |
|---|---|
| `400 Bad Request` | Missing input, wrong element count, type mismatch |
| `404 Not Found` | Unknown model ID |

### 6.4 Streaming Inference

Identical in structure to the classic ML streaming endpoint but returns
JSON objects:

```
POST /v1/onnx/{id}/stream
Content-Type: text/plain          ← CSV floats for single-input models
Content-Type: application/json   ← JSON-lines for multi-input models
```

**CSV (single-input models only):**

```shell
cat features.csv | curl -X POST \
  -H "Content-Type: text/plain" \
  --data-binary @- \
  http://localhost:8080/v1/onnx/my_classifier/stream
```

Each response line is a compact JSON object:

```
data: {"output":[0.02,0.95,0.03]}

data: {"output":[0.88,0.07,0.05]}
```

**JSON-lines (any number of inputs):**

```shell
cat samples.jsonl | curl -X POST \
  -H "Content-Type: application/json" \
  --data-binary @- \
  http://localhost:8080/v1/onnx/bert_classifier/stream
```

### 6.5 Tensor Types and Shape Resolution

The server automatically resolves the ORT tensor shape from the model's
declared input shape and the actual array length:

- **Fully static shape** (no `-1` dimensions) — the array length must exactly
  match the product of all dimensions. A mismatch returns HTTP 400.
- **Single dynamic dimension** — the unknown dimension is inferred as
  `arrayLength / product(staticDimensions)`. For example, a declared shape
  `[-1, 3, 224, 224]` with 150528 elements resolves to `[1, 3, 224, 224]`.
- **Multiple dynamic dimensions** — the shape is set to `[1, arrayLength]`.
- **No shape info** — the shape is set to `[1, arrayLength]`.

### 6.6 ONNX Model Health and Metrics

Inspect the operational state, active in-flight count, and execution performance
of an ONNX model.

#### Health status

```
GET /v1/onnx/{id}/health
```

```shell
curl http://localhost:8080/v1/onnx/resnet50/health
```

```json
{
  "id": "resnet50",
  "status": "ACTIVE",
  "in_flight_requests": 0,
  "uptime_seconds": 95
}
```

#### Metrics and latency

Per-model metrics are exposed through the unified Prometheus endpoint
`GET /q/metrics` (see [§1.4](#14-health-and-metrics-endpoints)), not a
per-model JSON endpoint. Every series carries a `model_id` label.

```shell
curl http://localhost:8080/q/metrics | grep 'serve_onnx_.*resnet50'
```

| Metric | Type | Description |
|---|---|---|
| `serve_onnx_requests_total` | counter | Total inference requests |
| `serve_onnx_failed_requests_total` | counter | Failed inference requests |
| `serve_onnx_successful_requests` | gauge | Successful inference requests |
| `serve_onnx_in_flight_requests` | gauge | In-flight inference requests |
| `serve_onnx_uptime_seconds` | gauge | Seconds since the model was loaded |
| `serve_onnx_throughput_requests_per_second` | gauge | Average requests per second since load |
| `serve_onnx_mean_latency_seconds` | gauge | Mean inference latency |
| `serve_onnx_min_latency_seconds` | gauge | Minimum inference latency |
| `serve_onnx_max_latency_seconds` | gauge | Maximum inference latency |

### 6.7 ONNX Model Lifecycle Control (Reload & Unload)

Like the SMILE model control endpoints, ONNX model administrative endpoints are
restricted to `localhost` (`127.0.0.1` / `::1`) via `@LocalhostOnly`. Remote
calls return **HTTP 403 Forbidden**.

#### Reload ONNX model from disk

Re-opens and reconstructs the native ONNX Runtime `InferenceSession` from the
backing `.onnx` file on disk, atomically updating the model and closing the old
session:

```
POST /v1/onnx/{id}/reload
```

```shell
curl -X POST http://localhost:8080/v1/onnx/resnet50/reload
```

```json
{
  "status": "reloaded",
  "id": "resnet50",
  "path": "/model/resnet50.onnx",
  "timestamp": 1728087450
}
```

#### Unload ONNX model from memory

Transitions the model to `UNLOADING`, waits for any active inference runs to
drain, closes the native session to free native memory/GPU resources, and removes
it from active memory:

```
POST /v1/onnx/{id}/unload?timeout=10
```

```shell
curl -X POST "http://localhost:8080/v1/onnx/resnet50/unload?timeout=5"
```

```json
{
  "status": "unloaded",
  "id": "resnet50",
  "drained": true,
  "timestamp": 1728087460
}
```

---

## 7. LLM Chat API

SMILE Serve includes a Java implementation of
[Llama 3](https://github.com/haifengl/smile/tree/master/deep/src/main/java/smile/llm/llama)
for on-premise LLM inference. The chat API is designed to be compatible with
the OpenAI Chat Completions interface.

The LLM is optional: if the path specified by the property `smile.chat.model`
does not exist on the file system (and cannot be resolved via Hugging Face /
OGA), `ChatService` starts in an *unavailable* state and every request to the
chat endpoints returns **HTTP 503 Service Unavailable**.

**Backend selection:** with CUDA and a builtin Llama/Qwen/MiniMax/DeepSeek checkpoint, serve uses
the Torch path + continuous batching. Otherwise it falls back to ONNX Runtime
GenAI (`GenAiChatModel`) when the model is already GenAI-ready
(`genai_config.json` at the repo root or under provider folders such as
`cuda/cuda-int4-…/`, or a prior Olive cache under `{SMILE_CACHE}/olive`). Serve
does **not** run Olive at startup — convert offline with `smile.serve.chat.Olive`
(see `smile.chat.oga.*`). Tools input / structured `tool_calls` output work on
the serial GenAI path; multimodal GenAI materializes media to temp files. See
[deep/ONNX_GENAI.md](../deep/ONNX_GENAI.md).

There are therefore two ways to run a chat model:

- **Native (LibTorch) path** — the built-in `smile.llm` implementations of
  **Llama-3.1** and **Qwen3.8/3.5** (Gated DeltaNet hybrid), with continuous
  batching, KV-cache prefix reuse, quantization, tensor parallelism, and MTP
  speculative decoding. Use this when your checkpoint is one of those families
  and you have CUDA GPUs.
- **ONNX Runtime GenAI path** — any model already packaged for ONNX Runtime
  GenAI (a directory containing `genai_config.json`). This is how you serve
  **every other model family** (Phi, Mistral, Gemma, Granite, gpt-oss, …)
  without a SMILE-native implementation, on CPU, CUDA, DirectML, or the NPU
  execution providers.

### 7.1 Supported Models

The native path covers **Llama-3.1**, **Qwen3.8/3.5**, **MiniMax-M3.1-Flash / M3**,
**DeepSeek-V4.1**, **GLM-5.3-Flash**, **Inkling-2-Mini / Inkling-2-Small** and [MiniCPM-OCR](#ocr) checkpoints (see
[§2](#2-llm-decode-benchmarks) for benchmarks and
[deep/LLM.md](../deep/LLM.md) for the implementation). Every other family is
served through ONNX Runtime GenAI and requires only a GenAI-ready package —
either published on the Hugging Face Hub, converted offline with Olive
(`smile.serve.chat.Olive`; see [deep/ONNX_GENAI.md](../deep/ONNX_GENAI.md)), or built
with the ONNX Runtime GenAI
[model builder](https://github.com/microsoft/onnxruntime-genai/tree/main/src/python/py/models).

Pass any of these Hugging Face repo ids (or a local directory) straight to
`smile.chat.model`:

```shell
./gradlew :serve:quarkusDev "-Dsmile.chat.model=microsoft/Phi-4-mini-instruct-onnx"
```

**Language models** (decoder-only). The GenAI runtime dispatches on the
architecture recorded in `genai_config.json`; the checkpoint below is a
known-good, GenAI-ready package for each family.

| Family | ONNX Runtime GenAI architecture | Example GenAI-ready checkpoint |
|---|---|---|
| Phi (3 / 3.5 / 4) | `phi3` | [microsoft/Phi-4-mini-instruct-onnx](https://huggingface.co/microsoft/Phi-4-mini-instruct-onnx), [microsoft/Phi-3.5-mini-instruct-onnx](https://huggingface.co/microsoft/Phi-3.5-mini-instruct-onnx), [microsoft/phi-4-onnx](https://huggingface.co/microsoft/phi-4-onnx) |
| Phi reasoning | `phi3` | [microsoft/Phi-4-reasoning-onnx](https://huggingface.co/microsoft/Phi-4-reasoning-onnx), [microsoft/Phi-4-mini-reasoning-onnx](https://huggingface.co/microsoft/Phi-4-mini-reasoning-onnx) |
| Llama (2 / 3 / 3.1 / 3.2) | `llama` | [onnx-community/Llama-3.2-3B-Instruct-GENAI-ONNX](https://huggingface.co/onnx-community/Llama-3.2-3B-Instruct-GENAI-ONNX) |
| Mistral | `mistral` | [onnx-community/Mistral-7B-Instruct-v0.3](https://huggingface.co/onnx-community/Mistral-7B-Instruct-v0.3), [microsoft/mistral-7b-instruct-v0.2-ONNX](https://huggingface.co/microsoft/mistral-7b-instruct-v0.2-ONNX) |
| Qwen (2.5 / 3 / 3.5 / 3.6) | `qwen2` / `qwen3` | [onnx-community/Qwen3-1.7B-ONNX](https://huggingface.co/onnx-community/Qwen3-1.7B-ONNX), [onnx-community/Qwen3.6-27B-Onnx](https://huggingface.co/onnx-community/Qwen3.6-27B-Onnx) |
| Gemma (2 / 3) | `gemma2` / `gemma3` | [Arm/gemma-3-1b-instruct-onnx-genai-int4-emb-int8](https://huggingface.co/Arm/gemma-3-1b-instruct-onnx-genai-int4-emb-int8) |
| Granite (3.x / 4.x) | `granite` | [onnx-community/Granite-4.1-3b-Onnx](https://huggingface.co/onnx-community/Granite-4.1-3b-Onnx), [onnx-community/Granite-4.1-8b-Onnx](https://huggingface.co/onnx-community/Granite-4.1-8b-Onnx) |
| gpt-oss | `gpt_oss` | [onnx-community/gpt-oss-20b-ONNX](https://huggingface.co/onnx-community/gpt-oss-20b-ONNX) |
| DeepSeek (R1 distill) | `deepseek` | [onnxruntime/DeepSeek-R1-Distill-ONNX](https://huggingface.co/onnxruntime/DeepSeek-R1-Distill-ONNX) |
| InternLM2 | `internlm2` | [onnx-community/InternLM2-ONNX](https://huggingface.co/onnx-community/InternLM2-ONNX) |
| ChatGLM (2 / 3) | `chatglm` | [amd/chatglm3-6b-onnx-ryzenai-npu](https://huggingface.co/amd/chatglm3-6b-onnx-ryzenai-npu) |
| Nemotron | `nemotron` | [onnx-community/Nemotron-Cascade-8B](https://huggingface.co/onnx-community/Nemotron-Cascade-8B), [onnx-community/OpenReasoning-Nemotron-7B](https://huggingface.co/onnx-community/OpenReasoning-Nemotron-7B) |
| ERNIE 4.5 | `ernie4_5` | [Prince-1/ERNIE-4.5-0.3B-Onnx](https://huggingface.co/Prince-1/ERNIE-4.5-0.3B-Onnx) |
| Fara | `fara` | [onnx-community/Fara-7B-Onnx](https://huggingface.co/onnx-community/Fara-7B-Onnx) |
| SmolLM3 | `smollm3` | (build from [HuggingFaceTB/SmolLM3-3B](https://huggingface.co/HuggingFaceTB/SmolLM3-3B) with the model builder) |

**Vision-language models.** `GenAiChatModel` accepts local image/audio paths
through `MultiModalProcessor`; serve materializes data-URL / HTTP media to temp
files first.

| Family | ONNX Runtime GenAI architecture | Example GenAI-ready checkpoint |
|---|---|---|
| Phi-3 Vision / Phi-4 multimodal | `phi3v` | [microsoft/Phi-3.5-vision-instruct-onnx](https://huggingface.co/microsoft/Phi-3.5-vision-instruct-onnx), [microsoft/Phi-4-multimodal-instruct-onnx](https://huggingface.co/microsoft/Phi-4-multimodal-instruct-onnx) |
| Qwen-VL / Qwen2.5-VL / Qwen3-VL | `qwen2_vl` | (build with the model builder from the Qwen VL checkpoints) |

**Audio models.** Whisper speech recognition is supported by the runtime;
select it outside the chat API (the chat endpoint is text-only).

| Family | ONNX Runtime GenAI architecture | Example GenAI-ready checkpoint |
|---|---|---|
| Whisper | `whisper` | [tonythethompson/Whisper-Tiny-GenAI-ONNX](https://huggingface.co/tonythethompson/Whisper-Tiny-GenAI-ONNX), [tonythethompson/whisper-large-v3-genai](https://huggingface.co/tonythethompson/whisper-large-v3-genai) |

> The architecture list mirrors the upstream ONNX Runtime GenAI
> [supported models](https://microsoft-onnxruntime-genai-88.mintlify.app/concepts/models#language-models)
> and model-builder support matrix; the checkpoint ids are Hub repositories that
> ship `genai_config.json`. Star counts, file layouts, and provider folders vary
> per repo — `GenAiModelPaths` auto-detects the nested package
> (CUDA / DirectML / CPU) that matches your execution provider.

### 7.2 List models

```
GET /v1/models
```

OpenAI-compatible catalog of **all** loaded models — chat LLMs, ONNX graphs,
and SMILE {@code .sml} models
([List models](https://developers.openai.com/api/reference/resources/models/methods/list)).

Inference still uses type-specific paths:
`/v1/chat/completions`, `/v1/onnx/{id}`, `/v1/smile/{id}`.

```shell
curl http://localhost:8080/v1/models
```

```json
{
  "object": "list",
  "data": [
    {
      "id": "meta-llama/Llama-3.1-8B-Instruct",
      "object": "model",
      "created": 1741900000,
      "owned_by": "meta-llama",
      "shutdown_date": null,
      "kind": "LLM",
      "family": "meta/llama3"
    },
    {
      "id": "iris_random_forest",
      "object": "model",
      "created": 1710000000,
      "owned_by": "Unknown",
      "shutdown_date": null,
      "kind": "SMILE",
      "family": "random-forest"
    },
    {
      "id": "resnet50",
      "object": "model",
      "created": 1710000000,
      "owned_by": "Unknown",
      "shutdown_date": null,
      "kind": "ONNX"
    }
  ]
}
```

`kind` values (`ModelKind` enum):

- **`SMILE`** — serialized SMILE `.sml` models (`family` populated from the model algorithm, e.g. `random-forest`, `cart`, `logistic`, `kmeans`, `som`, `isolation-forest`)
- **`ONNX`** — ONNX Runtime graphs (optional `family` populated from ONNX custom metadata `family`, `architecture`, or `algorithm` when present)
- **`LLM`** — chat / completion models (`family` populated from `LanguageModel.family()`, e.g. `meta/llama3`, `alibaba/qwen3.5`)
- **`EMBEDDING`** — text / multimodal embedding models
- **`RERANK`** — cross-encoder / passage reranking models
- **`ASR`** — automatic speech recognition (speech-to-text) models
- **`TTS`** — text-to-speech synthesis models

`owned_by` rules:

- **Chat (HF):** first segment of the repo id (`meta-llama/...` → `meta-llama`)
- **Chat (local):** first segment of `Llama.family()` (`meta/llama3` → `meta`)
- **SMILE `.sml`:** tag `author`, else `owner`; otherwise `Unknown`
- **ONNX:** custom metadata `author`/`owner` when present; otherwise `Unknown`

### 7.3 Retrieve model

```
GET /v1/models/{id}
```

OpenAI-compatible
[retrieve model](https://developers.openai.com/api/reference/resources/models/methods/retrieve).
Returns the same base `ModelObject` fields as list entries, plus an optional
type-specific detail block. Does **not** run inference — use
`/chat/completions`, `/onnx/{id}`, or `/smile/{id}` for that.

Ids may contain slashes (e.g. Hugging Face repo ids).

| `kind` | Extra field | Contents |
|---|---|---|
| `SMILE` | `smile` | `formula`, `schema`, `tags`, `train` / `validation` / `test` metrics or model summary (finite values only) |
| `ONNX` | `onnx` | producer, domain, graph info, I/O shapes, custom metadata from the `.onnx` file |
| `LLM` | `llm` | family, source (`local`/`huggingface`), architecture from `config.json` / `params.json` |

For SMILE `.sml` models, `smile.train` reports summary metrics specific to the model family:
- **`ClassificationModel`:** `fit_time`, `score_time`, `size`, `error`, `accuracy`, `sensitivity`, `specificity`, `precision`, `f1`, `mcc`, `auc`, `logloss`, `cross_entropy`
- **`RegressionModel`:** `fit_time`, `score_time`, `size`, `rss`, `mse`, `rmse`, `mad`, `r2`
- **`ClusteringModel`:** `k`, `size`, `distortion`, `cluster_sizes`, `distortions`
- **`VectorQuantizerModel`:** `online`, plus `nrow`, `ncol`, `neurons` (for `som`), `neurons` (for `neural-gas`, `growing-neural-gas`, `neural-map`), or `clusters` (for `birch`)
- **`AnomalyModel`:** `threshold`, plus `trees`, `extension_level` (for `isolation-forest`), `k`, `size` (for `lof`), or `support_vectors` (for `ocsvm`)

List responses omit `smile` / `onnx` / `llm` so the catalog stays lean.

```shell
curl http://localhost:8080/v1/models/iris_random_forest
```

```json
{
  "id": "iris_random_forest",
  "object": "model",
  "created": 1710000000,
  "owned_by": "Unknown",
  "shutdown_date": null,
  "kind": "SMILE",
  "family": "random-forest",
  "smile": {
    "formula": "class ~ .",
    "schema": {
      "petallength": { "type": "float", "nullable": false }
    },
    "tags": {},
    "train": {
      "accuracy": 0.97,
      "size": 150
    },
    "validation": null,
    "test": null
  }
}
```

### 7.4 Dynamic Model Loading

Load a new model from disk or Hugging Face Hub dynamically into active memory
without restarting the server process:

```
POST /v1/models/load
Content-Type: application/json
```

This endpoint is restricted to `localhost` (`127.0.0.1` / `::1`) via `@LocalhostOnly`.
Remote requests return **HTTP 403 Forbidden**.

#### Request body fields

| Field | Type | Required | Description |
|---|---|---|---|
| `model` | `string` | **Yes** | Local file or directory path, or Hugging Face repo ID (`owner/name`) |
| `kind` | `string` | No (default `auto`) | Model kind: `sml` / `smile`, `onnx`, `llm` / `chat`, or `auto` |
| `slug` (or `id`) | `string` | No | Explicit model slug override (single-artifact `.sml`/`.onnx` loads) |
| `version` | `string` | No | Explicit model version string (single-artifact `.sml`/`.onnx` loads) |
| `alias` / `aliases` | `string` / `string[]` | No | Optional alias(es) to bind to the loaded version |
| `set_default` | `boolean` | No | `true` pins `default` to this version; `false` pins the existing default so this version does not hijack default traffic |
| `config` | `object` | No | Serving configuration overrides (chat and ONNX GenAI models only) |

#### Conflict handling (409 Conflict)

To maintain a clean API contract without overlapping responsibilities, `POST /v1/models/load`
strictly rejects any model whose ID is already loaded in active memory with **HTTP 409 Conflict**:

```json
{
  "error": "Model 'iris_random_forest' is already loaded. Use POST /v1/smile/iris_random_forest/reload to refresh it, or unload it first."
}
```

#### Examples

**1. Load a SMILE `.sml` model:**

```shell
curl -X POST http://localhost:8080/v1/models/load \
  -H "Content-Type: application/json" \
  -d '{"model": "/model/iris_random_forest.sml", "kind": "smile"}'
```

```json
{
  "status": "loaded",
  "kind": "sml",
  "model": "/model/iris_random_forest.sml",
  "ids": ["iris_random_forest"],
  "id": "iris_random_forest",
  "algorithm": "random-forest"
}
```

**2. Load an ONNX model:**

```shell
curl -X POST http://localhost:8080/v1/models/load \
  -H "Content-Type: application/json" \
  -d '{"model": "/model/resnet50.onnx", "kind": "onnx"}'
```

```json
{
  "status": "loaded",
  "kind": "onnx",
  "model": "/model/resnet50.onnx",
  "ids": ["resnet50"],
  "id": "resnet50"
}
```

**3. Load a Chat / LLM model with configuration overrides:**

```shell
curl -X POST http://localhost:8080/v1/models/load \
  -H "Content-Type: application/json" \
  -d '{
    "model": "microsoft/Phi-4-mini-instruct-onnx",
    "kind": "chat",
    "config": {
      "devices": "0",
      "max_batch_size": 8,
      "max_seq_len": 4096
    }
  }'
```

```json
{
  "status": "loaded",
  "id": "microsoft/Phi-4-mini-instruct-onnx",
  "kind": "LLM",
  "model": "microsoft/Phi-4-mini-instruct-onnx",
  "source": "huggingface",
  "devices": "0",
  "max_batch_size": 8,
  "max_seq_len": 4096
}
```

### 7.5 Chat Completions

```
POST /v1/chat/completions
Content-Type: application/json
```

Tokens are streamed back as Server-Sent Events when `stream` is true,
or returned as a single OpenAI `chat.completion` JSON object when `stream`
is false or omitted (OpenAI default). The conversation (user message +
assistant reply) is automatically persisted to the configured database after
generation finishes.

Serve runs an {@code InferenceEngine} continuous-batching loop (Fluid Injection
admission, chunked prefill, batched decode, Instant Eviction on abort). Offline
library callers may still use {@code LanguageModel.generate}; HTTP chat always
goes through the engine. Client disconnect on an SSE stream aborts the
{@code GenerationHandle}, which Instant-Evicts that request's KV pages without
stopping peer in-flight generations.

**Request body fields (`snake_case`):**

| Field | Type | Default | Description |
|---|---|---|---|
| `model` | `string` | loaded model | Must match the loaded model id when set (HF repo id or local directory name); omit/empty to use the loaded model |
| `messages` | `Message[]` | *required* | Ordered dialog turns |
| `conversation` | `string` | `null` | Existing conversation id (`conv_<n>`) to append to |
| `max_tokens` | `int` | remaining context | Max new tokens (legacy OpenAI name). Default: `max-model-len − prompt_len` |
| `max_completion_tokens` | `int` | — | Alias for `max_tokens`; takes precedence when set |
| `temperature` | `double` | server default | Sampling temperature (higher = more random). Omit it to use the server default: `smile.chat.temperature`, else `generation_config.json`, else `1.0` |
| `top_p` | `double` | server default | Nucleus-sampling threshold; omit it for the server default (`smile.chat.top-p`, else `generation_config.json`, else `1.0`) |
| `min_p` | `double` | `0` (off) | Tokens less likely than this times the most likely token are not sampled; local models only. Models other than Mistral 5 decode such a sampled request without speculation |
| `logprobs` | `boolean` | `false` | Deliberately not supported: `true` is rejected with HTTP 400. OpenAI offers log-probabilities only on some non-reasoning models and Anthropic's API never has; all models served here are reasoning models, whose hidden reasoning tokens would make per-token log-probabilities misleading |
| `seed` | `long` | `0` | Random seed (0 = non-deterministic) |
| `stream` | `boolean` | `false` | `true` → SSE chunks; `false`/omitted → single `chat.completion` JSON |
| `stream_options` | `object` | _(none)_ | `{"include_usage": true}` adds one last chunk before `data: [DONE]`: `choices` is `[]` and `usage` holds `prompt_tokens`, `completion_tokens` and `total_tokens`. The other chunks carry no `usage` field. Other options are ignored |
| `tools` | `array` | — | OpenAI tool definitions (`type: function`) for Qwen3.8 / Qwen3.5 / Qwen3 |
| `tool_choice` | `string\|object` | `auto` | `auto` / `none` / `required` / `{"type":"function","function":{"name":"…"}}` |
| `parallel_tool_calls` | `boolean` | `true` | Allow multiple tool calls in one assistant turn |

Each `Message` has a `role` (`system`, `user`, `assistant`, or `tool`) and `content`.
Assistant turns may include `tool_calls`; tool-result turns use `role: "tool"` and `tool_call_id`.
Legacy `"ipython"` is accepted as an alias for `"tool"`.

At `temperature` 0 a request sent alone gives the same answer every time. Sent together with others it may differ where
two tokens nearly tie, because GPU arithmetic depends slightly on the batch size.

Images and videos of a message must be inline `data:` URLs. A request may name `http(s)` URLs only with
`smile.serve.allow-remote-media=true`, and local files or `file:` URLs only with `smile.serve.allow-local-media=true`.
Enable these only if every client is trusted: the server fetches or reads whatever the request names.

#### Tool calling (Qwen3.8 / Qwen3.5 / Qwen3)

OpenAI-compatible tool calling is supported for latest Qwen checkpoints (XML
`<tool_call>` format). Clients run tools locally and continue the dialog:

```shell
curl -X POST http://localhost:8080/v1/chat/completions \
  -H "Content-Type: application/json" \
  -d '{
    "messages": [{"role": "user", "content": "What is the weather in SF?"}],
    "tools": [{
      "type": "function",
      "function": {
        "name": "get_current_temperature",
        "description": "Get temperature for a location",
        "parameters": {
          "type": "object",
          "properties": {"location": {"type": "string"}},
          "required": ["location"]
        }
      }
    }],
    "tool_choice": "auto"
  }'
```

A successful tool-call response uses `finish_reason: "tool_calls"` and
`message.tool_calls[]`. Append tool results as `{"role":"tool","tool_call_id":"…","content":"…"}`
and call again for the final answer. Streaming (v1) buffers the completion and
replays `delta.tool_calls` at the end (not token-true XML streaming).

Smoke test with the OpenAI Python SDK:

```shell
python serve/scripts/test_tool_calling.py --base-url http://localhost:8888/v1
```

**Streaming example (`stream: true`):**

```shell
curl -X POST http://localhost:8080/v1/chat/completions \
  -H "Content-Type: application/json" \
  -N \
  -d '{
    "stream": true,
    "messages": [
      {"role": "system",  "content": "You are a helpful assistant."},
      {"role": "user",    "content": "What is the capital of France?"}
    ],
    "max_tokens": 256,
    "temperature": 0.7
  }'
```

The response is an SSE stream of OpenAI-shaped `chat.completion.chunk` JSON
events, terminated by `data: [DONE]`.

**Non-streaming example (`stream` omitted or `false`):**

```shell
curl -X POST http://localhost:8080/v1/chat/completions \
  -H "Content-Type: application/json" \
  -d '{
    "messages": [
      {"role": "user", "content": "What is the capital of France?"}
    ],
    "max_completion_tokens": 256
  }'
```

```json
{
  "id": "chatcmpl-...",
  "object": "chat.completion",
  "created": 1741900000,
  "model": "meta-llama/Llama-3.1-8B-Instruct",
  "choices": [
    {
      "index": 0,
      "message": { "role": "assistant", "content": "Paris." },
      "logprobs": null,
      "finish_reason": "stop"
    }
  ],
  "usage": {
    "prompt_tokens": 20,
    "completion_tokens": 3,
    "total_tokens": 23
  }
}
```

**Example — continue a previous conversation:**

```shell
curl -X POST http://localhost:8080/v1/chat/completions \
  -H "Content-Type: application/json" \
  -N \
  -d '{
    "conversation": 42,
    "messages": [
      {"role": "user", "content": "What about Germany?"}
    ]
  }'
```

### 7.6 Conversation History API

Chat history is stored in a relational database (PostgreSQL in production,
H2 in dev mode). The API base path is `/api/v1/conversations`.

Conversations are **scoped to authenticated users**. Guests (no session) may
still create conversations and chat, but those rows are tied to client IP and
do not appear in the sidebar list until the user signs in (recent guest threads
from the same IP within 24 hours are merged on login).

On **`localhost` or `127.0.0.1`** (any port), the server auto-logs you in as
the local **`me`** account so dev workflows work without OAuth.

#### Authentication

The authentication endpoints manage user identity specifically for conversation
history and personal settings. Note that this is a session-cookie identity
mechanism intended for personal use and UI convenience, not an enterprise
authentication or authorization system: enterprise access control belongs to the
API gateway layer, and ML/ONNX inference endpoints are intentionally unauthenticated
at the engine level.

| Endpoint | Description |
|---|---|
| `GET /api/v1/auth/me` | Current user (`logged_in`, `user` profile) or guest |
| `GET /api/v1/auth/login/google` | Redirect to Google OAuth (requires config below) |
| `GET /api/v1/auth/callback/google` | OAuth callback (sets session cookie) |
| `POST /api/v1/auth/logout` | Clear session |
| `GET /api/v1/users/me` | Profile (authenticated) |
| `PATCH /api/v1/users/me` | Update display name, avatar URL, personal instructions |

Configure Google login in `application.properties` (or env):

```properties
smile.auth.google.client-id=${GOOGLE_CLIENT_ID}
smile.auth.google.client-secret=${GOOGLE_CLIENT_SECRET}
# Optional; default is {origin}/api/v1/auth/callback/google
# smile.auth.google.redirect-uri=https://your-host/api/v1/auth/callback/google
smile.auth.session-secret=${SMILE_SESSION_SECRET}
```

Register the redirect URI in Google Cloud Console. **Personal instructions**
from the user profile are injected as the chat system prompt when logged in.

Create, retrieve, update, and delete follow the
[OpenAI Conversations](https://developers.openai.com/api/reference/resources/conversations)
shapes. Conversation ids are strings of the form `conv_<n>`. List, `PATCH`
(title/pin), and `GET .../items` are smile extensions.

#### List conversations (smile extension, **requires login**)

```
GET /api/v1/conversations?pageIndex=0&pageSize=25&q=search&pinned=true
```

Returns the signed-in user's conversations (title, pinned, updated_at).
Search matches **title and message content**.

```shell
curl "http://localhost:8080/api/v1/conversations?pageSize=10"
```

#### Create a conversation

```
POST /api/v1/conversations
Content-Type: application/json
```

Optional body fields: `metadata` (≤16 string pairs) and `items` (≤20 message
items with `role` + text `content`).

```shell
curl http://localhost:8080/api/v1/conversations \
  -H "Content-Type: application/json" \
  -d '{"metadata":{"topic":"demo"},"items":[{"type":"message","role":"user","content":"Hello!"}]}'
```

```json
{
  "id": "conv_1",
  "object": "conversation",
  "created_at": 1741900000,
  "metadata": {"topic": "demo"}
}
```

#### Retrieve a conversation

```
GET /api/v1/conversations/{conversation_id}
```

#### Update a conversation

```
POST /api/v1/conversations/{conversation_id}
Content-Type: application/json
```

```shell
curl http://localhost:8080/api/v1/conversations/conv_1 \
  -H "Content-Type: application/json" \
  -d '{"metadata":{"topic":"project-x"}}'
```

#### Patch sidebar fields (smile extension, **requires ownership**)

```
PATCH /api/v1/conversations/{conversation_id}
Content-Type: application/json

{"title": "My chat", "pinned": true}
```

#### Delete a conversation

```
DELETE /api/v1/conversations/{conversation_id}
```

```json
{
  "id": "conv_1",
  "object": "conversation.deleted",
  "deleted": true
}
```

#### Get conversation messages (smile extension)

```
GET /api/v1/conversations/{conversation_id}/items?pageIndex=0&pageSize=25
```

Returns the individual message turns (`role` + `content` + `createdAt`)
in chronological order.

```shell
curl http://localhost:8080/api/v1/conversations/conv_42/items
```

```json
[
  { "id": 1, "conversationId": 42, "role": "user",      "content": "What is the capital of France?", "createdAt": "2026-04-15T10:00:00Z" },
  { "id": 2, "conversationId": 42, "role": "assistant", "content": "The capital of France is Paris.", "createdAt": "2026-04-15T10:00:02Z" }
]
```

---

### 7.7 LLM Serving Metrics

LLM serving metrics are exposed through the unified Prometheus endpoint
`GET /q/metrics` (see [§1.4](#14-health-and-metrics-endpoints)). Every series
carries a `model_id` label (the public chat model id, or `unknown` when no model
is loaded). The names follow the Prometheus convention: `_total` counters and
seconds-based histograms.

```shell
curl http://localhost:8080/q/metrics | grep '^serve_llm_'
```

| Metric | Type | Description |
|---|---|---|
| `serve_llm_num_requests_running` | gauge | Chat requests currently running |
| `serve_llm_num_requests_waiting` | gauge | Chat requests waiting for admission |
| `serve_llm_kv_cache_usage_ratio` | gauge | Fraction of KV cache pages in use |
| `serve_llm_prefix_cache_queries_total` | counter | Prompt tokens offered to the prefix cache |
| `serve_llm_prefix_cache_hits_total` | counter | Prompt tokens served from the prefix cache |
| `serve_llm_prompt_tokens_total` | counter | Total prompt tokens processed |
| `serve_llm_generation_tokens_total` | counter | Total generated tokens |
| `serve_llm_request_success_total` | counter | Successful requests, by `finished_reason` |
| `serve_llm_request_prompt_tokens` | histogram | Prompt token count per request |
| `serve_llm_request_generation_tokens` | histogram | Generated token count per request |
| `serve_llm_time_to_first_token_seconds` | histogram | Time to first token |
| `serve_llm_inter_token_latency_seconds` | histogram | Inter-token latency |
| `serve_llm_request_time_per_output_token_seconds` | histogram | Mean time per output token |
| `serve_llm_e2e_request_latency_seconds` | histogram | End-to-end request latency |
| `serve_llm_request_prefill_time_seconds` | histogram | Prefill time (request start to first token) |
| `serve_llm_request_decode_time_seconds` | histogram | Decode time (first token to completion) |

The `serve_llm_request_success_total` counter is labelled by `finished_reason`
(`stop`, `length`, or `tool_calls`).

---

## 8. Web UI

A React-based web interface is bundled via [Quarkus Quinoa](https://quarkiverse.github.io/quarkiverse-docs/quarkus-quinoa/dev/).
It is served from the root URL and provides:

- **Inference UI** (`/infer`) — unified model shell: **collapsible** sidebar lists
  **chat**, **SMILE** (`.sml`), and **ONNX** (`.onnx`) models. Selecting a chat
  model embeds the chat module with a **collapsible right nav** (history, login,
  settings). SMILE models get a schema-driven form; ONNX models get a numeric
  form from tensor shapes, or an image upload when a 4-D vision-like input is
  detected (overrideable).
- **Chat UI** (`/chat`) — standalone chat with the same **right nav panel**
  (New Chat always available; history/login/settings when signed in). Streaming
  tokens, Markdown/math. On localhost, you are auto-signed-in as **`me`**.

Full UI/auth design: [docs/chat-sidebar-plan.md](docs/chat-sidebar-plan.md).

In dev mode the React development server runs on port **5173** and requests
are proxied to the Quarkus backend. The production build (`dist/`) is served
statically by the Quarkus process.

---

## 9. Database

Chat conversation history requires a relational database.

| Profile | Backend | URL |
|---|---|---|
| Production | PostgreSQL | `jdbc:postgresql://localhost:5432/smile` |
| Dev | SQLite | `jdbc:sqlite:./smile_serve.db` |
| Test | H2 (in-memory) | `jdbc:h2:mem:test;DB_CLOSE_DELAY=-1` |

To enable the database in production set:

```properties
quarkus.hibernate-orm.active=true
quarkus.datasource.username=<user>
quarkus.datasource.password=<password>
```

Hibernate ORM uses `drop-and-create` by default. Change the strategy in
production to `update` or `validate`:

```properties
quarkus.hibernate-orm.schema-management.strategy=update
```

The database is **not required** for the ML or ONNX inference endpoints — only
for chat conversation persistence.

---

## 10. Testing

```shell
./gradlew :serve:test
```

Container images can be smoke-tested after a build with `serve/src/test/docker/smoke-test.sh`. It starts the image
with a few tiny models and checks health, Prometheus metrics, the web UI, SMILE prediction with SHAP, LDA (native
BLAS/LAPACK), ONNX inference, the database-backed endpoints, and, optionally, CPU chat completions (streaming and not):

```shell
serve/src/test/docker/smoke-test.sh quarkus/smile-serve-native
serve/src/test/docker/smoke-test.sh quarkus/smile-serve-micro --flavor micro
serve/src/test/docker/smoke-test.sh quarkus/smile-serve-jvm \
    --chat-model microsoft/Phi-4-mini-instruct-onnx --hf-home /path/to/huggingface
```

The `micro` flavor instead checks that the chat and auth endpoints are absent (404). The exit status is non-zero if any
check fails. It needs docker, curl and python3 on the host; the GPU image is not covered.

The test profile (`%test.*`) configures the service with:

- An in-memory H2 database (no external database required).
- A pre-trained iris random forest model from
  `serve/src/test/resources/model/iris_random_forest.sml`.
- The ONNX model path also pointed at the test resources directory
  (no `.onnx` files present by default, so `OnnxService` starts empty).
- The chat model path set to a non-existent path so `ChatService` starts
  gracefully unavailable without attempting to load a GPU model.

The test class `InferenceResourceTest` covers:

| Test | Endpoint | Scenario |
|---|---|---|
| `testGetModelMetadata` | `GET /smile/{id}` | Returns algorithm, schema, and nullability |
| `testGetUnknownModelReturns404` | `GET /smile/{id}` | 404 for unknown ID |
| `testPredictJsonReturnsPredictionAndProbabilities` | `POST /smile/{id}` | Correct label + probabilities |
| `testPredictJsonWithZeroFeaturesReturnsValidPrediction` | `POST /smile/{id}` | Edge case: all-zero features |
| `testPredictJsonMissingFieldReturns400` | `POST /smile/{id}` | 400 for missing field |
| `testPredictUnknownModelReturns404` | `POST /smile/{id}` | 404 for unknown model |
| `testStreamCsvReturnsPredictions` | `POST /smile/{id}/stream` | 3 CSV rows → 3 SSE data lines |
| `testStreamJsonLinesReturnsPredictions` | `POST /smile/{id}/stream` | 2 JSON-lines → 2 SSE data lines |
| `testStreamCsvTooFewColumnsEmitsNoPredictions` | `POST /smile/{id}/stream` | Bad CSV closes stream |
| `testStreamUnknownModelReturns404` | `POST /smile/{id}/stream` | 404 before stream starts |

---

## API Quick Reference

### Operational — `/q`

| Method | Path | Description |
|---|---|---|
| `GET` | `/q/health` | Aggregate health check (SmallRye Health) |
| `GET` | `/q/health/live` | Liveness probe for Kubernetes `livenessProbe` |
| `GET` | `/q/health/ready` | Readiness probe for Kubernetes `readinessProbe` |
| `GET` | `/q/health/started` | Startup probe |
| `GET` | `/q/metrics` | Prometheus scrape endpoint (all models) |

### Unified Model Catalog — `/v1/models`

| Method | Path | Description |
|---|---|---|
| `GET` | `/v1/models` | List all loaded models — chat, ONNX, SMILE (OpenAI-compatible; one entry per slug with `version` and `versions`) |
| `GET` | `/v1/models/{id}` | Retrieve a model by slug (or HF repo ID) |
| `GET` | `/v1/models/{slug}/versions/{version}` | Retrieve a specific loaded version of a SMILE or ONNX model |
| `GET` | `/v1/models/{slug}/aliases/{alias}` | Retrieve a SMILE or ONNX model version by alias (`default`, `latest`, or custom) |
| `POST` | `/v1/models/load` | Dynamically load a model (`.sml`, `.onnx`, or LLM) into active memory (localhost only) |

### Classic ML — `/v1/smile`

| Method | Path | Description |
|---|---|---|
| `GET` | `/v1/smile/{slug}` | Get default version metadata and schema (also `/versions/{version}`, `/aliases/{alias}`) |
| `GET` | `/v1/smile/{slug}/versions` | List loaded versions, `default`, `latest`, and custom aliases |
| `GET` | `/v1/smile/{slug}/health` | Model health status and active request count (also `/versions/{version}/health`, `/aliases/{alias}/health`) |
| `POST` | `/v1/smile/{slug}` | Single JSON inference (also `/versions/{version}`, `/aliases/{alias}`) |
| `POST` | `/v1/smile/{slug}/stream` | Streaming CSV or JSON-lines inference (also `/versions/{version}/stream`, `/aliases/{alias}/stream`) |
| `POST` | `/v1/smile/{slug}/update` | Online learning single update (also `/versions/{version}/update`, `/aliases/{alias}/update`, plus `/update/stream`; localhost only) |
| `POST` | `/v1/smile/{slug}/reload` | Reload default version from disk (or `/versions/{version}/reload`; localhost only) |
| `POST` | `/v1/smile/{slug}/unload` | Gracefully unload all versions of slug (or `/versions/{version}/unload` for a single version; localhost only) |
| `PUT` | `/v1/smile/{slug}/aliases/{alias}` | Assign or promote an alias (including `default`; localhost only) |
| `DELETE` | `/v1/smile/{slug}/aliases/{alias}` | Remove an alias or unpin `default` back to `latest` (localhost only) |

### ONNX — `/v1/onnx`

| Method | Path | Description |
|---|---|---|
| `GET` | `/v1/onnx/{slug}` | Get graph info, input/output shapes (also `/versions/{version}`, `/aliases/{alias}`) |
| `GET` | `/v1/onnx/{slug}/versions` | List loaded versions, `default`, `latest`, and custom aliases |
| `GET` | `/v1/onnx/{slug}/health` | ONNX model health status and active request count (also `/versions/{version}/health`, `/aliases/{alias}/health`) |
| `POST` | `/v1/onnx/{slug}` | Single JSON inference (also `/versions/{version}`, `/aliases/{alias}`) |
| `POST` | `/v1/onnx/{slug}/stream` | Streaming CSV or JSON-lines inference (also `/versions/{version}/stream`, `/aliases/{alias}/stream`) |
| `POST` | `/v1/onnx/{slug}/reload` | Reload default version from disk (or `/versions/{version}/reload`; localhost only) |
| `POST` | `/v1/onnx/{slug}/unload` | Gracefully unload all versions of slug (or `/versions/{version}/unload` for a single version; localhost only) |
| `PUT` | `/v1/onnx/{slug}/aliases/{alias}` | Assign or promote an alias (including `default`; localhost only) |
| `DELETE` | `/v1/onnx/{slug}/aliases/{alias}` | Remove an alias or unpin `default` back to `latest` (localhost only) |

### LLM Chat — `/v1/chat`

| Method | Path | Description |
|---|---|---|
| `POST` | `/v1/chat/completions` | Chat completion — SSE when `stream: true`, JSON when `stream: false` (OpenAI-compatible) |

### Reranking — `/v1/rerank`, `/v2/rerank`

| Method | Path | Description |
|---|---|---|
| `POST` | `/v1/rerank` | Relevance of documents to a query (Jina's API) |
| `POST` | `/v2/rerank` | The same in Cohere's API |

### Decisions — `/v1/systemone`

| Method | Path | Description |
|---|---|---|
| `POST` | `/v1/systemone` | Probabilities of the answers to named questions about a state (System One API) |

### Web UI, Auth & Conversation History — `/api/v1`

| Method | Path | Description |
|---|---|---|
| `GET` | `/api/v1/auth/me` | Current user (`logged_in`, `user` profile) or guest |
| `GET` | `/api/v1/users/me` | Authenticated user profile (`PATCH` to update) |
| `GET` | `/api/v1/conversations` | List conversations (paginated; smile extension) |
| `GET` | `/api/v1/conversations/{conversation_id}` | Retrieve conversation |
| `POST` | `/api/v1/conversations` | Create conversation |
| `POST` | `/api/v1/conversations/{conversation_id}` | Update conversation metadata |
| `DELETE` | `/api/v1/conversations/{conversation_id}` | Delete conversation |
| `GET` | `/api/v1/conversations/{conversation_id}/items` | List message turns (paginated; smile extension) |
| `GET` | `/api/v1/media/{content_id}` | Retrieve stored multimedia blob |


---

*SMILE Serve is free software under the GNU Affero General Public License v3. For commercial licensing, see https://www.aihalo.dev/licensing.html or contact sales@aihalo.dev.*


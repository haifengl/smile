/*
 * Copyright (c) 2010-2026 Haifeng Li. All rights reserved.
 *
 * SMILE is free software: you can redistribute it and/or modify it
 * under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * SMILE is distributed in the hope that it will be useful, but
 * WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with SMILE.  If not, see <https://www.gnu.org/licenses/>.
 */

/**
 * smile_torch.cpp — Hourglass C API implementation over libtorch.
 *
 * All C handles are thin heap wrappers around the corresponding libtorch
 * C++ objects.  Every public function catches std::exception and stores the
 * message so that callers can retrieve it via smile_last_error().
 */

#define SMILE_TORCH_BUILD

#include "smile_torch.h"
#include <ATen/autocast_mode.h>
#include <torch/csrc/autograd/anomaly_mode.h>
#include <torch/csrc/autograd/autograd.h>
#include <torch/csrc/autograd/engine.h>

// ── libtorch headers ──────────────────────────────────────────────────────────
#include <torch/csrc/api/include/torch/torch.h>
#include <torch/csrc/api/include/torch/nn.h>
#include <torch/csrc/api/include/torch/optim.h>
#include <torch/csrc/api/include/torch/serialize.h>
#include <c10/core/ScalarType.h>
#include <c10/core/Device.h>
#include <c10/core/DeviceType.h>
#include <c10/core/Event.h>
#include <c10/core/impl/DeviceGuardImplInterface.h>
#include <ATen/core/dispatch/Dispatcher.h>
#include <ATen/core/ivalue.h>

// ── standard headers ──────────────────────────────────────────────────────────
#include <cstdlib>
#include <optional>
#include <cstring>
#include <cstdio>
#include <stdexcept>
#include <string>
#include <thread>
#include <memory>
#include <chrono>
#include <vector>
#include <unordered_map>
#include <unordered_set>
#include <optional>
#include <limits>
#include <cmath>
#include <cstring>
#include <atomic>

// ── CUDA introspection (compiled only when CUDA is present) ───────────────────
#ifdef USE_CUDA
#  include <cuda_runtime.h>
#  include <c10/cuda/CUDACachingAllocator.h>
#  include <c10/cuda/CUDAGuard.h>
#  include <ATen/cuda/CUDAContext.h>
#  include <ATen/ops/_scaled_mm_v2.h>
#  include <ATen/BlasBackend.h>
#  include "smile_gated_delta.cuh"
#  ifdef USE_FLASHINFER
#    include "smile_flashinfer_cuda.h"
#    include "smile_flashinfer_workspace.h"
#  endif
#endif

#ifdef USE_NCCL
#  include <nccl.h>
#endif

// =============================================================================
// Error state (thread-local so concurrent callers don't stomp one another)
// =============================================================================

static thread_local std::string g_last_error;

static void set_error(const char *msg) {
    g_last_error = msg ? msg : "(null)";
}
static void set_error(const std::string &msg) {
    g_last_error = msg;
}
static void clear_error() {
    g_last_error.clear();
}

extern "C" void smile_torch_set_error(const char *msg) { set_error(msg); }
extern "C" void smile_torch_clear_error(void) { clear_error(); }

#ifndef USE_CUDA
static void set_error_no_cuda_build() {
    set_error("smile_torch was built without CUDA (USE_CUDA not enabled at compile time)");
}
#endif

/** Helper macro — wraps a block and converts any C++ exception to an error. */
#define ST_TRY_BEGIN  try { clear_error();
#define ST_TRY_END    } catch (const std::exception &ex) { \
                          set_error(ex.what()); \
                      } catch (...) { \
                          set_error("unknown C++ exception"); \
                      }

/** Same but with a return value on failure. */
#define ST_TRY_RETURN(fail_val, ...) \
    ST_TRY_BEGIN __VA_ARGS__ ST_TRY_END return (fail_val)

extern "C" const char *smile_last_error(void) {
    return g_last_error.c_str();
}

// =============================================================================
// Helper: ScalarType / DeviceType / Layout conversions
// =============================================================================

static c10::ScalarType to_scalar_type(ST_DType dt) {
    switch (dt) {
        case ST_DTYPE_BYTE:            return c10::ScalarType::Byte;
        case ST_DTYPE_CHAR:            return c10::ScalarType::Char;
        case ST_DTYPE_SHORT:           return c10::ScalarType::Short;
        case ST_DTYPE_INT:             return c10::ScalarType::Int;
        case ST_DTYPE_LONG:            return c10::ScalarType::Long;
        case ST_DTYPE_HALF:            return c10::ScalarType::Half;
        case ST_DTYPE_FLOAT:           return c10::ScalarType::Float;
        case ST_DTYPE_DOUBLE:          return c10::ScalarType::Double;
        case ST_DTYPE_COMPLEX_HALF:    return c10::ScalarType::ComplexHalf;
        case ST_DTYPE_COMPLEX_FLOAT:   return c10::ScalarType::ComplexFloat;
        case ST_DTYPE_COMPLEX_DOUBLE:  return c10::ScalarType::ComplexDouble;
        case ST_DTYPE_BOOL:            return c10::ScalarType::Bool;
        case ST_DTYPE_QUINT8:          return c10::ScalarType::QUInt8;
        case ST_DTYPE_QINT8:           return c10::ScalarType::QInt8;
        case ST_DTYPE_QINT32:          return c10::ScalarType::QInt32;
        case ST_DTYPE_BFLOAT16:        return c10::ScalarType::BFloat16;
        case ST_DTYPE_QUInt4x2:        return c10::ScalarType::QUInt4x2;
        case ST_DTYPE_QUInt2x4:        return c10::ScalarType::QUInt2x4;
        case ST_DTYPE_Bits1x8:         return c10::ScalarType::Bits1x8;
        case ST_DTYPE_Bits2x4:         return c10::ScalarType::Bits2x4;
        case ST_DTYPE_Bits4x2:         return c10::ScalarType::Bits4x2;
        case ST_DTYPE_Bits8:           return c10::ScalarType::Bits8;
        case ST_DTYPE_Bits16:          return c10::ScalarType::Bits16;
        case ST_DTYPE_Float8_e5m2:     return c10::ScalarType::Float8_e5m2;
        case ST_DTYPE_Float8_e4m3fn:   return c10::ScalarType::Float8_e4m3fn;
        case ST_DTYPE_Float8_e5m2fnuz: return c10::ScalarType::Float8_e5m2fnuz;
        case ST_DTYPE_Float8_e4m3fnuz: return c10::ScalarType::Float8_e4m3fnuz;
        case ST_DTYPE_UInt16:          return c10::ScalarType::UInt16;
        case ST_DTYPE_UInt32:          return c10::ScalarType::UInt32;
        case ST_DTYPE_UInt64:          return c10::ScalarType::UInt64;
        default:                       return c10::ScalarType::Undefined;
    }
}

static c10::DeviceType to_device_type(int dt) {
    switch (dt) {
        case ST_DEVICE_CUDA: return c10::DeviceType::CUDA;
        case ST_DEVICE_MPS:  return c10::DeviceType::MPS;
        default:             return c10::DeviceType::CPU;
    }
}

static c10::Layout to_layout(ST_Layout l) {
    switch (l) {
        case ST_LAYOUT_SPARSE_COO: return c10::Layout::Sparse;
        case ST_LAYOUT_MKLDNN:     return c10::Layout::Mkldnn;
        default:                   return c10::Layout::Strided;
    }
}

// =============================================================================
// Opaque wrapper structs
// =============================================================================

struct ST_Tensor_        { at::Tensor t; };
struct ST_TensorOptions_ { at::TensorOptions opts; };
struct ST_Scalar_        { at::Scalar s; };
struct ST_Device_        { c10::Device d; };
struct ST_Module_        { std::shared_ptr<torch::nn::Module> m; };
struct ST_ModuleList_    { std::shared_ptr<torch::nn::ModuleListImpl> ml; };
struct ST_Conv1d_        { torch::nn::Conv1d mod; };
struct ST_Conv2d_        { torch::nn::Conv2d mod; };
struct ST_BatchNorm1d_   { torch::nn::BatchNorm1d mod; };
struct ST_BatchNorm2d_   { torch::nn::BatchNorm2d mod; };
struct ST_Dropout_       { torch::nn::Dropout mod; };
struct ST_GroupNorm_     { torch::nn::GroupNorm mod; };
struct ST_LayerNorm_     { torch::nn::LayerNorm mod; };
struct ST_MaxPool2d_     { torch::nn::MaxPool2d mod; };
struct ST_AvgPool2d_     { torch::nn::AvgPool2d mod; };
struct ST_AdaptiveAvgPool2d_ { torch::nn::AdaptiveAvgPool2d mod; };
struct ST_GRU_           { torch::nn::GRU mod; };
struct ST_LSTM_          { torch::nn::LSTM mod; };
struct ST_PackedSequence_{ torch::nn::utils::rnn::PackedSequence ps; };
struct ST_Optimizer_     { std::unique_ptr<torch::optim::Optimizer> opt; };
struct ST_InputArchive_  { torch::serialize::InputArchive  archive; };
struct ST_OutputArchive_ { torch::serialize::OutputArchive archive; };
struct ST_NoGradGuard_   { torch::NoGradGuard guard; };
struct ST_TensorIndex_   { torch::indexing::TensorIndex idx; };
struct ST_TensorIndexVec_{ std::vector<torch::indexing::TensorIndex> vec; };
struct ST_TensorVec_     { std::vector<at::Tensor> vec; };
struct ST_NamedTensors_  { std::vector<std::pair<std::string, at::Tensor>> items; };
struct ST_Slice_         { torch::indexing::Slice slice; };

// Linear / Embedding shells that allocate with torch::empty and optionally skip
// reset_parameters (Kaiming / normal). Used for inference weight load.
struct EmptyLinearImpl : torch::nn::Cloneable<EmptyLinearImpl> {
    torch::Tensor weight{nullptr};
    torch::Tensor bias{nullptr};
    int64_t in_features;
    int64_t out_features;
    bool with_bias;
    c10::Device device;

    EmptyLinearImpl(int64_t in_features_, int64_t out_features_, bool bias_,
                    c10::Device device_ = c10::Device(c10::kCPU))
        : in_features(in_features_),
          out_features(out_features_),
          with_bias(bias_),
          device(device_) {
        reset();
    }

    void reset() override {
        auto opts = torch::TensorOptions().device(device);
        weight = register_parameter(
            "weight", torch::empty({out_features, in_features}, opts));
        if (with_bias) {
            bias = register_parameter("bias", torch::empty({out_features}, opts));
        } else {
            bias = register_parameter("bias", {}, /*requires_grad=*/false);
        }
    }

    void reset_parameters() {
        torch::nn::init::kaiming_uniform_(
            weight, std::sqrt(5)); // NOLINT(cppcoreguidelines-avoid-magic-numbers)
        if (bias.defined()) {
            auto [fan_in, fan_out] =
                torch::nn::init::_calculate_fan_in_and_fan_out(weight);
            const auto bound = 1.0 / std::sqrt(static_cast<double>(fan_in));
            torch::nn::init::uniform_(bias, -bound, bound);
        }
    }

    torch::Tensor forward(const torch::Tensor& input) {
        return torch::linear(input, weight, bias);
    }
};
TORCH_MODULE(EmptyLinear);

struct EmptyEmbeddingImpl : torch::nn::Cloneable<EmptyEmbeddingImpl> {
    torch::Tensor weight{nullptr};
    int64_t num_embeddings;
    int64_t embedding_dim;
    c10::Device device;

    EmptyEmbeddingImpl(int64_t num_embeddings_, int64_t embedding_dim_,
                       c10::Device device_ = c10::Device(c10::kCPU))
        : num_embeddings(num_embeddings_),
          embedding_dim(embedding_dim_),
          device(device_) {
        reset();
    }

    void reset() override {
        auto opts = torch::TensorOptions().device(device);
        weight = register_parameter(
            "weight", torch::empty({num_embeddings, embedding_dim}, opts));
    }

    void reset_parameters() {
        torch::nn::init::normal_(weight);
    }

    torch::Tensor forward(const torch::Tensor& input) {
        return torch::embedding(weight, input);
    }
};
TORCH_MODULE(EmptyEmbedding);

struct ST_Linear_    { EmptyLinear mod; };
struct ST_Embedding_ { EmptyEmbedding mod; };

// =============================================================================
// Helpers: build TensorOptions from handle (NULL → default)
// =============================================================================

static at::TensorOptions get_opts(ST_TensorOptions opts) {
    return opts ? opts->opts : at::TensorOptions();
}

// =============================================================================
// Optimizers — helpers
// =============================================================================

static std::vector<at::Tensor> extract_params(ST_TensorVec v) {
    return v ? v->vec : std::vector<at::Tensor>{};
}

// =============================================================================
// Tensor — helper for shape vector
// =============================================================================

static std::vector<int64_t> to_shape(const int64_t *shape, int ndim) {
    if (!shape || ndim <= 0) {
        return {};
    }
    return std::vector<int64_t>(shape, shape + ndim);
}

static int64_t shape_numel(const std::vector<int64_t> &sizes) {
    int64_t n = 1;
    for (auto s : sizes) n *= s;
    return n;
}

/**
 * Copies a host buffer into a fresh CPU tensor of the given dtype.
 * Avoids {@code torch::from_blob(...).clone()}, which can trip PyObjectSlot
 * asserts in libtorch builds without a Python interpreter (especially for
 * empty tensors after the process-wide default dtype/device has been changed).
 */
template <typename T>
static ST_Tensor tensor_from_host(const T *data, const int64_t *shape, int ndim,
                                  c10::ScalarType dtype) {
    auto sizes = to_shape(shape, ndim);
    ST_TRY_BEGIN
        auto opts = torch::TensorOptions().dtype(dtype).device(torch::kCPU);
        auto t = torch::empty(sizes, opts);
        int64_t n = shape_numel(sizes);
        if (n > 0) {
            if (!data) {
                set_error("tensor_from_host: null data with non-empty shape");
                return nullptr;
            }
            std::memcpy(t.data_ptr<T>(), data, static_cast<size_t>(n) * sizeof(T));
        }
        return new ST_Tensor_{ std::move(t) };
    ST_TRY_END
    return nullptr;
}

static std::optional<at::Scalar> maybe_scalar(int has, ST_Scalar s) {
    if (has && s) return s->s;
    return std::nullopt;
}

static std::vector<int64_t> param2(const int64_t *p, int64_t def) {
    if (p) return {p[0], p[1]};
    return {def, def};
}

// =============================================================================
// CUDA / Device utilities
// =============================================================================

extern "C" {

int smile_cuda_is_available(void) {
    ST_TRY_BEGIN
        return torch::cuda::is_available() ? 1 : 0;
    ST_TRY_END
    return 0;
}

int smile_cuda_device_count(void) {
    ST_TRY_BEGIN
        return static_cast<int>(torch::cuda::device_count());
    ST_TRY_END
    return 0;
}

int smile_cuda_runtime_version(char *buf, int buf_len) {
    if (!buf || buf_len <= 0) return -1;
#ifdef USE_CUDA
    ST_TRY_BEGIN
        int ver = 0;
        cudaError_t err = cudaRuntimeGetVersion(&ver);
        if (err != cudaSuccess) {
            set_error(cudaGetErrorString(err));
            return -1;
        }
        int major = ver / 1000;
        int minor = (ver % 1000) / 10;
        std::snprintf(buf, buf_len, "%d.%d", major, minor);
        return 0;
    ST_TRY_END
    return -1;
#else
    std::snprintf(buf, buf_len, "N/A (no CUDA build)");
    return 0;
#endif
}

int smile_cuda_device_name(int device_index, char *buf, int buf_len) {
    if (!buf || buf_len <= 0) return -1;
#ifdef USE_CUDA
    ST_TRY_BEGIN
        cudaDeviceProp prop{};
        cudaError_t err = cudaGetDeviceProperties(&prop, device_index);
        if (err != cudaSuccess) {
            set_error(cudaGetErrorString(err));
            return -1;
        }
        std::snprintf(buf, buf_len, "%s", prop.name);
        return 0;
    ST_TRY_END
    return -1;
#else
    std::snprintf(buf, buf_len, "N/A");
    return 0;
#endif
}

int64_t smile_cuda_total_memory(int device_index) {
#ifdef USE_CUDA
    ST_TRY_BEGIN
        cudaDeviceProp prop{};
        cudaError_t err = cudaGetDeviceProperties(&prop, device_index);
        if (err != cudaSuccess) {
            set_error(cudaGetErrorString(err));
            return -1;
        }
        return static_cast<int64_t>(prop.totalGlobalMem);
    ST_TRY_END
#else
    set_error_no_cuda_build();
#endif
    return -1;
}

int smile_cuda_mem_get_info(int device_index, int64_t *free_bytes, int64_t *total_bytes) {
    if (!free_bytes || !total_bytes) {
        set_error("smile_cuda_mem_get_info: null output pointer");
        return -1;
    }
#ifdef USE_CUDA
    ST_TRY_BEGIN
        // Prefer LibTorch's path (CUDAGuard + cudaMemGetInfo) so device
        // context matches the caching allocator used for KV / tensors.
        auto *alloc = c10::cuda::CUDACachingAllocator::get();
        if (!alloc) {
            set_error("CUDACachingAllocator is not initialized");
            return -1;
        }
        auto info = alloc->getMemoryInfo(static_cast<c10::DeviceIndex>(device_index));
        *free_bytes = static_cast<int64_t>(info.first);
        *total_bytes = static_cast<int64_t>(info.second);
        return 0;
    ST_TRY_END
#else
    set_error_no_cuda_build();
#endif
    return -1;
}

void smile_cuda_empty_cache(void) {
#ifdef USE_CUDA
    ST_TRY_BEGIN
        // cuBLAS workspaces are DataPtrs in the caching allocator; clear them
        // first or emptyCache cannot return that memory to the driver.
        at::cuda::clearCublasWorkspaces();
        c10::cuda::CUDACachingAllocator::emptyCache();
    ST_TRY_END
#endif
}

int smile_cuda_allocator_stats(int device_index, int64_t *allocated_bytes,
                               int64_t *reserved_bytes) {
    if (!allocated_bytes || !reserved_bytes) {
        set_error("smile_cuda_allocator_stats: null output pointer");
        return -1;
    }
#ifdef USE_CUDA
    ST_TRY_BEGIN
        // The allocator has no per-device entries until CUDA is lazily initialized (normally by the first
        // allocation), and would reject every index as "Invalid device argument" before that.
        at::globalContext().lazyInitDevice(at::kCUDA);
        auto stats = c10::cuda::CUDACachingAllocator::getDeviceStats(
                static_cast<c10::DeviceIndex>(device_index));
        // StatType::AGGREGATE == 0
        *allocated_bytes = stats.allocated_bytes[0].current;
        *reserved_bytes = stats.reserved_bytes[0].current;
        return 0;
    ST_TRY_END
#else
    set_error_no_cuda_build();
#endif
    return -1;
}

int smile_cuda_is_bf16_supported(void) {
#ifdef USE_CUDA
    ST_TRY_BEGIN
        int dev = at::cuda::current_device();
        cudaDeviceProp prop{};
        cudaError_t err = cudaGetDeviceProperties(&prop, dev);
        if (err != cudaSuccess) {
            set_error(cudaGetErrorString(err));
            return 0;
        }
        return (prop.major >= 8) ? 1 : 0;
    ST_TRY_END
#endif
    return 0;
}

int smile_cuda_compute_capability(int device_index, int *major, int *minor) {
    if (!major || !minor) {
        set_error("smile_cuda_compute_capability: null out-parameter");
        return -1;
    }
#ifdef USE_CUDA
    ST_TRY_BEGIN
        cudaDeviceProp prop{};
        cudaError_t err = cudaGetDeviceProperties(&prop, device_index);
        if (err != cudaSuccess) {
            set_error(cudaGetErrorString(err));
            return -1;
        }
        *major = prop.major;
        *minor = prop.minor;
        return 0;
    ST_TRY_END
    return -1;
#else
    set_error_no_cuda_build();
    return -1;
#endif
}

int smile_mps_is_available(void) {
    ST_TRY_BEGIN
        return at::hasMPS() ? 1 : 0;
    ST_TRY_END
    return 0;
}

void smile_mps_empty_cache(void) {
    /* torch::mps does not expose a public emptyCache() API; no-op. */
}

int  smile_get_num_threads(void) {
    ST_TRY_BEGIN
        return at::get_num_threads();
    ST_TRY_END
    return 1;
}

void smile_set_num_threads(int n) {
    ST_TRY_BEGIN
        at::set_num_threads(n);
    ST_TRY_END
}

ST_Device smile_device_create(int device_type, int8_t index) {
    ST_TRY_BEGIN
        auto *p = new ST_Device_{ c10::Device(to_device_type(device_type),
                                              static_cast<c10::DeviceIndex>(index)) };
        return p;
    ST_TRY_END
    return nullptr;
}

void smile_device_free(ST_Device d) { delete d; }

int   smile_device_is_cpu (ST_Device d) { return d && d->d.is_cpu()  ? 1 : 0; }
int   smile_device_is_cuda(ST_Device d) { return d && d->d.is_cuda() ? 1 : 0; }
int   smile_device_is_mps (ST_Device d) { return d && d->d.is_mps()  ? 1 : 0; }
int8_t smile_device_index (ST_Device d) {
    return d ? static_cast<int8_t>(d->d.index()) : 0;
}

int smile_device_str(ST_Device d, char *buf, int buf_len) {
    if (!d || !buf || buf_len <= 0) return -1;
    std::snprintf(buf, buf_len, "%s", d->d.str().c_str());
    return 0;
}

// =============================================================================
// TensorOptions
// =============================================================================

ST_TensorOptions smile_tensor_options_create(void) {
    ST_TRY_BEGIN
        return new ST_TensorOptions_{ at::TensorOptions() };
    ST_TRY_END
    return nullptr;
}

void smile_tensor_options_free(ST_TensorOptions opts) { delete opts; }

ST_TensorOptions smile_tensor_options_dtype(ST_TensorOptions opts, ST_DType dtype) {
    if (!opts) return nullptr;
    if (dtype == ST_DTYPE_UNDEFINED)
        opts->opts = opts->opts.dtype(std::optional<at::ScalarType>{});
    else
        opts->opts = opts->opts.dtype(to_scalar_type(dtype));
    return opts;
}

ST_TensorOptions smile_tensor_options_device(ST_TensorOptions opts, ST_Device device) {
    if (!opts) return nullptr;
    if (device)
        opts->opts = opts->opts.device(device->d);
    else
        opts->opts = opts->opts.device(std::optional<c10::Device>{});
    return opts;
}

ST_TensorOptions smile_tensor_options_layout(ST_TensorOptions opts, ST_Layout layout) {
    if (!opts) return nullptr;
    opts->opts = opts->opts.layout(to_layout(layout));
    return opts;
}

ST_TensorOptions smile_tensor_options_requires_grad(ST_TensorOptions opts, int requires_grad) {
    if (!opts) return nullptr;
    if (requires_grad < 0)
        opts->opts = opts->opts.requires_grad(std::optional<bool>{});
    else
        opts->opts = opts->opts.requires_grad(static_cast<bool>(requires_grad));
    return opts;
}

// =============================================================================
// Scalar
// =============================================================================

ST_Scalar smile_scalar_from_int  (int64_t value) {
    ST_TRY_BEGIN return new ST_Scalar_{ at::Scalar(value) }; ST_TRY_END return nullptr;
}
ST_Scalar smile_scalar_from_float(double value) {
    ST_TRY_BEGIN return new ST_Scalar_{ at::Scalar(value) }; ST_TRY_END return nullptr;
}
void smile_scalar_free(ST_Scalar s) { delete s; }

// =============================================================================
// Tensor — Construction
// =============================================================================

void smile_tensor_free  (ST_Tensor t) { delete t; }
ST_Tensor smile_tensor_clone(ST_Tensor t) {
    if (!t) return nullptr;
    ST_TRY_BEGIN return new ST_Tensor_{ t->t.clone() }; ST_TRY_END return nullptr;
}

#define MAKE_TENSOR(expr) \
    ST_TRY_BEGIN return new ST_Tensor_{ (expr) }; ST_TRY_END return nullptr

ST_Tensor smile_tensor_eye(const int64_t *shape, int ndim, ST_TensorOptions opts) {
    if (!shape || ndim < 1) return nullptr;
    if (ndim == 1) {
        MAKE_TENSOR(torch::eye(shape[0], get_opts(opts)));
    } else {
        MAKE_TENSOR(torch::eye(shape[0], shape[1], get_opts(opts)));
    }
}
ST_Tensor smile_tensor_full(const int64_t *shape, int ndim, ST_Scalar value, ST_TensorOptions opts) {
    if (!value) return nullptr;
    MAKE_TENSOR(torch::full(to_shape(shape, ndim), value->s, get_opts(opts)));
}
ST_Tensor smile_tensor_empty(const int64_t *shape, int ndim, ST_TensorOptions opts) {
    MAKE_TENSOR(torch::empty(to_shape(shape, ndim), get_opts(opts)));
}
ST_Tensor smile_tensor_zeros(const int64_t *shape, int ndim, ST_TensorOptions opts) {
    MAKE_TENSOR(torch::zeros(to_shape(shape, ndim), get_opts(opts)));
}
ST_Tensor smile_tensor_ones(const int64_t *shape, int ndim, ST_TensorOptions opts) {
    MAKE_TENSOR(torch::ones(to_shape(shape, ndim), get_opts(opts)));
}
ST_Tensor smile_tensor_rand(const int64_t *shape, int ndim, ST_TensorOptions opts) {
    MAKE_TENSOR(torch::rand(to_shape(shape, ndim), get_opts(opts)));
}
ST_Tensor smile_tensor_randn(const int64_t *shape, int ndim, ST_TensorOptions opts) {
    MAKE_TENSOR(torch::randn(to_shape(shape, ndim), get_opts(opts)));
}
ST_Tensor smile_tensor_arange(double start, double end, double step, ST_TensorOptions opts) {
    MAKE_TENSOR(torch::arange(at::Scalar(start), at::Scalar(end), at::Scalar(step), get_opts(opts)));
}

ST_Tensor smile_tensor_from_bool  (const uint8_t *data, const int64_t *shape, int ndim) {
    auto sizes = to_shape(shape, ndim);
    ST_TRY_BEGIN
        auto opts = torch::TensorOptions().dtype(at::kBool).device(torch::kCPU);
        auto t = torch::empty(sizes, opts);
        int64_t n = shape_numel(sizes);
        if (n > 0) {
            if (!data) {
                set_error("smile_tensor_from_bool: null data with non-empty shape");
                return nullptr;
            }
            // Bool storage is 1 byte per element; copy without data_ptr<uint8_t>().
            std::memcpy(t.data_ptr<bool>(), data, static_cast<size_t>(n));
        }
        return new ST_Tensor_{ std::move(t) };
    ST_TRY_END
    return nullptr;
}
ST_Tensor smile_tensor_from_byte  (const int8_t  *data, const int64_t *shape, int ndim) {
    return tensor_from_host(data, shape, ndim, at::kChar);
}
ST_Tensor smile_tensor_from_short (const int16_t *data, const int64_t *shape, int ndim) {
    return tensor_from_host(data, shape, ndim, at::kShort);
}
ST_Tensor smile_tensor_from_int   (const int32_t *data, const int64_t *shape, int ndim) {
    return tensor_from_host(data, shape, ndim, at::kInt);
}
ST_Tensor smile_tensor_from_long  (const int64_t *data, const int64_t *shape, int ndim) {
    return tensor_from_host(data, shape, ndim, at::kLong);
}
ST_Tensor smile_tensor_from_float (const float   *data, const int64_t *shape, int ndim) {
    return tensor_from_host(data, shape, ndim, at::kFloat);
}
ST_Tensor smile_tensor_from_double(const double  *data, const int64_t *shape, int ndim) {
    return tensor_from_host(data, shape, ndim, at::kDouble);
}

// =============================================================================
// Tensor — Metadata
// =============================================================================

int     smile_tensor_is_null       (ST_Tensor t) { return (!t || !t->t.defined()) ? 1 : 0; }
int     smile_tensor_is_view       (ST_Tensor t) { return t ? (t->t.is_view() ? 1 : 0) : 0; }
int     smile_tensor_dim           (ST_Tensor t) { return t ? static_cast<int>(t->t.dim()) : 0; }
int64_t smile_tensor_size          (ST_Tensor t, int64_t dim) { return t ? t->t.size(dim) : 0; }
ST_DType smile_tensor_dtype        (ST_Tensor t) {
    if (!t) return ST_DTYPE_UNDEFINED;
    auto st = t->t.scalar_type();
    return static_cast<ST_DType>(static_cast<int8_t>(st));
}
int smile_tensor_requires_grad     (ST_Tensor t) { return t ? (t->t.requires_grad() ? 1 : 0) : 0; }
void smile_tensor_set_requires_grad(ST_Tensor t, int rg) {
    if (t) t->t.set_requires_grad(static_cast<bool>(rg));
}
int smile_tensor_is_training(ST_Tensor t) { return 0; /* tensors have no training flag */ }

ST_Device smile_tensor_device(ST_Tensor t) {
    if (!t) return nullptr;
    ST_TRY_BEGIN return new ST_Device_{ t->t.device() }; ST_TRY_END return nullptr;
}

int smile_tensor_shape(ST_Tensor t, int64_t *shape, int max_dims) {
    if (!t || !shape) return 0;
    int ndim = static_cast<int>(t->t.dim());
    int n = std::min(ndim, max_dims);
    for (int i = 0; i < n; i++) shape[i] = t->t.size(i);
    return ndim;
}

// =============================================================================
// Tensor — Data Pointers
// =============================================================================

// The typed accessors below throw on a dtype mismatch; an exception must not cross the C ABI, so each reports it
// through smile_last_error() and returns NULL (or 0).
extern "C++" {
template <typename T>
static T *host_data_ptr(ST_Tensor t) {
    if (!t) { set_error("tensor data: null tensor"); return nullptr; }
    ST_TRY_BEGIN
        TORCH_CHECK(t->t.is_cpu(), "tensor data is not in host memory (", t->t.device(), "); move it to the CPU first");
        return t->t.data_ptr<T>();
    ST_TRY_END
    return nullptr;
}
}

uint8_t *smile_tensor_data_ptr_bool  (ST_Tensor t) { return reinterpret_cast<uint8_t*>(host_data_ptr<bool>(t)); }
// uint8 shares the accessor with int8: the caller sees the raw bytes.
int8_t  *smile_tensor_data_ptr_byte  (ST_Tensor t) {
    if (t && t->t.scalar_type() == at::kByte) return reinterpret_cast<int8_t*>(host_data_ptr<uint8_t>(t));
    return host_data_ptr<int8_t>(t);
}
int16_t *smile_tensor_data_ptr_short (ST_Tensor t) { return host_data_ptr<int16_t>(t); }
int32_t *smile_tensor_data_ptr_int   (ST_Tensor t) { return host_data_ptr<int32_t>(t); }
int64_t *smile_tensor_data_ptr_long  (ST_Tensor t) { return host_data_ptr<int64_t>(t); }
float   *smile_tensor_data_ptr_float (ST_Tensor t) { return host_data_ptr<float>(t); }
double  *smile_tensor_data_ptr_double(ST_Tensor t) { return host_data_ptr<double>(t); }

int64_t smile_tensor_nbytes(ST_Tensor t) {
    return t ? static_cast<int64_t>(t->t.nbytes()) : 0;
}

void *smile_tensor_data_ptr(ST_Tensor t) {
    return t ? t->t.data_ptr() : nullptr;
}

// =============================================================================
// Tensor — Item
// =============================================================================

extern "C++" {
template <typename T>
static T item_value(ST_Tensor t) {
    if (!t) { set_error("tensor item: null tensor"); return T(); }
    ST_TRY_BEGIN
        return t->t.item<T>();
    ST_TRY_END
    return T();
}
}

uint8_t smile_tensor_item_bool  (ST_Tensor t) { return static_cast<uint8_t>(item_value<bool>(t)); }
int8_t  smile_tensor_item_byte  (ST_Tensor t) {
    if (t && t->t.scalar_type() == at::kByte) return static_cast<int8_t>(item_value<uint8_t>(t));
    return item_value<int8_t>(t);
}
int16_t smile_tensor_item_short (ST_Tensor t) { return item_value<int16_t>(t); }
int32_t smile_tensor_item_int   (ST_Tensor t) { return item_value<int32_t>(t); }
int64_t smile_tensor_item_long  (ST_Tensor t) { return item_value<int64_t>(t); }
float   smile_tensor_item_float (ST_Tensor t) { return item_value<float>(t); }
double  smile_tensor_item_double(ST_Tensor t) { return item_value<double>(t); }

// =============================================================================
// Tensor — Type / Device casting
// =============================================================================

ST_Tensor smile_tensor_to_dtype(ST_Tensor t, ST_DType dtype) {
    if (!t) return nullptr;
    MAKE_TENSOR(t->t.to(to_scalar_type(dtype)));
}

ST_Tensor smile_tensor_to_device(ST_Tensor t, ST_Device device, ST_DType dtype) {
    if (!t || !device) return nullptr;
    if (dtype == ST_DTYPE_UNDEFINED) {
        MAKE_TENSOR(t->t.to(device->d));
    } else {
        MAKE_TENSOR(t->t.to(device->d, to_scalar_type(dtype)));
    }
}

// =============================================================================
// Tensor — Shape manipulation
// =============================================================================

ST_Tensor smile_tensor_reshape   (ST_Tensor t, const int64_t *s, int n) { MAKE_TENSOR(t->t.reshape(to_shape(s,n))); }
ST_Tensor smile_tensor_view      (ST_Tensor t, const int64_t *s, int n) { MAKE_TENSOR(t->t.view(to_shape(s,n))); }
ST_Tensor smile_tensor_flatten   (ST_Tensor t, int64_t a, int64_t b)    { MAKE_TENSOR(t->t.flatten(a, b)); }
ST_Tensor smile_tensor_expand    (ST_Tensor t, const int64_t *s, int n) { MAKE_TENSOR(t->t.expand(to_shape(s,n))); }
ST_Tensor smile_tensor_unsqueeze (ST_Tensor t, int64_t dim)              { MAKE_TENSOR(t->t.unsqueeze(dim)); }
ST_Tensor smile_tensor_permute   (ST_Tensor t, const int64_t *d, int n) { MAKE_TENSOR(t->t.permute(to_shape(d,n))); }
ST_Tensor smile_tensor_transpose (ST_Tensor t, int64_t d0, int64_t d1)  { MAKE_TENSOR(t->t.transpose(d0, d1)); }
ST_Tensor smile_tensor_contiguous(ST_Tensor t)                           { MAKE_TENSOR(t->t.contiguous()); }
ST_Tensor smile_tensor_triu      (ST_Tensor t, int64_t diag)             { MAKE_TENSOR(t->t.triu(diag)); }
void      smile_tensor_triu_     (ST_Tensor t, int64_t diag)             { if (t) t->t.triu_(diag); }
ST_Tensor smile_tensor_narrow    (ST_Tensor t, int64_t dim, int64_t start, int64_t length) {
    if (!t) { set_error("smile_tensor_narrow: null tensor"); return nullptr; }
    MAKE_TENSOR(t->t.narrow(dim, start, length));
}
ST_Tensor smile_tensor_squeeze   (ST_Tensor t) {
    if (!t) { set_error("smile_tensor_squeeze: null tensor"); return nullptr; }
    MAKE_TENSOR(t->t.squeeze());
}
ST_Tensor smile_tensor_squeeze_dim(ST_Tensor t, int64_t dim) {
    if (!t) { set_error("smile_tensor_squeeze_dim: null tensor"); return nullptr; }
    MAKE_TENSOR(t->t.squeeze(dim));
}
ST_Tensor smile_tensor_tril      (ST_Tensor t, int64_t diag) {
    if (!t) { set_error("smile_tensor_tril: null tensor"); return nullptr; }
    MAKE_TENSOR(t->t.tril(diag));
}
ST_Tensor smile_tensor_flip      (ST_Tensor t, const int64_t *dims, int ndim) {
    if (!t || (!dims && ndim > 0) || ndim < 0) {
        set_error("smile_tensor_flip: invalid arguments");
        return nullptr;
    }
    MAKE_TENSOR(t->t.flip(to_shape(dims, ndim)));
}

// =============================================================================
// Tensor — Autograd
// =============================================================================

void      smile_tensor_backward(ST_Tensor t) { if (t) { ST_TRY_BEGIN t->t.backward(); ST_TRY_END } }
ST_Tensor smile_tensor_detach  (ST_Tensor t) { MAKE_TENSOR(t->t.detach()); }
ST_Tensor smile_tensor_grad    (ST_Tensor t) {
    if (!t) {
        set_error("smile_tensor_grad: null tensor");
        return nullptr;
    }
    ST_TRY_BEGIN
        const auto &g = t->t.grad();
        if (!g.defined()) {
            return nullptr;
        }
        return new ST_Tensor_{ g };
    ST_TRY_END
    return nullptr;
}

// =============================================================================
// Tensor — Reductions
// =============================================================================

ST_Tensor smile_tensor_sum (ST_Tensor t) { MAKE_TENSOR(t->t.sum()); }
ST_Tensor smile_tensor_mean(ST_Tensor t) { MAKE_TENSOR(t->t.mean()); }
ST_Tensor smile_tensor_min (ST_Tensor t) { MAKE_TENSOR(t->t.min()); }
ST_Tensor smile_tensor_max (ST_Tensor t) { MAKE_TENSOR(t->t.max()); }
ST_Tensor smile_tensor_all (ST_Tensor t) { MAKE_TENSOR(t->t.all()); }

ST_Tensor smile_tensor_sum_dims(ST_Tensor t, const int64_t *dims, int ndim,
                                int keepdim, ST_DType dtype) {
    auto d = to_shape(dims, ndim);
    if (dtype == ST_DTYPE_UNDEFINED) {
        MAKE_TENSOR(t->t.sum(d, static_cast<bool>(keepdim)));
    } else {
        MAKE_TENSOR(t->t.sum(d, static_cast<bool>(keepdim), to_scalar_type(dtype)));
    }
}

ST_Tensor smile_tensor_mean_dims(ST_Tensor t, const int64_t *dims, int ndim,
                                 int keepdim, ST_DType dtype) {
    auto d = to_shape(dims, ndim);
    if (dtype == ST_DTYPE_UNDEFINED) {
        MAKE_TENSOR(t->t.mean(d, static_cast<bool>(keepdim)));
    } else {
        MAKE_TENSOR(t->t.mean(d, static_cast<bool>(keepdim), to_scalar_type(dtype)));
    }
}

ST_Tensor smile_tensor_argmax(ST_Tensor t, int64_t dim, int keepdim, int has_dim) {
    if (!has_dim) {
        MAKE_TENSOR(t->t.argmax());
    } else {
        MAKE_TENSOR(t->t.argmax(dim, static_cast<bool>(keepdim)));
    }
}

int smile_tensor_topk(ST_Tensor t, int64_t k, int64_t dim, int largest, int sorted,
                      ST_Tensor *values_out, ST_Tensor *indices_out) {
    if (!t || !values_out || !indices_out) return -1;
    ST_TRY_BEGIN
        auto [vals, idxs] = t->t.topk(k, dim, static_cast<bool>(largest),
                                                static_cast<bool>(sorted));
        *values_out  = new ST_Tensor_{ vals };
        *indices_out = new ST_Tensor_{ idxs };
        return 0;
    ST_TRY_END
    return -1;
}

// =============================================================================
// Tensor — Arithmetic (out-of-place)
// =============================================================================

ST_Tensor smile_tensor_neg    (ST_Tensor t)                                    { MAKE_TENSOR(t->t.neg()); }
ST_Tensor smile_tensor_add_s  (ST_Tensor t, ST_Scalar s)                       { MAKE_TENSOR(t->t.add(s->s)); }
ST_Tensor smile_tensor_add_t  (ST_Tensor a, ST_Tensor b)                       { MAKE_TENSOR(a->t.add(b->t)); }
ST_Tensor smile_tensor_add_t_s(ST_Tensor a, ST_Tensor b, ST_Scalar alpha)      { MAKE_TENSOR(a->t.add(b->t, alpha->s)); }
ST_Tensor smile_tensor_sub_s  (ST_Tensor t, ST_Scalar s)                       { MAKE_TENSOR(t->t.sub(s->s)); }
ST_Tensor smile_tensor_sub_t  (ST_Tensor a, ST_Tensor b)                       { MAKE_TENSOR(a->t.sub(b->t)); }
ST_Tensor smile_tensor_sub_t_s(ST_Tensor a, ST_Tensor b, ST_Scalar alpha)      { MAKE_TENSOR(a->t.sub(b->t, alpha->s)); }
ST_Tensor smile_tensor_mul_s  (ST_Tensor t, ST_Scalar s)                       { MAKE_TENSOR(t->t.mul(s->s)); }
ST_Tensor smile_tensor_mul_t  (ST_Tensor a, ST_Tensor b)                       { MAKE_TENSOR(a->t.mul(b->t)); }
ST_Tensor smile_tensor_div_s  (ST_Tensor t, ST_Scalar s)                       { MAKE_TENSOR(t->t.div(s->s)); }
ST_Tensor smile_tensor_div_t  (ST_Tensor a, ST_Tensor b)                       { MAKE_TENSOR(a->t.div(b->t)); }
ST_Tensor smile_tensor_pow_s  (ST_Tensor t, ST_Scalar e)                       { MAKE_TENSOR(t->t.pow(e->s)); }

// =============================================================================
// Tensor — Arithmetic (in-place)
// =============================================================================

void smile_tensor_neg_      (ST_Tensor t) {
    if (t) { ST_TRY_BEGIN t->t.neg_(); ST_TRY_END }
}
void smile_tensor_add_s_    (ST_Tensor t, ST_Scalar s) {
    if (t&&s) { ST_TRY_BEGIN t->t.add_(s->s); ST_TRY_END }
}
void smile_tensor_add_t_    (ST_Tensor a, ST_Tensor b) {
    if (a&&b) { ST_TRY_BEGIN a->t.add_(b->t); ST_TRY_END }
}
void smile_tensor_add_t_s_  (ST_Tensor a, ST_Tensor b, ST_Scalar alpha) {
    if (a&&b&&alpha) { ST_TRY_BEGIN a->t.add_(b->t, alpha->s); ST_TRY_END }
}
void smile_tensor_sub_s_    (ST_Tensor t, ST_Scalar s) {
    if (t&&s) { ST_TRY_BEGIN t->t.sub_(s->s); ST_TRY_END }
}
void smile_tensor_sub_t_    (ST_Tensor a, ST_Tensor b) {
    if (a&&b) { ST_TRY_BEGIN a->t.sub_(b->t); ST_TRY_END }
}
void smile_tensor_sub_t_s_  (ST_Tensor a, ST_Tensor b, ST_Scalar alpha) {
    if (a&&b&&alpha) { ST_TRY_BEGIN a->t.sub_(b->t, alpha->s); ST_TRY_END }
}
void smile_tensor_mul_s_    (ST_Tensor t, ST_Scalar s) {
    if (t&&s) { ST_TRY_BEGIN t->t.mul_(s->s); ST_TRY_END }
}
void smile_tensor_mul_t_    (ST_Tensor a, ST_Tensor b) {
    if (a&&b) { ST_TRY_BEGIN a->t.mul_(b->t); ST_TRY_END }
}
void smile_tensor_div_s_    (ST_Tensor t, ST_Scalar s) {
    if (t&&s) { ST_TRY_BEGIN t->t.div_(s->s); ST_TRY_END }
}
void smile_tensor_div_t_    (ST_Tensor a, ST_Tensor b) {
    if (a&&b) { ST_TRY_BEGIN a->t.div_(b->t); ST_TRY_END }
}
void smile_tensor_pow_s_    (ST_Tensor t, ST_Scalar e) {
    if (t&&e) { ST_TRY_BEGIN t->t.pow_(e->s); ST_TRY_END }
}
void smile_tensor_fill_     (ST_Tensor t, ST_Scalar v) {
    if (t&&v) { ST_TRY_BEGIN t->t.fill_(v->s); ST_TRY_END }
}
void smile_tensor_bernoulli_ (ST_Tensor t, double p) {
    if (t) { ST_TRY_BEGIN t->t.bernoulli_(p); ST_TRY_END }
}
void smile_tensor_copy_(ST_Tensor dst, ST_Tensor src) {
    if (dst && src) { ST_TRY_BEGIN dst->t.copy_(src->t); ST_TRY_END }
}
void smile_tensor_mul_scalar_(ST_Tensor t, double s) {
    if (t) { ST_TRY_BEGIN t->t.mul_(at::Scalar(s)); ST_TRY_END }
}

// =============================================================================
// Tensor — Element-wise math
// =============================================================================

ST_Tensor smile_tensor_abs  (ST_Tensor t) { MAKE_TENSOR(t->t.abs()); }
ST_Tensor smile_tensor_log  (ST_Tensor t) { MAKE_TENSOR(t->t.log()); }
ST_Tensor smile_tensor_exp  (ST_Tensor t) { MAKE_TENSOR(t->t.exp()); }
ST_Tensor smile_tensor_rsqrt(ST_Tensor t) { MAKE_TENSOR(t->t.rsqrt()); }
ST_Tensor smile_tensor_cos  (ST_Tensor t) { MAKE_TENSOR(t->t.cos()); }
ST_Tensor smile_tensor_sin  (ST_Tensor t) { MAKE_TENSOR(t->t.sin()); }
ST_Tensor smile_tensor_acos (ST_Tensor t) { MAKE_TENSOR(t->t.acos()); }
ST_Tensor smile_tensor_asin (ST_Tensor t) { MAKE_TENSOR(t->t.asin()); }

void smile_tensor_abs_  (ST_Tensor t) {
    if (t) { ST_TRY_BEGIN t->t.abs_(); ST_TRY_END }
}
void smile_tensor_log_  (ST_Tensor t) {
    if (t) { ST_TRY_BEGIN t->t.log_(); ST_TRY_END }
}
void smile_tensor_exp_  (ST_Tensor t) {
    if (t) { ST_TRY_BEGIN t->t.exp_(); ST_TRY_END }
}
void smile_tensor_rsqrt_(ST_Tensor t) {
    if (t) { ST_TRY_BEGIN t->t.rsqrt_(); ST_TRY_END }
}
void smile_tensor_cos_  (ST_Tensor t) {
    if (t) { ST_TRY_BEGIN t->t.cos_(); ST_TRY_END }
}
void smile_tensor_sin_  (ST_Tensor t) {
    if (t) { ST_TRY_BEGIN t->t.sin_(); ST_TRY_END }
}
void smile_tensor_acos_ (ST_Tensor t) {
    if (t) { ST_TRY_BEGIN t->t.acos_(); ST_TRY_END }
}
void smile_tensor_asin_ (ST_Tensor t) {
    if (t) { ST_TRY_BEGIN t->t.asin_(); ST_TRY_END }
}

ST_Tensor smile_tensor_clamp(ST_Tensor t, int has_min, ST_Scalar mn,
                              int has_max, ST_Scalar mx) {
    MAKE_TENSOR(t->t.clamp(maybe_scalar(has_min, mn), maybe_scalar(has_max, mx)));
}
void smile_tensor_clamp_(ST_Tensor t, int has_min, ST_Scalar mn,
                          int has_max, ST_Scalar mx) {
    if (t) { ST_TRY_BEGIN
        t->t.clamp_(maybe_scalar(has_min, mn), maybe_scalar(has_max, mx));
    ST_TRY_END }
}

// =============================================================================
// Tensor — Comparison
// =============================================================================

ST_Tensor smile_tensor_eq_s(ST_Tensor t, ST_Scalar s) { MAKE_TENSOR(t->t.eq(s->s)); }
ST_Tensor smile_tensor_eq_t(ST_Tensor a, ST_Tensor b) { MAKE_TENSOR(a->t.eq(b->t)); }
ST_Tensor smile_tensor_ne_s(ST_Tensor t, ST_Scalar s) { MAKE_TENSOR(t->t.ne(s->s)); }
ST_Tensor smile_tensor_ne_t(ST_Tensor a, ST_Tensor b) { MAKE_TENSOR(a->t.ne(b->t)); }
ST_Tensor smile_tensor_lt_s(ST_Tensor t, ST_Scalar s) { MAKE_TENSOR(t->t.lt(s->s)); }
ST_Tensor smile_tensor_lt_t(ST_Tensor a, ST_Tensor b) { MAKE_TENSOR(a->t.lt(b->t)); }
ST_Tensor smile_tensor_le_s(ST_Tensor t, ST_Scalar s) { MAKE_TENSOR(t->t.le(s->s)); }
ST_Tensor smile_tensor_le_t(ST_Tensor a, ST_Tensor b) { MAKE_TENSOR(a->t.le(b->t)); }
ST_Tensor smile_tensor_gt_s(ST_Tensor t, ST_Scalar s) { MAKE_TENSOR(t->t.gt(s->s)); }
ST_Tensor smile_tensor_gt_t(ST_Tensor a, ST_Tensor b) { MAKE_TENSOR(a->t.gt(b->t)); }
ST_Tensor smile_tensor_ge_s(ST_Tensor t, ST_Scalar s) { MAKE_TENSOR(t->t.ge(s->s)); }
ST_Tensor smile_tensor_ge_t(ST_Tensor a, ST_Tensor b) { MAKE_TENSOR(a->t.ge(b->t)); }

// =============================================================================
// Tensor — Logical
// =============================================================================

ST_Tensor smile_tensor_logical_not (ST_Tensor t)              { MAKE_TENSOR(t->t.logical_not()); }
ST_Tensor smile_tensor_logical_and (ST_Tensor a, ST_Tensor b) { MAKE_TENSOR(a->t.logical_and(b->t)); }
ST_Tensor smile_tensor_logical_or  (ST_Tensor a, ST_Tensor b) { MAKE_TENSOR(a->t.logical_or(b->t)); }
void      smile_tensor_logical_not_(ST_Tensor t)              { if (t) t->t.logical_not_(); }
void      smile_tensor_logical_and_(ST_Tensor a, ST_Tensor b) { if (a&&b) a->t.logical_and_(b->t); }
void      smile_tensor_logical_or_ (ST_Tensor a, ST_Tensor b) { if (a&&b) a->t.logical_or_(b->t); }

// =============================================================================
// Tensor — Linear algebra
// =============================================================================

ST_Tensor smile_tensor_matmul (ST_Tensor a, ST_Tensor b) { MAKE_TENSOR(a->t.matmul(b->t)); }

ST_Tensor smile_scaled_mm(ST_Tensor a, ST_Tensor b,
                          ST_Tensor scale_a, ST_Tensor scale_b,
                          int out_dtype) {
#ifdef USE_CUDA
    ST_TRY_BEGIN
        if (!a || !b || !scale_a || !scale_b) {
            set_error("smile_scaled_mm: null tensor argument");
            return nullptr;
        }
        c10::ScalarType out = to_scalar_type(static_cast<ST_DType>(out_dtype));
        // at::_scaled_mm(a, b.t(), scale_a, scale_b, ..., out_dtype)
        // LibTorch expects B as [N,K] (transposed weight) for linear-like GEMM.
        auto out_t = at::_scaled_mm(
                a->t, b->t,
                scale_a->t, scale_b->t,
                std::nullopt /*bias*/,
                std::nullopt /*scale_result*/,
                out);
        return new ST_Tensor_{ out_t };
    ST_TRY_END
    return nullptr;
#else
    set_error_no_cuda_build();
    return nullptr;
#endif
}

ST_Tensor smile_scaled_mm_v2(ST_Tensor a, ST_Tensor b,
                             ST_Tensor scale_a, ST_Tensor scale_b,
                             int recipe_a, int recipe_b,
                             int out_dtype) {
#ifdef USE_CUDA
    ST_TRY_BEGIN
        if (!a || !b || !scale_a || !scale_b) {
            set_error("smile_scaled_mm_v2: null tensor argument");
            return nullptr;
        }
        c10::ScalarType out = to_scalar_type(static_cast<ST_DType>(out_dtype));
        std::vector<at::Tensor> scales_a = { scale_a->t };
        std::vector<at::Tensor> scales_b = { scale_b->t };
        auto out_t = at::_scaled_mm_v2(
                a->t, b->t,
                scales_a,
                c10::IntArrayRef{ recipe_a },
                c10::IntArrayRef{ 0 },
                scales_b,
                c10::IntArrayRef{ recipe_b },
                c10::IntArrayRef{ 0 },
                std::nullopt /*bias*/,
                out,
                c10::IntArrayRef{},
                false /*use_fast_accum*/);
        return new ST_Tensor_{ out_t };
    ST_TRY_END
    return nullptr;
#else
    set_error_no_cuda_build();
    return nullptr;
#endif
}

ST_Tensor smile_fp8_quant_1x128(ST_Tensor input, ST_Tensor *scale_out) {
#ifdef USE_CUDA
    ST_TRY_BEGIN
        if (!input || !scale_out) {
            set_error("smile_fp8_quant_1x128: null argument");
            return nullptr;
        }
        const auto &x = input->t;
        if (x.dim() != 2) {
            set_error("smile_fp8_quant_1x128: input must be 2D [M,K]");
            return nullptr;
        }
        const int64_t M = x.size(0);
        const int64_t K = x.size(1);
        if (K == 0 || (K % 128) != 0) {
            set_error("smile_fp8_quant_1x128: K must be a positive multiple of 128");
            return nullptr;
        }
        const int64_t kBlocks = K / 128;
        auto x32 = x.to(c10::ScalarType::Float);
        auto blocks = x32.view({M, kBlocks, 128});
        auto amax = std::get<0>(blocks.abs().max(2)); // [M, kBlocks]
        auto scale = amax.clamp_min(1e-12f).div(448.0f);
        auto scaled = blocks.div(scale.unsqueeze(2));
        auto flat = scaled.view({M, K});
        auto fp8 = flat.to(c10::ScalarType::Float8_e4m3fn);
        *scale_out = new ST_Tensor_{ scale.contiguous() };
        return new ST_Tensor_{ fp8.contiguous() };
    ST_TRY_END
    return nullptr;
#else
    set_error_no_cuda_build();
    return nullptr;
#endif
}
ST_Tensor smile_tensor_outer  (ST_Tensor a, ST_Tensor b) { MAKE_TENSOR(at::outer(a->t, b->t)); }

ST_Tensor smile_tensor_scatter_reduce(ST_Tensor t, int64_t dim, ST_Tensor index,
                                      ST_Tensor src, const char *reduce) {
    if (!t || !index || !src || !reduce) return nullptr;
    MAKE_TENSOR(t->t.scatter_reduce(dim, index->t, src->t, reduce));
}
void smile_tensor_scatter_reduce_(ST_Tensor t, int64_t dim, ST_Tensor index,
                                  ST_Tensor src, const char *reduce) {
    if (t && index && src && reduce) {
        ST_TRY_BEGIN t->t.scatter_reduce_(dim, index->t, src->t, reduce); ST_TRY_END
    }
}

// =============================================================================
// Tensor — New-tensor creators
// =============================================================================

ST_Tensor smile_tensor_new_zeros(ST_Tensor t, const int64_t *s, int n) {
    MAKE_TENSOR(t->t.new_zeros(to_shape(s,n)));
}
ST_Tensor smile_tensor_new_ones(ST_Tensor t, const int64_t *s, int n) {
    MAKE_TENSOR(t->t.new_ones(to_shape(s,n)));
}

// =============================================================================
// Tensor — Indexing helpers
// =============================================================================

using Idx = torch::indexing::TensorIndex;

ST_TensorIndex smile_tensor_index_from_int(int64_t v) {
    ST_TRY_BEGIN return new ST_TensorIndex_{ Idx(v) }; ST_TRY_END return nullptr;
}
ST_TensorIndex smile_tensor_index_from_bool(int v) {
    ST_TRY_BEGIN return new ST_TensorIndex_{ Idx(static_cast<bool>(v)) }; ST_TRY_END return nullptr;
}
ST_TensorIndex smile_tensor_index_from_tensor(ST_Tensor t) {
    if (!t) return nullptr;
    ST_TRY_BEGIN return new ST_TensorIndex_{ Idx(t->t) }; ST_TRY_END return nullptr;
}
ST_TensorIndex smile_tensor_index_ellipsis(void) {
    ST_TRY_BEGIN return new ST_TensorIndex_{ torch::indexing::Ellipsis }; ST_TRY_END return nullptr;
}
ST_TensorIndex smile_tensor_index_slice(int64_t start, int64_t stop, int64_t step) {
    using SI  = c10::SymInt;
    using SIO = std::optional<c10::SymInt>;
    constexpr int64_t NONE = std::numeric_limits<int64_t>::min();
    SIO s = (start == NONE) ? SIO{} : SIO{SI(start)};
    SIO e = (stop  == NONE) ? SIO{} : SIO{SI(stop)};
    SIO st = (step  == NONE) ? SIO{} : SIO{SI(step)};
    ST_TRY_BEGIN
        return new ST_TensorIndex_{ Idx(torch::indexing::Slice(s, e, st)) };
    ST_TRY_END
    return nullptr;
}
ST_TensorIndex smile_tensor_index_none(void) {
    ST_TRY_BEGIN return new ST_TensorIndex_{ Idx(torch::indexing::None) }; ST_TRY_END return nullptr;
}
void smile_tensor_index_free(ST_TensorIndex idx) { delete idx; }

ST_TensorIndexVec smile_tensor_index_vec_create(void) {
    return new ST_TensorIndexVec_;
}
void smile_tensor_index_vec_push(ST_TensorIndexVec v, ST_TensorIndex idx) {
    if (v && idx) v->vec.push_back(idx->idx);
}
void smile_tensor_index_vec_free(ST_TensorIndexVec v) { delete v; }

ST_Tensor smile_tensor_index(ST_Tensor t, ST_TensorIndexVec indices) {
    if (!t || !indices) return nullptr;
    MAKE_TENSOR(t->t.index(indices->vec));
}
void smile_tensor_index_put_(ST_Tensor t, ST_TensorIndexVec indices, ST_Tensor src) {
    if (t && indices && src) {
        ST_TRY_BEGIN t->t.index_put_(indices->vec, src->t); ST_TRY_END
    }
}
void smile_tensor_index_put_scalar_(ST_Tensor t, ST_TensorIndexVec indices, ST_Scalar s) {
    if (t && indices && s) {
        ST_TRY_BEGIN t->t.index_put_(indices->vec, s->s); ST_TRY_END
    }
}

ST_TensorVec smile_tensor_vec_create(void)                       { return new ST_TensorVec_; }
void          smile_tensor_vec_push(ST_TensorVec v, ST_Tensor t) { if (v&&t) v->vec.push_back(t->t); }
void          smile_tensor_vec_free(ST_TensorVec v)              { delete v; }

// =============================================================================
// Global torch functions
// =============================================================================

ST_Tensor smile_torch_view_as_complex(ST_Tensor t) { MAKE_TENSOR(torch::view_as_complex(t->t)); }
ST_Tensor smile_torch_view_as_real   (ST_Tensor t) { MAKE_TENSOR(torch::view_as_real(t->t)); }
ST_Tensor smile_torch_polar          (ST_Tensor a, ST_Tensor b) { MAKE_TENSOR(torch::polar(a->t, b->t)); }
ST_Tensor smile_torch_hstack         (ST_TensorVec v) { MAKE_TENSOR(torch::hstack(v->vec)); }
ST_Tensor smile_torch_vstack         (ST_TensorVec v) { MAKE_TENSOR(torch::vstack(v->vec)); }
ST_Tensor smile_torch_cat            (ST_TensorVec v, int64_t dim) {
    if (!v) { set_error("smile_torch_cat: null tensor vector"); return nullptr; }
    MAKE_TENSOR(torch::cat(v->vec, dim));
}
ST_Tensor smile_torch_stack          (ST_TensorVec v, int64_t dim) {
    if (!v) { set_error("smile_torch_stack: null tensor vector"); return nullptr; }
    MAKE_TENSOR(torch::stack(v->vec, dim));
}
ST_Tensor smile_torch_cumsum         (ST_Tensor t, int64_t dim) { MAKE_TENSOR(torch::cumsum(t->t, dim)); }
ST_Tensor smile_torch_logcumsumexp   (ST_Tensor t, int64_t dim) {
    if (!t) { set_error("smile_torch_logcumsumexp: null tensor"); return nullptr; }
    MAKE_TENSOR(at::logcumsumexp(t->t, dim));
}
ST_Tensor smile_torch_constant_pad_nd(ST_Tensor t, const int64_t *pad, int pad_len, double value) {
    if (!t || (!pad && pad_len > 0) || pad_len < 0 || (pad_len % 2) != 0) {
        set_error("smile_torch_constant_pad_nd: invalid arguments");
        return nullptr;
    }
    MAKE_TENSOR(at::constant_pad_nd(t->t, to_shape(pad, pad_len), value));
}
ST_Tensor smile_torch_solve_triangular(ST_Tensor A, ST_Tensor B, int upper, int left, int unitriangular) {
    if (!A || !B) { set_error("smile_torch_solve_triangular: null tensor"); return nullptr; }
    MAKE_TENSOR(at::linalg_solve_triangular(
        A->t, B->t, upper != 0, left != 0, unitriangular != 0));
}
ST_Tensor smile_torch_multinomial    (ST_Tensor t, int64_t n)   { MAKE_TENSOR(torch::multinomial(t->t, n)); }
ST_Tensor smile_torch_gather         (ST_Tensor t, int64_t dim, ST_Tensor idx) {
    MAKE_TENSOR(torch::gather(t->t, dim, idx->t));
}
ST_Tensor smile_torch_isin   (ST_Tensor e, ST_Tensor o) { MAKE_TENSOR(torch::isin(e->t, o->t)); }
ST_Tensor smile_torch_dropout(ST_Tensor t, double p, int training) {
    MAKE_TENSOR(torch::dropout(t->t, p, static_cast<bool>(training)));
}
void smile_torch_print(ST_Tensor t) {
    if (t) { ST_TRY_BEGIN torch::print(t->t); ST_TRY_END }
}

int smile_torch_sort(ST_Tensor t, int64_t dim, int desc,
                     ST_Tensor *sv, ST_Tensor *iv) {
    if (!t || !sv || !iv) return -1;
    ST_TRY_BEGIN
        auto [vals, idxs] = torch::sort(t->t, dim, static_cast<bool>(desc));
        *sv = new ST_Tensor_{ vals };
        *iv = new ST_Tensor_{ idxs };
        return 0;
    ST_TRY_END
    return -1;
}

ST_Tensor smile_torch_where_tt(ST_Tensor c, ST_Tensor i, ST_Tensor o) {
    MAKE_TENSOR(torch::where(c->t, i->t, o->t));
}
ST_Tensor smile_torch_where_ts(ST_Tensor c, ST_Tensor i, ST_Scalar o) {
    MAKE_TENSOR(torch::where(c->t, i->t, o->s));
}

// =============================================================================
// Attention — scaled_dot_product_attention
// =============================================================================

ST_Tensor smile_torch_scaled_dot_product_attention(
    ST_Tensor query,
    ST_Tensor key,
    ST_Tensor value,
    ST_Tensor attn_mask,
    double dropout_p,
    int is_causal,
    int has_scale,
    double scale) {
    if (!query || !key || !value) return nullptr;
    ST_TRY_BEGIN
        // Pass nullopt when no mask is provided; an uninitialized at::Tensor
        // is rejected by SDPA's dtype validation.
        std::optional<at::Tensor> mask;
        if (attn_mask) mask = attn_mask->t;

        std::optional<double> scale_opt;
        if (has_scale) scale_opt = scale;

        MAKE_TENSOR(at::scaled_dot_product_attention(
            query->t,
            key->t,
            value->t,
            mask,
            dropout_p,
            static_cast<bool>(is_causal),
            scale_opt));
    ST_TRY_END
    return nullptr;
}

ST_Tensor smile_torch_scaled_dot_product_attention_gqa(
    ST_Tensor query,
    ST_Tensor key,
    ST_Tensor value,
    ST_Tensor attn_mask,
    double dropout_p,
    int is_causal,
    int has_scale,
    double scale,
    int enable_gqa) {
    if (!query || !key || !value) {
        set_error("smile_torch_scaled_dot_product_attention_gqa: null query, key, or value");
        return nullptr;
    }
    ST_TRY_BEGIN
        std::optional<at::Tensor> mask;
        if (attn_mask) mask = attn_mask->t;

        std::optional<double> scale_opt;
        if (has_scale) scale_opt = scale;

        return new ST_Tensor_{ at::scaled_dot_product_attention(
            query->t,
            key->t,
            value->t,
            mask,
            dropout_p,
            static_cast<bool>(is_causal),
            scale_opt,
            static_cast<bool>(enable_gqa)) };
    ST_TRY_END
    return nullptr;
}

// =============================================================================
// Activation functions
// =============================================================================

ST_Tensor smile_torch_relu       (ST_Tensor x) { MAKE_TENSOR(torch::relu(x->t)); }
void      smile_torch_relu_      (ST_Tensor x) { if (x) x->t = torch::relu_(x->t); }
ST_Tensor smile_torch_gelu       (ST_Tensor x) { MAKE_TENSOR(torch::gelu(x->t)); }
void      smile_torch_gelu_      (ST_Tensor x) { if (x) x->t = torch::gelu(x->t); }
ST_Tensor smile_torch_glu        (ST_Tensor x) { MAKE_TENSOR(torch::glu(x->t)); }
ST_Tensor smile_torch_silu       (ST_Tensor x) { MAKE_TENSOR(torch::silu(x->t)); }
void      smile_torch_silu_      (ST_Tensor x) { if (x) torch::silu_(x->t); }
ST_Tensor smile_torch_softplus   (ST_Tensor x) { MAKE_TENSOR(torch::softplus(x->t)); }
ST_Tensor smile_torch_sigmoid    (ST_Tensor x) { MAKE_TENSOR(torch::sigmoid(x->t)); }
void      smile_torch_sigmoid_   (ST_Tensor x) { if (x) torch::sigmoid_(x->t); }
ST_Tensor smile_torch_tanh       (ST_Tensor x) { MAKE_TENSOR(torch::tanh(x->t)); }
void      smile_torch_tanh_      (ST_Tensor x) { if (x) torch::tanh_(x->t); }
ST_Tensor smile_torch_leaky_relu (ST_Tensor x, double s) {
    MAKE_TENSOR(torch::leaky_relu(x->t, at::Scalar(s)));
}
void smile_torch_leaky_relu_     (ST_Tensor x, double s) {
    if (x) { ST_TRY_BEGIN torch::leaky_relu_(x->t, at::Scalar(s)); ST_TRY_END }
}
ST_Tensor smile_torch_elu  (ST_Tensor x, double alpha) {
    MAKE_TENSOR(torch::elu(x->t, at::Scalar(alpha)));
}
void smile_torch_elu_      (ST_Tensor x, double alpha, double scale, double is) {
    if (x) { ST_TRY_BEGIN
        torch::elu_(x->t, at::Scalar(alpha), at::Scalar(scale), at::Scalar(is));
    ST_TRY_END }
}
ST_Tensor smile_torch_softmax    (ST_Tensor x, int64_t dim) { MAKE_TENSOR(torch::softmax(x->t, dim)); }
ST_Tensor smile_torch_log_softmax(ST_Tensor x, int64_t dim) { MAKE_TENSOR(torch::log_softmax(x->t, dim)); }
ST_Tensor smile_torch_log_sigmoid(ST_Tensor x) { MAKE_TENSOR(torch::log_sigmoid(x->t)); }
ST_Tensor smile_torch_mish       (ST_Tensor x) { MAKE_TENSOR(torch::mish(x->t)); }
void      smile_torch_mish_      (ST_Tensor x) { if (x) torch::mish_(x->t); }
ST_Tensor smile_torch_hardswish  (ST_Tensor x) { MAKE_TENSOR(torch::hardswish(x->t)); }
void      smile_torch_hardswish_ (ST_Tensor x) { if (x) torch::hardswish_(x->t); }
ST_Tensor smile_torch_hardshrink (ST_Tensor x, double lam) {
    MAKE_TENSOR(torch::hardshrink(x->t, at::Scalar(lam)));
}
ST_Tensor smile_torch_softshrink (ST_Tensor x, double lam) {
    MAKE_TENSOR(torch::softshrink(x->t, at::Scalar(lam)));
}
ST_Tensor smile_torch_tanhshrink (ST_Tensor x) { MAKE_TENSOR(torch::nn::functional::tanhshrink(x->t)); }

// =============================================================================
// Loss functions
// =============================================================================

ST_Tensor smile_torch_l1_loss   (ST_Tensor i, ST_Tensor t) { MAKE_TENSOR(torch::l1_loss(i->t, t->t)); }
ST_Tensor smile_torch_mse_loss  (ST_Tensor i, ST_Tensor t) { MAKE_TENSOR(torch::mse_loss(i->t, t->t)); }
ST_Tensor smile_torch_nll_loss  (ST_Tensor i, ST_Tensor t) { MAKE_TENSOR(torch::nll_loss(i->t, t->t)); }

ST_Tensor smile_torch_cross_entropy(ST_Tensor input, ST_Tensor target,
                                     int64_t ignore_index, ST_Reduction reduction) {
    MAKE_TENSOR(torch::cross_entropy_loss(
        input->t, target->t,
        /*weight=*/{},
        /*reduction=*/static_cast<int64_t>(reduction),
        /*ignore_index=*/ignore_index,
        /*label_smoothing=*/0.0));
}
ST_Tensor smile_torch_hinge_embedding_loss       (ST_Tensor i, ST_Tensor t) {
    MAKE_TENSOR(torch::hinge_embedding_loss(i->t, t->t));
}
ST_Tensor smile_torch_binary_cross_entropy       (ST_Tensor i, ST_Tensor t) {
    MAKE_TENSOR(torch::binary_cross_entropy(i->t, t->t));
}
ST_Tensor smile_torch_binary_cross_entropy_logits(ST_Tensor i, ST_Tensor t) {
    MAKE_TENSOR(torch::binary_cross_entropy_with_logits(i->t, t->t));
}
ST_Tensor smile_torch_smooth_l1_loss(ST_Tensor i, ST_Tensor t) {
    MAKE_TENSOR(torch::smooth_l1_loss(i->t, t->t));
}
ST_Tensor smile_torch_huber_loss(ST_Tensor i, ST_Tensor t, double delta) {
    MAKE_TENSOR(torch::huber_loss(i->t, t->t,
                                  torch::Reduction::Mean, delta));
}
ST_Tensor smile_torch_kl_div              (ST_Tensor i, ST_Tensor t) { MAKE_TENSOR(torch::kl_div(i->t, t->t)); }
ST_Tensor smile_torch_margin_ranking_loss (ST_Tensor i1, ST_Tensor i2, ST_Tensor t) {
    MAKE_TENSOR(torch::margin_ranking_loss(i1->t, i2->t, t->t));
}
ST_Tensor smile_torch_triplet_margin_loss (ST_Tensor a, ST_Tensor p, ST_Tensor n) {
    MAKE_TENSOR(torch::triplet_margin_loss(a->t, p->t, n->t));
}

// =============================================================================
// NoGradGuard
// =============================================================================

ST_NoGradGuard smile_no_grad_guard_create(void) {
    ST_TRY_BEGIN return new ST_NoGradGuard_{}; ST_TRY_END return nullptr;
}
void smile_no_grad_guard_free(ST_NoGradGuard g) { delete g; }

// =============================================================================
// Module
// =============================================================================

ST_Module smile_module_create(const char *name) {
    ST_TRY_BEGIN
        auto m = std::make_shared<torch::nn::Module>(name ? name : "");
        return new ST_Module_{ m };
    ST_TRY_END
    return nullptr;
}
void smile_module_free(ST_Module m) { delete m; }

const char *smile_module_name(ST_Module m) {
    if (!m) return "";
    return m->m->name().c_str();
}

void smile_module_register_module(ST_Module m, const char *name, ST_Module child) {
    if (m && child && name) {
        ST_TRY_BEGIN m->m->register_module(name, child->m); ST_TRY_END
    }
}
void smile_module_unregister_module(ST_Module m, const char *name) {
    if (m && name) {
        ST_TRY_BEGIN m->m->unregister_module(name); ST_TRY_END
    }
}
void smile_module_register_buffer(ST_Module m, const char *name, ST_Tensor t) {
    if (m && t && name) {
        ST_TRY_BEGIN m->m->register_buffer(name, t->t); ST_TRY_END
    }
}
void smile_module_register_parameter(ST_Module m, const char *name, ST_Tensor t) {
    if (m && t && name) {
        ST_TRY_BEGIN m->m->register_parameter(name, t->t); ST_TRY_END
    }
}

ST_TensorVec smile_module_parameters(ST_Module m) {
    if (!m) return nullptr;
    ST_TRY_BEGIN
        auto *v = new ST_TensorVec_;
        for (auto &p : m->m->parameters()) v->vec.push_back(p);
        return v;
    ST_TRY_END
    return nullptr;
}

ST_Tensor smile_module_parameter(ST_Module m, const char *name) {
    if (!m || !name) {
        set_error("smile_module_parameter: null module or name");
        return nullptr;
    }
    ST_TRY_BEGIN
        auto params = m->m->named_parameters(/*recurse=*/true);
        if (auto *p = params.find(name)) {
            return new ST_Tensor_{ *p };
        }
        return nullptr; // not found (no error set; caller checks null)
    ST_TRY_END
    return nullptr;
}

void smile_module_train(ST_Module m, int mode) {
    if (m) { ST_TRY_BEGIN m->m->train(static_cast<bool>(mode)); ST_TRY_END }
}
void smile_module_eval (ST_Module m) {
    if (m) { ST_TRY_BEGIN m->m->eval(); ST_TRY_END }
}
int smile_module_is_training(ST_Module m) {
    return m ? (m->m->is_training() ? 1 : 0) : 0;
}

void smile_module_set_requires_grad(ST_Module m, int requires_grad) {
    if (!m) return;
    ST_TRY_BEGIN
        const bool rg = requires_grad != 0;
        for (auto &p : m->m->parameters(/*recurse=*/true)) {
            p.set_requires_grad(rg);
        }
    ST_TRY_END
}

void smile_module_to_device(ST_Module m, ST_Device device, int non_blocking) {
    if (m && device) {
        ST_TRY_BEGIN m->m->to(device->d, static_cast<bool>(non_blocking)); ST_TRY_END
    }
}
void smile_module_to_dtype(ST_Module m, ST_Device device, ST_DType dtype, int non_blocking) {
    if (m && device) {
        ST_TRY_BEGIN
            m->m->to(device->d, to_scalar_type(dtype), static_cast<bool>(non_blocking));
        ST_TRY_END
    }
}

void smile_module_save(ST_Module m, ST_OutputArchive a) {
    if (m && a) { ST_TRY_BEGIN m->m->save(a->archive); ST_TRY_END }
}
void smile_module_load(ST_Module m, ST_InputArchive a) {
    if (m && a) { ST_TRY_BEGIN m->m->load(a->archive); ST_TRY_END }
}

int smile_module_load_state_dict(ST_Module m,
                                 const char **names,
                                 ST_Tensor *tensors,
                                 int64_t n,
                                 int strict) {
    if (!m || !names || !tensors || n < 0) {
        set_error("smile_module_load_state_dict: invalid arguments");
        return -1;
    }
    ST_TRY_BEGIN
        // Match torch.nn.Module.load_state_dict: copy_ into leaf parameters
        // that require grad must run under NoGradGuard, otherwise
        // check_inplace fails ("leaf Variable that requires grad...").
        torch::NoGradGuard no_grad;

        std::unordered_map<std::string, at::Tensor> state;
        state.reserve(static_cast<size_t>(n));
        for (int64_t i = 0; i < n; i++) {
            if (!names[i] || !tensors[i]) {
                set_error("smile_module_load_state_dict: null name or tensor at index "
                          + std::to_string(i));
                return -1;
            }
            state.emplace(names[i], tensors[i]->t);
        }

        auto params = m->m->named_parameters(/*recurse=*/true);
        std::unordered_set<std::string> used;
        used.reserve(params.size());

        for (auto &p : params) {
            auto it = state.find(p.key());
            if (it == state.end()) {
                if (strict) {
                    set_error("smile_module_load_state_dict: missing key '" + p.key() + "'");
                    return -1;
                }
                continue;
            }
            p.value().copy_(it->second);
            used.insert(p.key());
        }

        if (strict) {
            for (auto &kv : state) {
                if (!used.count(kv.first)) {
                    set_error("smile_module_load_state_dict: unexpected key '" + kv.first + "'");
                    return -1;
                }
            }
        }
        return 0;
    ST_TRY_END
    return -1;
}

ST_NamedTensors smile_module_named_tensors(ST_Module m, int include_buffers) {
    if (!m) { set_error("smile_module_named_tensors: null module"); return nullptr; }
    ST_TRY_BEGIN
        auto *v = new ST_NamedTensors_;
        for (auto &p : m->m->named_parameters(/*recurse=*/true)) v->items.emplace_back(p.key(), p.value());
        if (include_buffers) {
            for (auto &b : m->m->named_buffers(/*recurse=*/true)) v->items.emplace_back(b.key(), b.value());
        }
        return v;
    ST_TRY_END
    return nullptr;
}
int64_t smile_named_tensors_size(ST_NamedTensors v) { return v ? static_cast<int64_t>(v->items.size()) : 0; }
const char *smile_named_tensors_name(ST_NamedTensors v, int64_t i) {
    if (!v || i < 0 || i >= static_cast<int64_t>(v->items.size())) return nullptr;
    return v->items[static_cast<size_t>(i)].first.c_str();
}
ST_Tensor smile_named_tensors_tensor(ST_NamedTensors v, int64_t i) {
    if (!v || i < 0 || i >= static_cast<int64_t>(v->items.size())) { set_error("smile_named_tensors_tensor: index out of range"); return nullptr; }
    ST_TRY_BEGIN
        return new ST_Tensor_{ v->items[static_cast<size_t>(i)].second };
    ST_TRY_END
    return nullptr;
}
void smile_named_tensors_free(ST_NamedTensors v) { delete v; }

ST_NamedTensors smile_module_named_parameters(ST_Module m, int recurse) {
    if (!m) { set_error("smile_module_named_parameters: null module"); return nullptr; }
    ST_TRY_BEGIN
        auto *v = new ST_NamedTensors_;
        for (auto &p : m->m->named_parameters(recurse != 0)) v->items.emplace_back(p.key(), p.value());
        return v;
    ST_TRY_END
    return nullptr;
}

ST_NamedTensors smile_module_named_buffers(ST_Module m, int recurse) {
    if (!m) { set_error("smile_module_named_buffers: null module"); return nullptr; }
    ST_TRY_BEGIN
        auto *v = new ST_NamedTensors_;
        for (auto &b : m->m->named_buffers(recurse != 0)) v->items.emplace_back(b.key(), b.value());
        return v;
    ST_TRY_END
    return nullptr;
}

void smile_tensor_zero_grad(ST_Tensor t, int set_to_none) {
    if (!t) return;
    ST_TRY_BEGIN
        auto &grad = t->t.mutable_grad();
        if (!grad.defined()) return;
        if (set_to_none) {
            grad = at::Tensor();
        } else {
            torch::NoGradGuard no_grad;
            grad.detach_();
            grad.zero_();
        }
    ST_TRY_END
}

struct ST_FunctionFrame_ {
    torch::autograd::AutogradContext *ctx;
    torch::autograd::variable_list outputs;
    std::string error;
};

namespace {
/** Releases the Java state of a call when its graph node is destroyed. */
struct FunctionReleaser : torch::CustomClassHolder {
    st_function_release release;
    int64_t id;
    FunctionReleaser(st_function_release release, int64_t id) : release(release), id(id) {}
    ~FunctionReleaser() override { release(id); }
};

struct PendingFunction {
    int64_t id;
    st_function_call forward;
    st_function_call backward;
    st_function_release release;
};
/** Hands the callbacks to forward, whose arguments must all be tensors. */
thread_local PendingFunction pending_function;

torch::autograd::variable_list call_java(st_function_call call, int64_t id, torch::autograd::AutogradContext *ctx,
                                         const torch::autograd::variable_list &tensors) {
    ST_FunctionFrame_ frame{ ctx, {}, {} };
    std::vector<ST_Tensor> handles;
    handles.reserve(tensors.size());
    for (const auto &t : tensors) handles.push_back(t.defined() ? new ST_Tensor_{ t } : nullptr);
    if (call(id, handles.data(), static_cast<int64_t>(handles.size()), &frame) != 0) {
        throw std::runtime_error(frame.error.empty() ? "custom autograd function failed" : frame.error);
    }
    return frame.outputs;
}

struct SmileFunction : torch::autograd::Function<SmileFunction> {
    static torch::autograd::variable_list forward(torch::autograd::AutogradContext *ctx,
                                                  at::TensorList inputs) {
        const PendingFunction call = pending_function;  // a nested apply overwrites it
        ctx->saved_data["id"] = call.id;
        ctx->saved_data["backward"] = static_cast<int64_t>(reinterpret_cast<uintptr_t>(call.backward));
        ctx->saved_data["releaser"] = c10::IValue::make_capsule(
                c10::make_intrusive<FunctionReleaser>(call.release, call.id));
        return call_java(call.forward, call.id, ctx, inputs.vec());
    }

    static torch::autograd::variable_list backward(torch::autograd::AutogradContext *ctx,
                                                   torch::autograd::variable_list grads) {
        auto call = reinterpret_cast<st_function_call>(
                static_cast<uintptr_t>(ctx->saved_data["backward"].toInt()));
        return call_java(call, ctx->saved_data["id"].toInt(), ctx, grads);
    }
};

std::vector<at::Tensor> unwrap(ST_Tensor *tensors, int64_t n) {
    std::vector<at::Tensor> list;
    list.reserve(static_cast<size_t>(n));
    for (int64_t i = 0; i < n; i++) list.push_back(tensors[i] ? tensors[i]->t : at::Tensor());
    return list;
}
}  // namespace

int smile_autograd_function_apply(int64_t id, st_function_call forward, st_function_call backward,
                                  st_function_release release, ST_Tensor *inputs, int64_t n,
                                  ST_Tensor *outputs, int max_outputs) {
    ST_TRY_BEGIN
        auto list = unwrap(inputs, n);
        pending_function = { id, forward, backward, release };
        // apply() only sees the tensors of a TensorList: a vector would pass for a non-tensor argument.
        auto results = SmileFunction::apply(at::TensorList(list));
        if (static_cast<int64_t>(results.size()) > max_outputs) {
            set_error("smile_autograd_function_apply: too many outputs");
            return -1;
        }
        for (size_t i = 0; i < results.size(); i++) outputs[i] = new ST_Tensor_{ results[i] };
        return static_cast<int>(results.size());
    ST_TRY_END
    return -1;
}

void smile_function_frame_outputs(ST_FunctionFrame frame, ST_Tensor *tensors, int64_t n) {
    ST_TRY_BEGIN frame->outputs = unwrap(tensors, n); ST_TRY_END
}

void smile_function_frame_save(ST_FunctionFrame frame, ST_Tensor *tensors, int64_t n) {
    ST_TRY_BEGIN frame->ctx->save_for_backward(unwrap(tensors, n)); ST_TRY_END
}

void smile_function_frame_mark_non_differentiable(ST_FunctionFrame frame, ST_Tensor *tensors, int64_t n) {
    ST_TRY_BEGIN frame->ctx->mark_non_differentiable(unwrap(tensors, n)); ST_TRY_END
}

int smile_function_frame_saved(ST_FunctionFrame frame, ST_Tensor *tensors, int max_tensors) {
    ST_TRY_BEGIN
        auto saved = frame->ctx->get_saved_variables();
        if (static_cast<int64_t>(saved.size()) > max_tensors) {
            set_error("smile_function_frame_saved: too many saved tensors");
            return -1;
        }
        for (size_t i = 0; i < saved.size(); i++) {
            tensors[i] = saved[i].defined() ? new ST_Tensor_{ saved[i] } : nullptr;
        }
        return static_cast<int>(saved.size());
    ST_TRY_END
    return -1;
}

int smile_function_frame_needs_input_grad(ST_FunctionFrame frame, int64_t i) {
    ST_TRY_BEGIN return frame->ctx->needs_input_grad(static_cast<size_t>(i)) ? 1 : 0; ST_TRY_END
    return 1;
}

void smile_function_frame_fail(ST_FunctionFrame frame, const char *message) {
    if (frame && message) frame->error = message;
}

int smile_grad_mode_set(int enabled) {
    const bool previous = at::GradMode::is_enabled();
    at::GradMode::set_enabled(enabled != 0);
    return previous ? 1 : 0;
}

int smile_autograd_grad(ST_Tensor *outputs, int64_t n_outputs, ST_Tensor *inputs, int64_t n_inputs,
                        ST_Tensor *grad_outputs, int retain_graph, int create_graph, int allow_unused,
                        ST_Tensor *results) {
    ST_TRY_BEGIN
        auto ys = unwrap(outputs, n_outputs);
        auto xs = unwrap(inputs, n_inputs);
        std::vector<at::Tensor> seeds;
        if (grad_outputs) seeds = unwrap(grad_outputs, n_outputs);
        auto grads = torch::autograd::grad(ys, xs, seeds, retain_graph != 0, create_graph != 0,
                                           allow_unused != 0);
        for (size_t i = 0; i < grads.size(); i++) {
            results[i] = grads[i].defined() ? new ST_Tensor_{ grads[i] } : nullptr;
        }
        return 0;
    ST_TRY_END
    return -1;
}

void smile_tensor_backward_ex(ST_Tensor t, ST_Tensor gradient, int retain_graph, int create_graph) {
    if (!t) { set_error("smile_tensor_backward_ex: null tensor"); return; }
    ST_TRY_BEGIN
        t->t.backward(gradient ? gradient->t : at::Tensor(), retain_graph != 0, create_graph != 0);
    ST_TRY_END
}

void smile_tensor_retain_grad(ST_Tensor t) {
    if (!t) { set_error("smile_tensor_retain_grad: null tensor"); return; }
    ST_TRY_BEGIN t->t.retain_grad(); ST_TRY_END
}

int64_t smile_tensor_register_hook(ST_Tensor t, int64_t id, st_function_call hook,
                                   st_function_release release) {
    if (!t) { set_error("smile_tensor_register_hook: null tensor"); return -1; }
    ST_TRY_BEGIN
        auto releaser = std::make_shared<FunctionReleaser>(release, id);
        return static_cast<int64_t>(t->t.register_hook([=](const at::Tensor &grad) -> at::Tensor {
            (void)releaser;  // released with the hook
            auto results = call_java(hook, id, nullptr, { grad });
            return results.empty() || !results[0].defined() ? grad : results[0];
        }));
    ST_TRY_END
    // The releaser ran if the registration failed.
    return -1;
}

void smile_tensor_remove_hook(ST_Tensor t, int64_t position) {
    if (!t) return;
    ST_TRY_BEGIN t->t.remove_hook(static_cast<unsigned>(position)); ST_TRY_END
}

int smile_autograd_set_anomaly(int enabled, int check_nan) {
    const int previous = (torch::autograd::AnomalyMode::is_enabled() ? 1 : 0)
                       | (torch::autograd::AnomalyMode::should_check_nan() ? 2 : 0);
    torch::autograd::AnomalyMode::set_enabled(enabled != 0, check_nan != 0);
    return previous;
}

int smile_autograd_is_checkpoint_valid(void) {
    ST_TRY_BEGIN return torch::autograd::Engine::get_default_engine().is_checkpoint_valid() ? 1 : 0; ST_TRY_END
    return 0;
}

struct ST_Stream_ { c10::Stream stream; };
struct ST_Event_ { c10::Event event; };

static const c10::impl::DeviceGuardImplInterface *stream_impl(c10::DeviceType type) {
    return c10::impl::getDeviceGuardImpl(type);
}

ST_Stream smile_stream_new(int device_type, int8_t index) {
    ST_TRY_BEGIN
        const auto type = to_device_type(device_type);
        return new ST_Stream_{ stream_impl(type)->getStreamFromGlobalPool(c10::Device(type, index), false) };
    ST_TRY_END
    return nullptr;
}

ST_Stream smile_stream_current(int device_type, int8_t index) {
    ST_TRY_BEGIN
        const auto type = to_device_type(device_type);
        return new ST_Stream_{ stream_impl(type)->getStream(c10::Device(type, index)) };
    ST_TRY_END
    return nullptr;
}

ST_Stream smile_stream_exchange(ST_Stream s) {
    ST_TRY_BEGIN
        return new ST_Stream_{ stream_impl(s->stream.device_type())->exchangeStream(s->stream) };
    ST_TRY_END
    return nullptr;
}

void smile_stream_synchronize(ST_Stream s) { ST_TRY_BEGIN s->stream.synchronize(); ST_TRY_END }

int smile_stream_query(ST_Stream s) {
    ST_TRY_BEGIN return s->stream.query() ? 1 : 0; ST_TRY_END
    return -1;
}

void smile_stream_free(ST_Stream s) { delete s; }

ST_Event smile_event_new(int device_type, int timing) {
    ST_TRY_BEGIN
        return new ST_Event_{ c10::Event(to_device_type(device_type),
                timing ? c10::EventFlag::BACKEND_DEFAULT : c10::EventFlag::PYTORCH_DEFAULT) };
    ST_TRY_END
    return nullptr;
}

void smile_event_record(ST_Event e, ST_Stream s) { ST_TRY_BEGIN e->event.record(s->stream); ST_TRY_END }
void smile_event_block(ST_Event e, ST_Stream s) { ST_TRY_BEGIN e->event.block(s->stream); ST_TRY_END }
void smile_event_synchronize(ST_Event e) { ST_TRY_BEGIN e->event.synchronize(); ST_TRY_END }

int smile_event_query(ST_Event e) {
    ST_TRY_BEGIN return e->event.query() ? 1 : 0; ST_TRY_END
    return -1;
}

double smile_event_elapsed_ms(ST_Event start, ST_Event end) {
    ST_TRY_BEGIN return start->event.elapsedTime(end->event); ST_TRY_END
    return 0;
}

void smile_event_free(ST_Event e) { delete e; }

void smile_tensor_record_stream(ST_Tensor t, ST_Stream s) {
    ST_TRY_BEGIN t->t.record_stream(s->stream); ST_TRY_END
}

struct ST_Autocast_ {
    at::DeviceType device;
    bool enabled;
    bool cache;
    at::ScalarType dtype;
};

ST_Autocast smile_autocast_enter(int device_type, int dtype, int cache_enabled) {
    ST_TRY_BEGIN
        auto device = to_device_type(device_type);
        auto scalar = static_cast<at::ScalarType>(dtype);
        if (!at::autocast::is_autocast_available(device)) {
            set_error("smile_autocast_enter: autocast is not available for this device");
            return nullptr;
        }
        if (scalar != at::kBFloat16 && scalar != at::kHalf) {
            set_error("smile_autocast_enter: the dtype must be Half or BFloat16");
            return nullptr;
        }
        auto *previous = new ST_Autocast_{ device, at::autocast::is_autocast_enabled(device),
                                           at::autocast::is_autocast_cache_enabled(),
                                           at::autocast::get_autocast_dtype(device) };
        // The cast cache isn't keyed by dtype: a region nested in one of another dtype mustn't reuse it.
        if (previous->enabled && previous->dtype != scalar) at::autocast::clear_cache();
        at::autocast::set_autocast_enabled(device, true);
        at::autocast::set_autocast_dtype(device, scalar);
        at::autocast::set_autocast_cache_enabled(cache_enabled != 0);
        at::autocast::increment_nesting();
        return previous;
    ST_TRY_END
    return nullptr;
}

void smile_autocast_exit(ST_Autocast autocast) {
    if (!autocast) return;
    ST_TRY_BEGIN
        const bool dtype_changes = autocast->enabled
                && at::autocast::get_autocast_dtype(autocast->device) != autocast->dtype;
        if (at::autocast::decrement_nesting() == 0 || dtype_changes) {
            at::autocast::clear_cache();
        }
        at::autocast::set_autocast_enabled(autocast->device, autocast->enabled);
        at::autocast::set_autocast_dtype(autocast->device, autocast->dtype);
        at::autocast::set_autocast_cache_enabled(autocast->cache);
    ST_TRY_END
    delete autocast;
}

int smile_autocast_dtype(int device_type) {
    ST_TRY_BEGIN
        auto device = to_device_type(device_type);
        return at::autocast::is_autocast_enabled(device)
                ? static_cast<int>(at::autocast::get_autocast_dtype(device)) : -1;
    ST_TRY_END
    return -1;
}

int smile_module_load_weights(ST_Module m, const char **names, ST_Tensor *tensors, int64_t n, int strict) {
    if (!m || (n > 0 && (!names || !tensors)) || n < 0) {
        set_error("smile_module_load_weights: invalid arguments");
        return -1;
    }
    ST_TRY_BEGIN
        torch::NoGradGuard no_grad;   // copy_ into leaf parameters that require grad
        std::unordered_map<std::string, at::Tensor> state;
        state.reserve(static_cast<size_t>(n));
        for (int64_t i = 0; i < n; i++) {
            if (!names[i] || !tensors[i]) {
                set_error("smile_module_load_weights: null name or tensor at index " + std::to_string(i));
                return -1;
            }
            state.emplace(names[i], tensors[i]->t);
        }
        std::unordered_set<std::string> used;
        std::string missing;
        auto copy_in = [&](const std::string &key, at::Tensor &dst) {
            auto it = state.find(key);
            if (it == state.end()) { if (!missing.empty()) missing += ", "; missing += key; return; }
            if (dst.sizes() != it->second.sizes()) {
                throw std::runtime_error("smile_module_load_weights: shape mismatch for '" + key + "'");
            }
            dst.copy_(it->second);
            used.insert(key);
        };
        for (auto &p : m->m->named_parameters(/*recurse=*/true)) copy_in(p.key(), p.value());
        for (auto &b : m->m->named_buffers(/*recurse=*/true)) copy_in(b.key(), b.value());
        if (strict) {
            std::string unexpected;
            for (auto &kv : state) {
                if (!used.count(kv.first)) { if (!unexpected.empty()) unexpected += ", "; unexpected += kv.first; }
            }
            if (!missing.empty() || !unexpected.empty()) {
                set_error("smile_module_load_weights: missing keys [" + missing + "], unexpected keys [" + unexpected + "]");
                return -1;
            }
        }
        return 0;
    ST_TRY_END
    return -1;
}

// =============================================================================
// ModuleList
// =============================================================================

ST_ModuleList smile_module_list_create(void) {
    ST_TRY_BEGIN
        return new ST_ModuleList_{ std::make_shared<torch::nn::ModuleListImpl>() };
    ST_TRY_END
    return nullptr;
}
void    smile_module_list_free(ST_ModuleList ml) { delete ml; }
void    smile_module_list_push_back(ST_ModuleList ml, ST_Module m) {
    if (ml && m) { ST_TRY_BEGIN ml->ml->push_back(m->m); ST_TRY_END }
}
int64_t smile_module_list_size(ST_ModuleList ml) {
    return ml ? static_cast<int64_t>(ml->ml->size()) : 0;
}
ST_Module smile_module_list_get(ST_ModuleList ml, int64_t i) {
    if (!ml) return nullptr;
    ST_TRY_BEGIN
        return new ST_Module_{ ml->ml->ptr(i) };
    ST_TRY_END
    return nullptr;
}
ST_Module smile_module_list_as_module(ST_ModuleList ml) {
    if (!ml) return nullptr;
    ST_TRY_BEGIN
        return new ST_Module_{ std::static_pointer_cast<torch::nn::Module>(ml->ml) };
    ST_TRY_END
    return nullptr;
}

// =============================================================================
// Archive (checkpointing)
// =============================================================================

ST_InputArchive smile_input_archive_create(void) {
    ST_TRY_BEGIN return new ST_InputArchive_{}; ST_TRY_END return nullptr;
}
void smile_input_archive_free(ST_InputArchive a) { delete a; }

int smile_input_archive_load_from(ST_InputArchive a, const char *path, ST_Device device) {
    if (!a || !path) return -1;
    ST_TRY_BEGIN
        if (device)
            a->archive.load_from(path, device->d);
        else
            a->archive.load_from(path);
        return 0;
    ST_TRY_END
    return -1;
}

ST_OutputArchive smile_output_archive_create(void) {
    ST_TRY_BEGIN return new ST_OutputArchive_{ torch::serialize::OutputArchive() }; ST_TRY_END return nullptr;
}
void smile_output_archive_free(ST_OutputArchive a) { delete a; }

int smile_output_archive_save_to(ST_OutputArchive a, const char *path) {
    if (!a || !path) return -1;
    ST_TRY_BEGIN a->archive.save_to(path); return 0; ST_TRY_END
    return -1;
}

// =============================================================================
// Layer modules — helper macro
// =============================================================================

/** Wraps a layer module's nn::Module pointer as a borrowed ST_Module view.
 *  The returned handle shares ownership with the layer; do NOT call
 *  smile_module_free() on it. */
#define BORROW_MODULE(layer_ptr, holder_field) \
    ST_TRY_BEGIN \
        return new ST_Module_{ (layer_ptr)->holder_field.ptr() }; \
    ST_TRY_END \
    return nullptr

// =============================================================================
// Linear
// =============================================================================

ST_Linear smile_linear_create(int64_t in, int64_t out, int bias) {
    ST_TRY_BEGIN
        EmptyLinear linear(in, out, static_cast<bool>(bias), c10::Device(c10::kCPU));
        linear->reset_parameters();
        return new ST_Linear_{ std::move(linear) };
    ST_TRY_END
    return nullptr;
}

ST_Linear smile_linear_create_uninitialized(int64_t in, int64_t out, int bias,
                                            int device_type, int8_t device_index) {
    ST_TRY_BEGIN
        // torch::empty only — no Kaiming fill (weights overwritten on load).
        c10::Device device(to_device_type(device_type), device_index);
        return new ST_Linear_{ EmptyLinear(in, out, static_cast<bool>(bias), device) };
    ST_TRY_END
    return nullptr;
}

void      smile_linear_free  (ST_Linear l) { delete l; }
ST_Tensor smile_linear_forward(ST_Linear l, ST_Tensor input) {
    if (!l || !input) return nullptr;
    MAKE_TENSOR(l->mod->forward(input->t));
}
ST_Tensor smile_linear_weight(ST_Linear l) {
    if (!l) return nullptr;
    return new ST_Tensor_{ l->mod->weight };
}
ST_Module smile_linear_as_module(ST_Linear l) {
    if (!l) return nullptr;
    BORROW_MODULE(l, mod);
}

// =============================================================================
// Conv1d
// =============================================================================

ST_Conv1d smile_conv1d_create(int64_t in_channels,
                              int64_t out_channels,
                              int64_t kernel_size,
                              int64_t stride,
                              int64_t padding,
                              int64_t dilation,
                              int64_t groups,
                              int bias,
                              ST_PaddingMode pad_mode) {
    if (in_channels <= 0 || out_channels <= 0 || kernel_size <= 0
        || stride <= 0 || padding < 0 || dilation <= 0 || groups <= 0) {
        set_error("smile_conv1d_create: invalid positive/non-negative convolution dimensions");
        return nullptr;
    }
    if ((in_channels % groups) != 0 || (out_channels % groups) != 0) {
        set_error("smile_conv1d_create: in_channels and out_channels must be divisible by groups");
        return nullptr;
    }
    ST_TRY_BEGIN
        torch::nn::detail::conv_padding_mode_t pm;
        switch (pad_mode) {
            case ST_PAD_REFLECT:   pm = torch::kReflect;   break;
            case ST_PAD_REPLICATE: pm = torch::kReplicate; break;
            case ST_PAD_CIRCULAR:  pm = torch::kCircular;  break;
            default:               pm = torch::kZeros;     break;
        }
        auto opts = torch::nn::Conv1dOptions(in_channels, out_channels, kernel_size)
                        .stride(stride)
                        .padding(padding)
                        .dilation(dilation)
                        .groups(groups)
                        .bias(bias != 0)
                        .padding_mode(pm);
        return new ST_Conv1d_{ torch::nn::Conv1d(opts) };
    ST_TRY_END
    return nullptr;
}

void smile_conv1d_free(ST_Conv1d c) { delete c; }

ST_Tensor smile_conv1d_forward(ST_Conv1d c, ST_Tensor input) {
    if (!c || !input) {
        set_error("smile_conv1d_forward: null argument");
        return nullptr;
    }
    MAKE_TENSOR(c->mod->forward(input->t));
}

ST_Module smile_conv1d_as_module(ST_Conv1d c) {
    if (!c) {
        set_error("smile_conv1d_as_module: null Conv1d handle");
        return nullptr;
    }
    BORROW_MODULE(c, mod);
}

// =============================================================================
// Conv2d
// =============================================================================

ST_Conv2d smile_conv2d_create(int64_t in, int64_t out,
                               const int64_t *kernel,
                               const int64_t *stride,
                               const int64_t *padding,
                               const int64_t *dilation,
                               int64_t groups, int bias,
                               ST_PaddingMode pad_mode) {
    ST_TRY_BEGIN
        auto ks  = param2(kernel,  1);
        auto st  = param2(stride,  1);
        auto pd  = param2(padding, 0);
        auto di  = param2(dilation,1);

        torch::nn::detail::conv_padding_mode_t pm;
        switch (pad_mode) {
            case ST_PAD_REFLECT:   pm = torch::kReflect;   break;
            case ST_PAD_REPLICATE: pm = torch::kReplicate; break;
            case ST_PAD_CIRCULAR:  pm = torch::kCircular;  break;
            default:               pm = torch::kZeros;     break;
        }

        auto opts = torch::nn::Conv2dOptions(in, out, ks)
                        .stride(st).padding(pd).dilation(di)
                        .groups(groups).bias(static_cast<bool>(bias))
                        .padding_mode(pm);
        return new ST_Conv2d_{ torch::nn::Conv2d(opts) };
    ST_TRY_END
    return nullptr;
}
void      smile_conv2d_free   (ST_Conv2d c) { delete c; }
ST_Tensor smile_conv2d_forward(ST_Conv2d c, ST_Tensor i) {
    if (!c||!i) return nullptr;
    MAKE_TENSOR(c->mod->forward(i->t));
}
ST_Module smile_conv2d_as_module(ST_Conv2d c) {
    if (!c) return nullptr; BORROW_MODULE(c, mod);
}

// =============================================================================
// BatchNorm1d / BatchNorm2d
// =============================================================================

ST_BatchNorm1d smile_batchnorm1d_create(int64_t ch, double eps, double mom, int affine) {
    ST_TRY_BEGIN
        auto opts = torch::nn::BatchNormOptions(ch).eps(eps).momentum(mom)
                                                   .affine(static_cast<bool>(affine));
        return new ST_BatchNorm1d_{ torch::nn::BatchNorm1d(opts) };
    ST_TRY_END return nullptr;
}
void      smile_batchnorm1d_free   (ST_BatchNorm1d b) { delete b; }
ST_Tensor smile_batchnorm1d_forward(ST_BatchNorm1d b, ST_Tensor i) {
    if (!b||!i) return nullptr; MAKE_TENSOR(b->mod->forward(i->t));
}
ST_Module smile_batchnorm1d_as_module(ST_BatchNorm1d b) {
    if (!b) return nullptr; BORROW_MODULE(b, mod);
}

ST_BatchNorm2d smile_batchnorm2d_create(int64_t ch, double eps, double mom, int affine) {
    ST_TRY_BEGIN
        auto opts = torch::nn::BatchNormOptions(ch).eps(eps).momentum(mom)
                                                   .affine(static_cast<bool>(affine));
        return new ST_BatchNorm2d_{ torch::nn::BatchNorm2d(opts) };
    ST_TRY_END return nullptr;
}
void      smile_batchnorm2d_free   (ST_BatchNorm2d b) { delete b; }
ST_Tensor smile_batchnorm2d_forward(ST_BatchNorm2d b, ST_Tensor i) {
    if (!b||!i) return nullptr; MAKE_TENSOR(b->mod->forward(i->t));
}
ST_Module smile_batchnorm2d_as_module(ST_BatchNorm2d b) {
    if (!b) return nullptr; BORROW_MODULE(b, mod);
}

// =============================================================================
// Dropout
// =============================================================================

ST_Dropout smile_dropout_create(double p, int inplace) {
    ST_TRY_BEGIN
        auto opts = torch::nn::DropoutOptions().p(p).inplace(static_cast<bool>(inplace));
        return new ST_Dropout_{ torch::nn::Dropout(opts) };
    ST_TRY_END return nullptr;
}
void      smile_dropout_free   (ST_Dropout d) { delete d; }
ST_Tensor smile_dropout_forward(ST_Dropout d, ST_Tensor i) {
    if (!d||!i) return nullptr; MAKE_TENSOR(d->mod->forward(i->t));
}
int       smile_dropout_is_training(ST_Dropout d) {
    return d ? (d->mod->is_training() ? 1 : 0) : 0;
}
ST_Module smile_dropout_as_module(ST_Dropout d) {
    if (!d) return nullptr; BORROW_MODULE(d, mod);
}

// =============================================================================
// Embedding
// =============================================================================

ST_Embedding smile_embedding_create(int64_t num, int64_t dim) {
    ST_TRY_BEGIN
        EmptyEmbedding emb(num, dim, c10::Device(c10::kCPU));
        emb->reset_parameters();
        return new ST_Embedding_{ std::move(emb) };
    ST_TRY_END
    return nullptr;
}

ST_Embedding smile_embedding_create_uninitialized(int64_t num, int64_t dim,
                                                  int device_type, int8_t device_index) {
    ST_TRY_BEGIN
        c10::Device device(to_device_type(device_type), device_index);
        return new ST_Embedding_{ EmptyEmbedding(num, dim, device) };
    ST_TRY_END
    return nullptr;
}

void      smile_embedding_free   (ST_Embedding e) { delete e; }
ST_Tensor smile_embedding_forward(ST_Embedding e, ST_Tensor i) {
    if (!e||!i) return nullptr; MAKE_TENSOR(e->mod->forward(i->t));
}
ST_Module smile_embedding_as_module(ST_Embedding e) {
    if (!e) return nullptr; BORROW_MODULE(e, mod);
}

// =============================================================================
// GroupNorm
// =============================================================================

ST_GroupNorm smile_groupnorm_create(int64_t groups, int64_t channels, double eps, int affine) {
    ST_TRY_BEGIN
        auto opts = torch::nn::GroupNormOptions(groups, channels)
                        .eps(eps).affine(static_cast<bool>(affine));
        return new ST_GroupNorm_{ torch::nn::GroupNorm(opts) };
    ST_TRY_END return nullptr;
}
void      smile_groupnorm_free   (ST_GroupNorm g) { delete g; }
ST_Tensor smile_groupnorm_forward(ST_GroupNorm g, ST_Tensor i) {
    if (!g||!i) return nullptr; MAKE_TENSOR(g->mod->forward(i->t));
}
ST_Module smile_groupnorm_as_module(ST_GroupNorm g) {
    if (!g) return nullptr; BORROW_MODULE(g, mod);
}

// =============================================================================
// LayerNorm
// =============================================================================

ST_LayerNorm smile_layernorm_create(const int64_t *normalized_shape,
                                    int ndim,
                                    double eps,
                                    int elementwise_affine) {
    if (!normalized_shape || ndim <= 0) {
        set_error("smile_layernorm_create: normalized_shape must be non-empty");
        return nullptr;
    }
    for (int i = 0; i < ndim; i++) {
        if (normalized_shape[i] <= 0) {
            set_error("smile_layernorm_create: normalized_shape entries must be positive");
            return nullptr;
        }
    }
    if (!std::isfinite(eps) || eps < 0.0) {
        set_error("smile_layernorm_create: eps must be finite and non-negative");
        return nullptr;
    }
    ST_TRY_BEGIN
        auto opts = torch::nn::LayerNormOptions(to_shape(normalized_shape, ndim))
                        .eps(eps)
                        .elementwise_affine(elementwise_affine != 0);
        return new ST_LayerNorm_{ torch::nn::LayerNorm(opts) };
    ST_TRY_END
    return nullptr;
}

void smile_layernorm_free(ST_LayerNorm ln) { delete ln; }

ST_Tensor smile_layernorm_forward(ST_LayerNorm ln, ST_Tensor input) {
    if (!ln || !input) {
        set_error("smile_layernorm_forward: null argument");
        return nullptr;
    }
    MAKE_TENSOR(ln->mod->forward(input->t));
}

ST_Module smile_layernorm_as_module(ST_LayerNorm ln) {
    if (!ln) {
        set_error("smile_layernorm_as_module: null LayerNorm handle");
        return nullptr;
    }
    BORROW_MODULE(ln, mod);
}

// =============================================================================
// MaxPool2d
// =============================================================================

ST_MaxPool2d smile_maxpool2d_create(const int64_t *kernel,
                                    const int64_t *stride,
                                    const int64_t *padding) {
    ST_TRY_BEGIN
        auto ks = param2(kernel,  2);
        auto st = stride  ? std::vector<int64_t>{stride[0],  stride[1]}  : ks;
        auto pd = param2(padding, 0);
        auto opts = torch::nn::MaxPool2dOptions(ks).stride(st).padding(pd);
        return new ST_MaxPool2d_{ torch::nn::MaxPool2d(opts) };
    ST_TRY_END return nullptr;
}
void      smile_maxpool2d_free   (ST_MaxPool2d p) { delete p; }
ST_Tensor smile_maxpool2d_forward(ST_MaxPool2d p, ST_Tensor i) {
    if (!p||!i) return nullptr; MAKE_TENSOR(p->mod->forward(i->t));
}
ST_Module smile_maxpool2d_as_module(ST_MaxPool2d p) {
    if (!p) return nullptr; BORROW_MODULE(p, mod);
}

// =============================================================================
// AvgPool2d
// =============================================================================

ST_AvgPool2d smile_avgpool2d_create(const int64_t *kernel,
                                    const int64_t *stride,
                                    const int64_t *padding) {
    ST_TRY_BEGIN
        auto ks = param2(kernel,  2);
        auto st = stride  ? std::vector<int64_t>{stride[0],  stride[1]}  : ks;
        auto pd = param2(padding, 0);
        auto opts = torch::nn::AvgPool2dOptions(ks).stride(st).padding(pd);
        return new ST_AvgPool2d_{ torch::nn::AvgPool2d(opts) };
    ST_TRY_END return nullptr;
}
void      smile_avgpool2d_free   (ST_AvgPool2d p) { delete p; }
ST_Tensor smile_avgpool2d_forward(ST_AvgPool2d p, ST_Tensor i) {
    if (!p||!i) return nullptr; MAKE_TENSOR(p->mod->forward(i->t));
}
ST_Module smile_avgpool2d_as_module(ST_AvgPool2d p) {
    if (!p) return nullptr; BORROW_MODULE(p, mod);
}

// =============================================================================
// AdaptiveAvgPool2d
// =============================================================================

ST_AdaptiveAvgPool2d smile_adaptive_avgpool2d_create(const int64_t *output_size) {
    ST_TRY_BEGIN
        using SIO = std::optional<int64_t>;
        SIO h = (output_size[0] < 0) ? SIO{} : SIO{output_size[0]};
        SIO w = (output_size[1] < 0) ? SIO{} : SIO{output_size[1]};
        torch::nn::AdaptiveAvgPool2dOptions opts({h, w});
        return new ST_AdaptiveAvgPool2d_{ torch::nn::AdaptiveAvgPool2d(opts) };
    ST_TRY_END return nullptr;
}
void      smile_adaptive_avgpool2d_free   (ST_AdaptiveAvgPool2d p) { delete p; }
ST_Tensor smile_adaptive_avgpool2d_forward(ST_AdaptiveAvgPool2d p, ST_Tensor i) {
    if (!p||!i) return nullptr; MAKE_TENSOR(p->mod->forward(i->t));
}
ST_Module smile_adaptive_avgpool2d_as_module(ST_AdaptiveAvgPool2d p) {
    if (!p) return nullptr; BORROW_MODULE(p, mod);
}

// =============================================================================
// GRU
// =============================================================================

ST_GRU smile_gru_create(int64_t input_size, int64_t hidden_size,
                        int64_t num_layers, int bias, int batch_first,
                        double dropout, int bidirectional) {
    if (input_size <= 0 || hidden_size <= 0 || num_layers <= 0) {
        set_error("smile_gru_create: input_size, hidden_size, and num_layers must be positive");
        return nullptr;
    }
    if (std::isnan(dropout) || dropout < 0.0 || dropout > 1.0) {
        set_error("smile_gru_create: dropout must be in [0.0, 1.0]");
        return nullptr;
    }
    ST_TRY_BEGIN
        auto opts = torch::nn::GRUOptions(input_size, hidden_size)
                        .num_layers(num_layers)
                        .bias(bias != 0)
                        .batch_first(batch_first != 0)
                        .dropout(dropout)
                        .bidirectional(bidirectional != 0);
        return new ST_GRU_{ torch::nn::GRU(opts) };
    ST_TRY_END
    return nullptr;
}

void smile_gru_free(ST_GRU g) { delete g; }

int smile_gru_forward(ST_GRU g, ST_Tensor input, ST_Tensor hx,
                      ST_Tensor *output_out, ST_Tensor *hn_out) {
    if (!g || !input || !output_out) {
        set_error("smile_gru_forward: null argument");
        return -1;
    }
    *output_out = nullptr;
    if (hn_out) *hn_out = nullptr;

    ST_TRY_BEGIN
        const auto &x_in = input->t;
        if (!x_in.defined()) {
            set_error("smile_gru_forward: input tensor is undefined");
            return -1;
        }
        const int64_t ndim = x_in.dim();
        if (ndim != 2 && ndim != 3) {
            set_error("GRU input must be 2D (unbatched) or 3D (batched), got "
                      + std::to_string(ndim) + "D");
            return -1;
        }

        const bool is_batched = (ndim == 3);
        const int64_t batch_dim = g->mod->options.batch_first() ? 0 : 1;

        at::Tensor x = is_batched ? x_in : x_in.unsqueeze(batch_dim);
        at::Tensor h0;
        if (hx && hx->t.defined()) {
            const int64_t expected_h_dim = is_batched ? 3 : 2;
            if (hx->t.dim() != expected_h_dim) {
                set_error("For " + std::string(is_batched ? "batched 3D" : "unbatched 2D")
                          + " input, h_0 must be " + std::to_string(expected_h_dim)
                          + "D, got " + std::to_string(hx->t.dim()) + "D");
                return -1;
            }
            h0 = is_batched ? hx->t : hx->t.unsqueeze(1);
        }

        auto [out, hn] = g->mod->forward(x, h0);
        if (!is_batched) {
            out = out.squeeze(batch_dim);
            hn = hn.squeeze(1);
        }

        auto *out_ptr = new ST_Tensor_{ std::move(out) };
        if (hn_out) {
            try {
                *hn_out = new ST_Tensor_{ std::move(hn) };
            } catch (...) {
                delete out_ptr;
                throw;
            }
        }
        *output_out = out_ptr;
        return 0;
    ST_TRY_END
    return -1;
}

void smile_gru_flatten_parameters(ST_GRU g) {
    if (!g) {
        set_error("smile_gru_flatten_parameters: null GRU handle");
        return;
    }
    ST_TRY_BEGIN
        g->mod->flatten_parameters();
    ST_TRY_END
}

ST_Module smile_gru_as_module(ST_GRU g) {
    if (!g) {
        set_error("smile_gru_as_module: null GRU handle");
        return nullptr;
    }
    BORROW_MODULE(g, mod);
}

// =============================================================================
// LSTM
// =============================================================================

ST_LSTM smile_lstm_create(int64_t input_size,
                          int64_t hidden_size,
                          int64_t num_layers,
                          int bias,
                          int batch_first,
                          double dropout,
                          int bidirectional,
                          int64_t proj_size) {
    if (input_size <= 0 || hidden_size <= 0 || num_layers <= 0) {
        set_error("smile_lstm_create: input_size, hidden_size, and num_layers must be positive");
        return nullptr;
    }
    if (std::isnan(dropout) || dropout < 0.0 || dropout > 1.0) {
        set_error("smile_lstm_create: dropout must be in [0.0, 1.0]");
        return nullptr;
    }
    if (proj_size < 0 || (proj_size > 0 && proj_size >= hidden_size)) {
        set_error("smile_lstm_create: proj_size must be 0 or strictly less than hidden_size");
        return nullptr;
    }
    ST_TRY_BEGIN
        auto opts = torch::nn::LSTMOptions(input_size, hidden_size)
                        .num_layers(num_layers)
                        .bias(bias != 0)
                        .batch_first(batch_first != 0)
                        .dropout(dropout)
                        .bidirectional(bidirectional != 0)
                        .proj_size(proj_size);
        return new ST_LSTM_{ torch::nn::LSTM(opts) };
    ST_TRY_END
    return nullptr;
}

void smile_lstm_free(ST_LSTM l) { delete l; }

int smile_lstm_forward(ST_LSTM l,
                       ST_Tensor input,
                       ST_Tensor h0,
                       ST_Tensor c0,
                       ST_Tensor *output_out,
                       ST_Tensor *hn_out,
                       ST_Tensor *cn_out) {
    if (!l || !input || !output_out) {
        set_error("smile_lstm_forward: null argument");
        return -1;
    }
    *output_out = nullptr;
    if (hn_out) *hn_out = nullptr;
    if (cn_out) *cn_out = nullptr;

    if ((h0 == nullptr) != (c0 == nullptr)) {
        set_error("smile_lstm_forward: h0 and c0 must both be provided or both be NULL");
        return -1;
    }

    ST_TRY_BEGIN
        const auto &x_in = input->t;
        if (!x_in.defined()) {
            set_error("smile_lstm_forward: input tensor is undefined");
            return -1;
        }
        const int64_t ndim = x_in.dim();
        if (ndim != 2 && ndim != 3) {
            set_error("LSTM input must be 2D (unbatched) or 3D (batched), got "
                      + std::to_string(ndim) + "D");
            return -1;
        }

        const bool is_batched = (ndim == 3);
        const int64_t batch_dim = l->mod->options.batch_first() ? 0 : 1;

        at::Tensor x = is_batched ? x_in : x_in.unsqueeze(batch_dim);
        std::optional<std::tuple<at::Tensor, at::Tensor>> hx_opt;
        if (h0 && c0) {
            if (!h0->t.defined() || !c0->t.defined()) {
                set_error("smile_lstm_forward: h0 and c0 tensors must be defined");
                return -1;
            }
            const int64_t expected_dim = is_batched ? 3 : 2;
            if (h0->t.dim() != expected_dim || c0->t.dim() != expected_dim) {
                set_error("For " + std::string(is_batched ? "batched 3D" : "unbatched 2D")
                          + " input, h_0 and c_0 must be " + std::to_string(expected_dim)
                          + "D, got " + std::to_string(h0->t.dim()) + "D and "
                          + std::to_string(c0->t.dim()) + "D");
                return -1;
            }
            at::Tensor h_in = is_batched ? h0->t : h0->t.unsqueeze(1);
            at::Tensor c_in = is_batched ? c0->t : c0->t.unsqueeze(1);
            hx_opt = std::make_tuple(std::move(h_in), std::move(c_in));
        }

        auto [out, hc] = l->mod->forward(x, hx_opt);
        auto &[hn, cn] = hc;
        if (!is_batched) {
            out = out.squeeze(batch_dim);
            hn = hn.squeeze(1);
            cn = cn.squeeze(1);
        }

        auto out_ptr = std::make_unique<ST_Tensor_>(ST_Tensor_{ std::move(out) });
        std::unique_ptr<ST_Tensor_> hn_ptr;
        std::unique_ptr<ST_Tensor_> cn_ptr;
        if (hn_out) hn_ptr = std::make_unique<ST_Tensor_>(ST_Tensor_{ std::move(hn) });
        if (cn_out) cn_ptr = std::make_unique<ST_Tensor_>(ST_Tensor_{ std::move(cn) });

        *output_out = out_ptr.release();
        if (hn_out) *hn_out = hn_ptr.release();
        if (cn_out) *cn_out = cn_ptr.release();
        return 0;
    ST_TRY_END
    return -1;
}

int smile_lstm_forward_packed(ST_LSTM l,
                              ST_PackedSequence input,
                              ST_Tensor h0,
                              ST_Tensor c0,
                              ST_PackedSequence *output_out,
                              ST_Tensor *hn_out,
                              ST_Tensor *cn_out) {
    if (!l || !input || !output_out) {
        set_error("smile_lstm_forward_packed: null argument");
        return -1;
    }
    *output_out = nullptr;
    if (hn_out) *hn_out = nullptr;
    if (cn_out) *cn_out = nullptr;

    if ((h0 == nullptr) != (c0 == nullptr)) {
        set_error("smile_lstm_forward_packed: h0 and c0 must both be provided or both be NULL");
        return -1;
    }

    ST_TRY_BEGIN
        std::optional<std::tuple<at::Tensor, at::Tensor>> hx_opt;
        if (h0 && c0) {
            if (!h0->t.defined() || !c0->t.defined()) {
                set_error("smile_lstm_forward_packed: h0 and c0 tensors must be defined");
                return -1;
            }
            if (h0->t.dim() != 3 || c0->t.dim() != 3) {
                set_error("For PackedSequence input, h_0 and c_0 must be 3D, got "
                          + std::to_string(h0->t.dim()) + "D and "
                          + std::to_string(c0->t.dim()) + "D");
                return -1;
            }
            hx_opt = std::make_tuple(h0->t, c0->t);
        }

        auto [out_ps, hc] = l->mod->forward_with_packed_input(input->ps, hx_opt);
        auto &[hn, cn] = hc;

        auto out_ptr = std::make_unique<ST_PackedSequence_>(ST_PackedSequence_{ std::move(out_ps) });
        std::unique_ptr<ST_Tensor_> hn_ptr;
        std::unique_ptr<ST_Tensor_> cn_ptr;
        if (hn_out) hn_ptr = std::make_unique<ST_Tensor_>(ST_Tensor_{ std::move(hn) });
        if (cn_out) cn_ptr = std::make_unique<ST_Tensor_>(ST_Tensor_{ std::move(cn) });

        *output_out = out_ptr.release();
        if (hn_out) *hn_out = hn_ptr.release();
        if (cn_out) *cn_out = cn_ptr.release();
        return 0;
    ST_TRY_END
    return -1;
}

void smile_lstm_flatten_parameters(ST_LSTM l) {
    if (!l) {
        set_error("smile_lstm_flatten_parameters: null LSTM handle");
        return;
    }
    ST_TRY_BEGIN
        l->mod->flatten_parameters();
    ST_TRY_END
}

ST_Module smile_lstm_as_module(ST_LSTM l) {
    if (!l) {
        set_error("smile_lstm_as_module: null LSTM handle");
        return nullptr;
    }
    BORROW_MODULE(l, mod);
}

// =============================================================================
// PackedSequence & RNN utilities
// =============================================================================

void smile_packed_sequence_free(ST_PackedSequence ps) { delete ps; }

ST_Tensor smile_packed_sequence_data(ST_PackedSequence ps) {
    if (!ps) {
        set_error("smile_packed_sequence_data: null PackedSequence");
        return nullptr;
    }
    ST_TRY_BEGIN
        return new ST_Tensor_{ ps->ps.data() };
    ST_TRY_END
    return nullptr;
}

ST_Tensor smile_packed_sequence_batch_sizes(ST_PackedSequence ps) {
    if (!ps) {
        set_error("smile_packed_sequence_batch_sizes: null PackedSequence");
        return nullptr;
    }
    ST_TRY_BEGIN
        return new ST_Tensor_{ ps->ps.batch_sizes() };
    ST_TRY_END
    return nullptr;
}

ST_Tensor smile_packed_sequence_sorted_indices(ST_PackedSequence ps) {
    if (!ps) {
        set_error("smile_packed_sequence_sorted_indices: null PackedSequence");
        return nullptr;
    }
    ST_TRY_BEGIN
        const auto &idx = ps->ps.sorted_indices();
        if (!idx.defined()) return nullptr;
        return new ST_Tensor_{ idx };
    ST_TRY_END
    return nullptr;
}

ST_Tensor smile_packed_sequence_unsorted_indices(ST_PackedSequence ps) {
    if (!ps) {
        set_error("smile_packed_sequence_unsorted_indices: null PackedSequence");
        return nullptr;
    }
    ST_TRY_BEGIN
        const auto &idx = ps->ps.unsorted_indices();
        if (!idx.defined()) return nullptr;
        return new ST_Tensor_{ idx };
    ST_TRY_END
    return nullptr;
}

ST_PackedSequence smile_packed_sequence_to(ST_PackedSequence ps,
                                           ST_Device device,
                                           ST_DType dtype) {
    if (!ps) {
        set_error("smile_packed_sequence_to: null PackedSequence");
        return nullptr;
    }
    ST_TRY_BEGIN
        at::TensorOptions opts;
        if (device) {
            opts = opts.device(device->d);
        }
        c10::ScalarType st = to_scalar_type(dtype);
        if (st != c10::ScalarType::Undefined) {
            opts = opts.dtype(st);
        }
        return new ST_PackedSequence_{ ps->ps.to(opts) };
    ST_TRY_END
    return nullptr;
}

ST_PackedSequence smile_rnn_pack_padded_sequence(ST_Tensor input,
                                                 ST_Tensor lengths,
                                                 int batch_first,
                                                 int enforce_sorted) {
    if (!input || !lengths) {
        set_error("smile_rnn_pack_padded_sequence: null input or lengths");
        return nullptr;
    }
    ST_TRY_BEGIN
        at::Tensor cpu_lengths = lengths->t.to(torch::kCPU, torch::kInt64);
        auto packed = torch::nn::utils::rnn::pack_padded_sequence(
            input->t,
            std::move(cpu_lengths),
            batch_first != 0,
            enforce_sorted != 0);
        return new ST_PackedSequence_{ std::move(packed) };
    ST_TRY_END
    return nullptr;
}

int smile_rnn_pad_packed_sequence(ST_PackedSequence sequence,
                                  int batch_first,
                                  double padding_value,
                                  int64_t total_length,
                                  ST_Tensor *output_out,
                                  ST_Tensor *lengths_out) {
    if (!sequence || !output_out || !lengths_out) {
        set_error("smile_rnn_pad_packed_sequence: null argument");
        return -1;
    }
    *output_out = nullptr;
    *lengths_out = nullptr;
    ST_TRY_BEGIN
        std::optional<int64_t> total_len =
            (total_length > 0) ? std::optional<int64_t>(total_length) : std::nullopt;
        auto [padded, lengths] = torch::nn::utils::rnn::pad_packed_sequence(
            sequence->ps,
            batch_first != 0,
            padding_value,
            total_len);
        auto *out_ptr = new ST_Tensor_{ std::move(padded) };
        try {
            *lengths_out = new ST_Tensor_{ std::move(lengths) };
        } catch (...) {
            delete out_ptr;
            throw;
        }
        *output_out = out_ptr;
        return 0;
    ST_TRY_END
    return -1;
}

ST_PackedSequence smile_rnn_pack_sequence(ST_TensorVec sequences,
                                          int enforce_sorted) {
    if (!sequences || sequences->vec.empty()) {
        set_error("smile_rnn_pack_sequence: null or empty sequences");
        return nullptr;
    }
    ST_TRY_BEGIN
        auto packed = torch::nn::utils::rnn::pack_sequence(
            sequences->vec, enforce_sorted != 0);
        return new ST_PackedSequence_{ std::move(packed) };
    ST_TRY_END
    return nullptr;
}

ST_Tensor smile_rnn_pad_sequence(ST_TensorVec sequences,
                                 int batch_first,
                                 double padding_value,
                                 const char *padding_side) {
    if (!sequences || sequences->vec.empty()) {
        set_error("smile_rnn_pad_sequence: null or empty sequences");
        return nullptr;
    }
    ST_TRY_BEGIN
        std::string_view side = padding_side ? std::string_view(padding_side)
                                             : std::string_view("right");
        return new ST_Tensor_{
            torch::nn::utils::rnn::pad_sequence(
                sequences->vec, batch_first != 0, padding_value, side)
        };
    ST_TRY_END
    return nullptr;
}

int smile_gru_forward_packed(ST_GRU g,
                             ST_PackedSequence input,
                             ST_Tensor hx,
                             ST_PackedSequence *output_out,
                             ST_Tensor *hn_out) {
    if (!g || !input || !output_out) {
        set_error("smile_gru_forward_packed: null argument");
        return -1;
    }
    *output_out = nullptr;
    if (hn_out) *hn_out = nullptr;
    ST_TRY_BEGIN
        at::Tensor h0;
        if (hx && hx->t.defined()) {
            if (hx->t.dim() != 3) {
                set_error("For PackedSequence input, h_0 must be 3D, got "
                          + std::to_string(hx->t.dim()) + "D");
                return -1;
            }
            h0 = hx->t;
        }
        auto [out_ps, hn] = g->mod->forward_with_packed_input(input->ps, h0);
        auto *out_ptr = new ST_PackedSequence_{ std::move(out_ps) };
        if (hn_out) {
            try {
                *hn_out = new ST_Tensor_{ std::move(hn) };
            } catch (...) {
                delete out_ptr;
                throw;
            }
        }
        *output_out = out_ptr;
        return 0;
    ST_TRY_END
    return -1;
}

// =============================================================================
// SGD
// =============================================================================

ST_Optimizer smile_sgd_create(ST_TensorVec params,
                               double lr, double momentum,
                               double weight_decay, double dampening,
                               int nesterov) {
    ST_TRY_BEGIN
        auto opts = torch::optim::SGDOptions(lr)
                        .momentum(momentum).weight_decay(weight_decay)
                        .dampening(dampening).nesterov(static_cast<bool>(nesterov));
        auto *p = new ST_Optimizer_{};
        p->opt = std::make_unique<torch::optim::SGD>(extract_params(params), opts);
        return p;
    ST_TRY_END return nullptr;
}

// =============================================================================
// Adam
// =============================================================================

ST_Optimizer smile_adam_create(ST_TensorVec params,
                                double lr, double b1, double b2,
                                double eps, double wd, int amsgrad) {
    ST_TRY_BEGIN
        auto opts = torch::optim::AdamOptions(lr)
                        .betas({b1, b2}).eps(eps).weight_decay(wd)
                        .amsgrad(static_cast<bool>(amsgrad));
        auto *p = new ST_Optimizer_{};
        p->opt = std::make_unique<torch::optim::Adam>(extract_params(params), opts);
        return p;
    ST_TRY_END return nullptr;
}

// =============================================================================
// AdamW
// =============================================================================

ST_Optimizer smile_adamw_create(ST_TensorVec params,
                                 double lr, double b1, double b2,
                                 double eps, double wd, int amsgrad) {
    ST_TRY_BEGIN
        auto opts = torch::optim::AdamWOptions(lr)
                        .betas({b1, b2}).eps(eps).weight_decay(wd)
                        .amsgrad(static_cast<bool>(amsgrad));
        auto *p = new ST_Optimizer_{};
        p->opt = std::make_unique<torch::optim::AdamW>(extract_params(params), opts);
        return p;
    ST_TRY_END return nullptr;
}

// =============================================================================
// RMSprop
// =============================================================================

ST_Optimizer smile_rmsprop_create(ST_TensorVec params,
                                   double lr, double alpha, double eps,
                                   double wd, double momentum, int centered) {
    ST_TRY_BEGIN
        auto opts = torch::optim::RMSpropOptions(lr)
                        .alpha(alpha).eps(eps).weight_decay(wd)
                        .momentum(momentum).centered(static_cast<bool>(centered));
        auto *p = new ST_Optimizer_{};
        p->opt = std::make_unique<torch::optim::RMSprop>(extract_params(params), opts);
        return p;
    ST_TRY_END return nullptr;
}

// =============================================================================
// Optimizer common
// =============================================================================

void smile_optimizer_free     (ST_Optimizer opt) { delete opt; }
void smile_optimizer_zero_grad(ST_Optimizer opt) {
    if (opt) { ST_TRY_BEGIN opt->opt->zero_grad(); ST_TRY_END }
}
void smile_optimizer_step(ST_Optimizer opt) {
    if (opt) { ST_TRY_BEGIN opt->opt->step(); ST_TRY_END }
}
void smile_optimizer_set_lr(ST_Optimizer opt, double lr) {
    if (!opt) return;
    ST_TRY_BEGIN
        for (auto &group : opt->opt->param_groups()) {
            static_cast<torch::optim::OptimizerOptions &>(group.options()).set_lr(lr);
        }
    ST_TRY_END
}

// =============================================================================
// Version / build info
// =============================================================================

int smile_torch_version(char *buf, int buf_len) {
    if (!buf || buf_len <= 0) return -1;
    std::snprintf(buf, buf_len, "%s", TORCH_VERSION);
    return 0;
}

void smile_set_default_dtype(ST_DType dtype) {
    ST_TRY_BEGIN
        torch::set_default_dtype(c10::scalarTypeToTypeMeta(to_scalar_type(dtype)));
    ST_TRY_END
}

void smile_manual_seed(int64_t seed) {
    ST_TRY_BEGIN torch::manual_seed(static_cast<uint64_t>(seed)); ST_TRY_END
}

} // extern "C"

struct ST_Generator_ { at::Generator g; };

// The default generator of a device, initializing the backend if needed.
static at::Generator default_generator(int device_type, int index) {
    const auto type = static_cast<c10::DeviceType>(device_type);
    at::globalContext().lazyInitDevice(type);
#ifdef USE_CUDA
    if (type == c10::DeviceType::CUDA && index < 0) index = at::cuda::current_device();
#endif
    if (type == c10::DeviceType::CPU) return at::globalContext().defaultGenerator(c10::Device(type));
    return at::globalContext().defaultGenerator(
        c10::Device(type, static_cast<c10::DeviceIndex>(index < 0 ? 0 : index)));
}

extern "C" {

ST_Generator smile_generator_create(int device_type, int index, int64_t seed) {
    ST_TRY_BEGIN
        const at::Generator def = default_generator(device_type, index);
        at::Generator g;
        {
            std::lock_guard<std::mutex> lock(const_cast<at::Generator &>(def).mutex());
            g = def.clone();
        }
        g.set_current_seed(static_cast<uint64_t>(seed));
        return new ST_Generator_{ g };
    ST_TRY_END
    return nullptr;
}

ST_Generator smile_generator_default(int device_type, int index) {
    ST_TRY_BEGIN
        return new ST_Generator_{ default_generator(device_type, index) };
    ST_TRY_END
    return nullptr;
}

void smile_generator_free(ST_Generator g) { delete g; }

int smile_generator_manual_seed(ST_Generator g, int64_t seed) {
    if (!g) { set_error("smile_generator_manual_seed: null generator"); return -1; }
    ST_TRY_BEGIN
        std::lock_guard<std::mutex> lock(g->g.mutex());
        g->g.set_current_seed(static_cast<uint64_t>(seed));
        return 0;
    ST_TRY_END
    return -1;
}

int64_t smile_generator_initial_seed(ST_Generator g) {
    if (!g) { set_error("smile_generator_initial_seed: null generator"); return 0; }
    ST_TRY_BEGIN
        std::lock_guard<std::mutex> lock(g->g.mutex());
        return static_cast<int64_t>(g->g.current_seed());
    ST_TRY_END
    return 0;
}

ST_Tensor smile_generator_get_state(ST_Generator g) {
    if (!g) { set_error("smile_generator_get_state: null generator"); return nullptr; }
    ST_TRY_BEGIN
        std::lock_guard<std::mutex> lock(g->g.mutex());
        return new ST_Tensor_{ g->g.get_state() };
    ST_TRY_END
    return nullptr;
}

int smile_generator_set_state(ST_Generator g, const uint8_t *state, int64_t n) {
    if (!g || !state || n <= 0) { set_error("smile_generator_set_state: invalid arguments"); return -1; }
    ST_TRY_BEGIN
        auto t = at::empty({n}, at::TensorOptions().dtype(at::kByte));
        std::memcpy(t.mutable_data_ptr<uint8_t>(), state, static_cast<size_t>(n));
        std::lock_guard<std::mutex> lock(g->g.mutex());
        g->g.set_state(t);
        return 0;
    ST_TRY_END
    return -1;
}

void smile_set_deterministic(int on, int warn_only) {
    ST_TRY_BEGIN
        at::globalContext().setDeterministicAlgorithms(on != 0, warn_only != 0);
        at::globalContext().setDeterministicCuDNN(on != 0);
    ST_TRY_END
}

int smile_is_deterministic(void) {
    return at::globalContext().deterministicAlgorithms() ? 1 : 0;
}

// =============================================================================
// Tensor parallelism collectives (NCCL primary, peer-copy fallback)
// =============================================================================

#ifdef USE_NCCL
struct ST_NcclComm_ {
    int nRanks = 0;              // local ranks (== comms length)
    int worldSize = 0;           // ranks of the whole communicator (>= nRanks; > nRanks when it spans processes)
    ncclComm_t *comms = nullptr; // length nRanks
};
#endif

ST_NcclComm smile_nccl_comm_create(int n, const int *device_indices) {
#ifndef USE_NCCL
    (void)n; (void)device_indices;
    set_error("smile_torch was built without NCCL (USE_NCCL not enabled)");
    return nullptr;
#else
    if (n < 1 || !device_indices) {
        set_error("smile_nccl_comm_create: invalid args");
        return nullptr;
    }
    ST_TRY_BEGIN
        auto *c = new ST_NcclComm_();
        c->nRanks = n;
        c->worldSize = n;
        c->comms = new ncclComm_t[static_cast<size_t>(n)];
        ncclResult_t rc = ncclCommInitAll(c->comms, n, device_indices);
        if (rc != ncclSuccess) {
            delete[] c->comms;
            delete c;
            set_error(std::string("ncclCommInitAll: ") + ncclGetErrorString(rc));
            return nullptr;
        }
        return c;
    ST_TRY_END
    return nullptr;
#endif
}

int smile_nccl_unique_id(unsigned char *out) {
#ifndef USE_NCCL
    (void)out;
    set_error("smile_torch was built without NCCL (USE_NCCL not enabled)");
    return -1;
#else
    if (!out) {
        set_error("smile_nccl_unique_id: null output");
        return -1;
    }
    ncclUniqueId id;
    ncclResult_t rc = ncclGetUniqueId(&id);
    if (rc != ncclSuccess) {
        set_error(std::string("ncclGetUniqueId: ") + ncclGetErrorString(rc));
        return -1;
    }
    static_assert(sizeof(id.internal) == 128, "ncclUniqueId layout changed");
    memcpy(out, id.internal, sizeof(id.internal));
    return 0;
#endif
}

ST_NcclComm smile_nccl_comm_create_ranks(int n_local, const int *device_indices, int world_size, int rank_offset,
                                         const unsigned char *unique_id) {
#ifndef USE_NCCL
    (void)n_local; (void)device_indices; (void)world_size; (void)rank_offset; (void)unique_id;
    set_error("smile_torch was built without NCCL (USE_NCCL not enabled)");
    return nullptr;
#else
    if (n_local < 1 || !device_indices || !unique_id || world_size < n_local || rank_offset < 0
            || rank_offset + n_local > world_size) {
        set_error("smile_nccl_comm_create_ranks: invalid args");
        return nullptr;
    }
    ST_TRY_BEGIN
        ncclUniqueId id;
        memcpy(id.internal, unique_id, sizeof(id.internal));
        auto *c = new ST_NcclComm_();
        c->nRanks = n_local;
        c->worldSize = world_size;
        c->comms = new ncclComm_t[static_cast<size_t>(n_local)]();
        // All local ranks join in one group; the call returns when every rank of the world (in every process)
        // has joined, so each process must call it concurrently.
        ncclResult_t rc = ncclGroupStart();
        for (int i = 0; i < n_local && rc == ncclSuccess; i++) {
            if (cudaSetDevice(device_indices[i]) != cudaSuccess) {
                rc = ncclInvalidUsage;
                break;
            }
            rc = ncclCommInitRank(&c->comms[i], world_size, id, rank_offset + i);
        }
        ncclResult_t end = ncclGroupEnd();
        if (rc == ncclSuccess) {
            rc = end;
        }
        if (rc != ncclSuccess) {
            delete[] c->comms;
            delete c;
            set_error(std::string("ncclCommInitRank: ") + ncclGetErrorString(rc));
            return nullptr;
        }
        return c;
    ST_TRY_END
    return nullptr;
#endif
}

void smile_nccl_comm_free(ST_NcclComm comm) {
#ifdef USE_NCCL
    if (!comm) return;
    for (int i = 0; i < comm->nRanks; i++) {
        if (comm->comms[i]) {
            ncclCommDestroy(comm->comms[i]);
        }
    }
    delete[] comm->comms;
    delete comm;
#else
    (void)comm;
#endif
}

int smile_nccl_comm_abort(ST_NcclComm comm) {
#ifndef USE_NCCL
    (void)comm;
    set_error("smile_torch was built without NCCL");
    return -1;
#else
    if (!comm) {
        set_error("smile_nccl_comm_abort: null communicator");
        return -1;
    }
    // One thread per rank, so that no abort waits for another. The threads are detached: with NCCL 2.32 the abort of a
    // rank that never joined the collective the others wait in can fail to return, after those of the waiting ranks
    // have returned and released their kernels. Such a thread is left behind.
    auto pending = std::make_shared<std::atomic<int>>(0);
    for (int i = 0; i < comm->nRanks; i++) {
        ncclComm_t c = comm->comms[i];
        comm->comms[i] = nullptr;
        if (c) {
            pending->fetch_add(1);
            std::thread([c, pending]() {
                ncclCommAbort(c);
                pending->fetch_sub(1);
            }).detach();
        }
    }
    const auto deadline = std::chrono::steady_clock::now() + std::chrono::seconds(10);
    while (pending->load() > 0 && std::chrono::steady_clock::now() < deadline) {
        std::this_thread::sleep_for(std::chrono::milliseconds(10));
    }
    return 0;
#endif
}

#ifdef USE_NCCL
static ncclDataType_t to_nccl_dtype(c10::ScalarType dt) {
    switch (dt) {
        case c10::ScalarType::Float: return ncclFloat32;
        case c10::ScalarType::Half: return ncclFloat16;
        case c10::ScalarType::BFloat16: return ncclBfloat16;
        case c10::ScalarType::Double: return ncclFloat64;
        case c10::ScalarType::Int: return ncclInt32;
        case c10::ScalarType::Long: return ncclInt64;
        default: return ncclFloat32;
    }
}
#endif

int smile_nccl_all_reduce_sum(ST_NcclComm comm, int rank, ST_Tensor local) {
#ifndef USE_NCCL
    (void)comm; (void)rank; (void)local;
    set_error("smile_torch was built without NCCL");
    return -1;
#else
    if (!comm || !local || !local->t.defined()) {
        set_error("smile_nccl_all_reduce_sum: null args");
        return -1;
    }
    if (rank < 0 || rank >= comm->nRanks) {
        set_error("smile_nccl_all_reduce_sum: rank out of range");
        return -1;
    }
    if (!comm->comms[rank]) {
        set_error("smile_nccl_all_reduce_sum: the communicator was aborted");
        return -1;
    }
    ST_TRY_BEGIN
        auto t = local->t;
        if (!t.is_cuda()) {
            set_error("smile_nccl_all_reduce_sum: tensor must be CUDA");
            return -1;
        }
        if (!t.is_contiguous()) {
            set_error("smile_nccl_all_reduce_sum: tensor must be contiguous");
            return -1;
        }
        c10::cuda::CUDAGuard guard(t.device());
        cudaStream_t stream = at::cuda::getCurrentCUDAStream(t.device().index()).stream();
        ncclDataType_t dt = to_nccl_dtype(t.scalar_type());
        size_t count = static_cast<size_t>(t.numel());
        ncclResult_t rc = ncclAllReduce(
                t.data_ptr(), t.data_ptr(), count, dt, ncclSum,
                comm->comms[rank], stream);
        if (rc != ncclSuccess) {
            set_error(std::string("ncclAllReduce: ") + ncclGetErrorString(rc));
            return -1;
        }
        return 0;
    ST_TRY_END
    return -1;
#endif
}

int smile_nccl_broadcast(ST_NcclComm comm, int rank, int root, ST_Tensor local) {
#ifndef USE_NCCL
    (void)comm; (void)rank; (void)root; (void)local;
    set_error("smile_torch was built without NCCL");
    return -1;
#else
    if (!comm || !local || !local->t.defined()) {
        set_error("smile_nccl_broadcast: null args");
        return -1;
    }
    if (rank < 0 || rank >= comm->nRanks || root < 0 || root >= comm->worldSize) {
        set_error("smile_nccl_broadcast: rank/root out of range");
        return -1;
    }
    if (!comm->comms[rank]) {
        set_error("smile_nccl_broadcast: the communicator was aborted");
        return -1;
    }
    ST_TRY_BEGIN
        auto t = local->t;
        if (!t.is_cuda() || !t.is_contiguous()) {
            set_error("smile_nccl_broadcast: tensor must be contiguous CUDA");
            return -1;
        }
        c10::cuda::CUDAGuard guard(t.device());
        cudaStream_t stream = at::cuda::getCurrentCUDAStream(t.device().index()).stream();
        ncclDataType_t dt = to_nccl_dtype(t.scalar_type());
        size_t count = static_cast<size_t>(t.numel());
        ncclResult_t rc = ncclBroadcast(
                t.data_ptr(), t.data_ptr(), count, dt, root,
                comm->comms[rank], stream);
        if (rc != ncclSuccess) {
            set_error(std::string("ncclBroadcast: ") + ncclGetErrorString(rc));
            return -1;
        }
        return 0;
    ST_TRY_END
    return -1;
#endif
}

int smile_tp_all_reduce_sum(ST_Tensor *tensors, int n) {
    if (n <= 1) return 0;
    if (!tensors) {
        set_error("smile_tp_all_reduce_sum: null tensors");
        return -1;
    }
    ST_TRY_BEGIN
        for (int i = 0; i < n; i++) {
            if (!tensors[i] || !tensors[i]->t.defined()) {
                set_error("smile_tp_all_reduce_sum: null/undefined tensor");
                return -1;
            }
        }
        auto ref = tensors[0]->t;
        for (int i = 1; i < n; i++) {
            if (tensors[i]->t.sizes() != ref.sizes() || tensors[i]->t.dtype() != ref.dtype()) {
                set_error("smile_tp_all_reduce_sum: shape/dtype mismatch");
                return -1;
            }
        }
        // Peer-copy fallback (used when NCCL path is not taken from Java).
        auto& acc = tensors[0]->t;
        for (int i = 1; i < n; i++) {
            acc.add_(tensors[i]->t.to(acc.device(), /*non_blocking=*/true));
        }
        for (int i = 1; i < n; i++) {
            tensors[i]->t.copy_(acc.to(tensors[i]->t.device(), /*non_blocking=*/true));
        }
#ifdef USE_CUDA
        if (acc.is_cuda()) {
            c10::cuda::CUDAGuard guard(acc.device());
            AT_CUDA_CHECK(cudaStreamSynchronize(
                    at::cuda::getCurrentCUDAStream(acc.device().index()).stream()));
        }
#endif
        return 0;
    ST_TRY_END
    return -1;
}

int smile_tp_broadcast(ST_Tensor *tensors, int n, int root) {
    if (n <= 1) return 0;
    if (!tensors) {
        set_error("smile_tp_broadcast: null tensors");
        return -1;
    }
    if (root < 0 || root >= n) {
        set_error("smile_tp_broadcast: root out of range");
        return -1;
    }
    ST_TRY_BEGIN
        if (!tensors[root] || !tensors[root]->t.defined()) {
            set_error("smile_tp_broadcast: null/undefined root tensor");
            return -1;
        }
        auto src = tensors[root]->t;
        for (int i = 0; i < n; i++) {
            if (i == root) continue;
            if (!tensors[i] || !tensors[i]->t.defined()) {
                set_error("smile_tp_broadcast: null/undefined tensor");
                return -1;
            }
            tensors[i]->t.copy_(src.to(tensors[i]->t.device(), /*non_blocking=*/true));
        }
#ifdef USE_CUDA
        if (src.is_cuda()) {
            c10::cuda::CUDAGuard guard(src.device());
            AT_CUDA_CHECK(cudaStreamSynchronize(
                    at::cuda::getCurrentCUDAStream(src.device().index()).stream()));
        }
#endif
        return 0;
    ST_TRY_END
    return -1;
}

// =============================================================================
// Gated DeltaNet fused recurrent rule
// =============================================================================

#ifdef USE_CUDA
namespace {
std::atomic<bool> g_gated_delta_libtorch_warned{false};

void warn_gated_delta_libtorch_once(const char *reason) {
    if (!g_gated_delta_libtorch_warned.exchange(true)) {
        fprintf(stderr,
                "WARN smile: GatedDeltaNet recurrent falling back from fused CUDA to "
                "libtorch GPU (%s); subsequent fallbacks suppressed\n",
                reason ? reason : "unknown");
        fflush(stderr);
    }
}
} // namespace
#endif

static torch::Tensor l2norm_last(const torch::Tensor &x) {
    auto s = x.mul(x).sum(-1, /*keepdim=*/true).add(1e-6).rsqrt();
    return x.mul(s);
}

static torch::Tensor gated_delta_recurrent_libtorch(
        torch::Tensor q, torch::Tensor k, torch::Tensor v,
        torch::Tensor g, torch::Tensor beta, torch::Tensor state,
        float scale) {
    // q/k/v/g/beta/state/out all float contiguous; layouts [B,H,S,*] / [B,H,K,V]
    q = q.mul(scale);
    auto B = q.size(0), H = q.size(1), S = q.size(2), V = v.size(3);
    auto out = torch::zeros({B, H, S, V}, q.options());
    for (int64_t t = 0; t < S; ++t) {
        auto q_t = q.select(2, t); // [B,H,K]
        auto k_t = k.select(2, t);
        auto v_t = v.select(2, t);
        auto g_t = g.select(2, t).exp().view({B, H, 1, 1});
        auto beta_t = beta.select(2, t).unsqueeze(-1); // [B,H,1]
        state.mul_(g_t);
        auto kv = at::matmul(k_t.unsqueeze(-2), state).squeeze(-2); // [B,H,V]
        auto delta = v_t.sub(kv).mul(beta_t);
        state.add_(k_t.unsqueeze(-1).mul(delta.unsqueeze(-2)));
        auto y = at::matmul(q_t.unsqueeze(-2), state).squeeze(-2);
        out.select(2, t).copy_(y);
    }
    return out;
}

static ST_Tensor recurrent_gated_delta_impl(
        ST_Tensor query, ST_Tensor key, ST_Tensor value,
        ST_Tensor g, ST_Tensor beta, ST_Tensor state,
        int qk_l2norm, ST_Tensor *ckpts, int n_ckpt) {
    if (!query || !key || !value || !g || !beta || !state) {
        set_error("smile_recurrent_gated_delta_rule: null tensor");
        return nullptr;
    }
    ST_TRY_BEGIN
        auto q0 = query->t;
        auto k0 = key->t;
        auto v0 = value->t;
        auto g0 = g->t;
        auto beta0 = beta->t;
        auto st = state->t;
        if (q0.dim() != 4 || k0.dim() != 4 || v0.dim() != 4
                || g0.dim() != 3 || beta0.dim() != 3 || st.dim() != 4) {
            set_error("smile_recurrent_gated_delta_rule: unexpected ranks");
            return nullptr;
        }
        if (st.scalar_type() != c10::ScalarType::Float) {
            set_error("smile_recurrent_gated_delta_rule: state must be float32");
            return nullptr;
        }

        const auto B = q0.size(0);
        const auto S = q0.size(1);
        const auto H = q0.size(2);
        const auto Kdim = q0.size(3);
        const auto Vdim = v0.size(3);
        const float scale = 1.0f / std::sqrt(static_cast<float>(Kdim));

        // Layout for kernel: [B,H,S,*]. For S==1, [B,1,H,D] → [B,H,1,D] is a
        // free reshape (same contiguous order), avoiding a transpose kernel.
        torch::Tensor q, k, v, gf, bf;
        if (S == 1) {
            q = q0.to(c10::ScalarType::Float).reshape({B, H, (int64_t)1, Kdim}).contiguous();
            k = k0.to(c10::ScalarType::Float).reshape({B, H, (int64_t)1, Kdim}).contiguous();
            v = v0.to(c10::ScalarType::Float).reshape({B, H, (int64_t)1, Vdim}).contiguous();
            gf = g0.to(c10::ScalarType::Float).reshape({B, H, (int64_t)1}).contiguous();
            bf = beta0.to(c10::ScalarType::Float).reshape({B, H, (int64_t)1}).contiguous();
        } else {
            q = q0.transpose(1, 2).contiguous().to(c10::ScalarType::Float);
            k = k0.transpose(1, 2).contiguous().to(c10::ScalarType::Float);
            v = v0.transpose(1, 2).contiguous().to(c10::ScalarType::Float);
            gf = g0.transpose(1, 2).contiguous().to(c10::ScalarType::Float);
            bf = beta0.transpose(1, 2).contiguous().to(c10::ScalarType::Float);
        }

        auto out_f = torch::empty({B, H, S, Vdim}, q.options());

#ifdef USE_CUDA
        if (q.is_cuda()) {
            c10::cuda::CUDAGuard guard(q.device());
            cudaStream_t stream = at::cuda::getCurrentCUDAStream(q.device().index()).stream();
            // Fused kernel keeps full [K,V] state + L2 scratch in shared mem.
            const int threads = 128;
            const size_t smem = static_cast<size_t>(
                    (Kdim * Vdim + Kdim + Kdim + Vdim + Vdim + Vdim + Vdim + 2 * threads)
                    * sizeof(float));
            int dev = q.device().index();
            int smem_limit = 0;
            cudaDeviceGetAttribute(&smem_limit, cudaDevAttrMaxSharedMemoryPerBlockOptin, dev);
            if (smem_limit <= 0) {
                cudaDeviceGetAttribute(&smem_limit, cudaDevAttrMaxSharedMemoryPerBlock, dev);
            }
            bool fused_ok = false;
            GatedDeltaCkpt ck{};
            if (ckpts != nullptr && n_ckpt > 0) {
                if (n_ckpt > kGatedDeltaMaxCkpt || n_ckpt > S) {
                    set_error("smile_recurrent_gated_delta_rule_ckpt: bad checkpoint count");
                    return nullptr;
                }
                ck.n = n_ckpt;
                for (int i = 0; i < n_ckpt; ++i) {
                    if (!ckpts[i] || ckpts[i]->t.scalar_type() != c10::ScalarType::Float
                            || !ckpts[i]->t.is_contiguous() || ckpts[i]->t.device() != q.device()
                            || ckpts[i]->t.numel() < st.numel()) {
                        set_error("smile_recurrent_gated_delta_rule_ckpt: invalid checkpoint tensor");
                        return nullptr;
                    }
                    ck.ptr[i] = ckpts[i]->t.data_ptr<float>();
                }
            }
            if (smem <= static_cast<size_t>(smem_limit)) {
                // Kernel applies exp(g), Q scale, and optional Q/K L2-norm.
                int rc = smile_gated_delta_recurrent_cuda(
                        q.data_ptr<float>(),
                        k.data_ptr<float>(),
                        v.data_ptr<float>(),
                        gf.data_ptr<float>(),
                        bf.data_ptr<float>(),
                        st.data_ptr<float>(),
                        out_f.data_ptr<float>(),
                        B, H, S, Kdim, Vdim,
                        scale,
                        qk_l2norm,
                        stream,
                        ck.n > 0 ? &ck : nullptr);
                fused_ok = (rc == 0);
            }
            if (!fused_ok) {
                char reason[256];
                if (smem > static_cast<size_t>(smem_limit)) {
                    snprintf(reason, sizeof(reason),
                             "fused kernel shared mem %zu bytes exceeds device limit %d",
                             smem, smem_limit);
                } else {
                    const char *err = smile_gated_delta_last_error();
                    snprintf(reason, sizeof(reason), "%s",
                             (err && err[0]) ? err : "fused kernel launch failed");
                }
                if (ck.n > 0) {
                    // Checkpoints are only produced by the fused kernel; the caller
                    // falls back to its per-position loop.
                    set_error(reason);
                    return nullptr;
                }
                warn_gated_delta_libtorch_once(reason);
                if (qk_l2norm) {
                    q = l2norm_last(q);
                    k = l2norm_last(k);
                }
                out_f = gated_delta_recurrent_libtorch(q, k, v, gf, bf, st, scale);
            }
        } else
#endif
        {
            if (ckpts != nullptr && n_ckpt > 0) {
                set_error("smile_recurrent_gated_delta_rule_ckpt: CUDA only");
                return nullptr;
            }
            if (qk_l2norm) {
                q = l2norm_last(q);
                k = l2norm_last(k);
            }
            out_f = gated_delta_recurrent_libtorch(q, k, v, gf, bf, st, scale);
        }

        // S==1: [B,H,1,V] → [B,1,H,V] via reshape (same order); else transpose.
        torch::Tensor out;
        if (S == 1) {
            out = out_f.reshape({B, (int64_t)1, H, Vdim}).to(q0.scalar_type());
        } else {
            out = out_f.transpose(1, 2).contiguous().to(q0.scalar_type());
        }
        return new ST_Tensor_{ out };
    ST_TRY_END
    return nullptr;
}

ST_Tensor smile_recurrent_gated_delta_rule(
        ST_Tensor query, ST_Tensor key, ST_Tensor value,
        ST_Tensor g, ST_Tensor beta, ST_Tensor state,
        int qk_l2norm) {
    return recurrent_gated_delta_impl(query, key, value, g, beta, state, qk_l2norm, nullptr, 0);
}

ST_Tensor smile_recurrent_gated_delta_rule_ckpt(
        ST_Tensor query, ST_Tensor key, ST_Tensor value,
        ST_Tensor g, ST_Tensor beta, ST_Tensor state,
        int qk_l2norm, ST_Tensor *ckpts, int n_ckpt) {
    return recurrent_gated_delta_impl(query, key, value, g, beta, state, qk_l2norm, ckpts, n_ckpt);
}

ST_Tensor smile_gated_delta_verify_window(
        ST_Tensor hidden, ST_Tensor conv_state, ST_Tensor conv_weight,
        ST_Tensor g, ST_Tensor beta, ST_Tensor rec_state,
        int num_k_heads, int num_v_heads, int head_k_dim, int head_v_dim,
        int qk_l2norm,
        ST_Tensor *conv_ckpts, ST_Tensor *rec_ckpts, int n_ckpt) {
    if (!hidden || !conv_state || !conv_weight || !g || !beta || !rec_state
            || !conv_ckpts || !rec_ckpts || n_ckpt < 1) {
        set_error("smile_gated_delta_verify_window: null argument");
        return nullptr;
    }
    ST_TRY_BEGIN
#ifdef USE_CUDA
        auto h = hidden->t;          // [B,S,C]
        auto cst = conv_state->t;    // [B,C,K-1]
        auto rst = rec_state->t;     // [B,Hv,Dk,Dv] float
        if (!h.is_cuda() || h.dim() != 3 || cst.dim() != 3 || rst.dim() != 4
                || !h.is_contiguous() || !cst.is_contiguous() || !rst.is_contiguous()
                || rst.scalar_type() != c10::ScalarType::Float
                || cst.scalar_type() != h.scalar_type()) {
            set_error("smile_gated_delta_verify_window: unsupported layout/dtype");
            return nullptr;
        }
        const int64_t B = h.size(0), S = h.size(1), C = h.size(2);
        const int64_t K = conv_weight->t.size(-1);
        const int64_t Hv = num_v_heads;
        if (n_ckpt < 1 || n_ckpt > S || S > kGatedDeltaMaxCkpt || cst.size(0) != B || cst.size(1) != C
                || cst.size(2) != K - 1 || rst.size(0) != B || rst.size(1) != Hv
                || rst.size(2) != head_k_dim || rst.size(3) != head_v_dim) {
            set_error("smile_gated_delta_verify_window: shape mismatch");
            return nullptr;
        }
        GatedDeltaDtype dt;
        switch (h.scalar_type()) {
            case c10::ScalarType::Float: dt = GatedDeltaDtype::kFloat; break;
            case c10::ScalarType::BFloat16: dt = GatedDeltaDtype::kBFloat16; break;
            case c10::ScalarType::Half: dt = GatedDeltaDtype::kHalf; break;
            default:
                set_error("smile_gated_delta_verify_window: unsupported dtype");
                return nullptr;
        }
        auto w = conv_weight->t.reshape({C, K}).contiguous().to(h.scalar_type());
        GatedDeltaConvCkpt cck{};
        GatedDeltaCkpt rck{};
        cck.n = rck.n = static_cast<int>(n_ckpt);
        for (int i = 0; i < n_ckpt; ++i) {
            if (!conv_ckpts[i] || !rec_ckpts[i]) {
                set_error("smile_gated_delta_verify_window: null checkpoint");
                return nullptr;
            }
            auto &ct = conv_ckpts[i]->t;
            auto &rt = rec_ckpts[i]->t;
            if (!ct.is_contiguous() || ct.scalar_type() != h.scalar_type() || ct.numel() < cst.numel()
                    || !rt.is_contiguous() || rt.scalar_type() != c10::ScalarType::Float
                    || rt.numel() < rst.numel()) {
                set_error("smile_gated_delta_verify_window: invalid checkpoint tensor");
                return nullptr;
            }
            cck.ptr[i] = ct.data_ptr();
            rck.ptr[i] = rt.data_ptr<float>();
        }
        c10::cuda::CUDAGuard guard(h.device());
        cudaStream_t stream = at::cuda::getCurrentCUDAStream(h.device().index()).stream();
        auto fopt = h.options().dtype(c10::ScalarType::Float);
        auto q = torch::empty({B, Hv, S, (int64_t)head_k_dim}, fopt);
        auto k = torch::empty({B, Hv, S, (int64_t)head_k_dim}, fopt);
        auto v = torch::empty({B, Hv, S, (int64_t)head_v_dim}, fopt);
        int rc = smile_causal_conv1d_window_split_qkv_cuda(
                h.data_ptr(), cst.data_ptr(), w.data_ptr(), dt,
                q.data_ptr<float>(), k.data_ptr<float>(), v.data_ptr<float>(),
                B, C, K, S, num_k_heads, num_v_heads, head_k_dim, head_v_dim,
                &cck, stream);
        if (rc != 0) {
            set_error(smile_gated_delta_last_error());
            return nullptr;
        }
        auto gf = g->t.to(c10::ScalarType::Float).transpose(1, 2).contiguous();
        auto bf = beta->t.to(c10::ScalarType::Float).transpose(1, 2).contiguous();
        auto out_f = torch::empty({B, Hv, S, (int64_t)head_v_dim}, fopt);
        const float scale = 1.0f / std::sqrt(static_cast<float>(head_k_dim));
        rc = smile_gated_delta_recurrent_cuda(
                q.data_ptr<float>(), k.data_ptr<float>(), v.data_ptr<float>(),
                gf.data_ptr<float>(), bf.data_ptr<float>(), rst.data_ptr<float>(),
                out_f.data_ptr<float>(), B, Hv, S, head_k_dim, head_v_dim,
                scale, qk_l2norm, stream, &rck);
        if (rc != 0) {
            set_error(smile_gated_delta_last_error());
            return nullptr;
        }
        return new ST_Tensor_{ out_f.transpose(1, 2).contiguous().to(h.scalar_type()) };
#else
        set_error("smile_gated_delta_verify_window: CUDA only");
        return nullptr;
#endif
    ST_TRY_END
    return nullptr;
}

ST_Tensor smile_gated_delta_verify_window_fused(
        ST_Tensor hidden, ST_Tensor conv_state, ST_Tensor conv_weight,
        ST_Tensor a, ST_Tensor b, ST_Tensor a_log_f, ST_Tensor dt_bias_f, ST_Tensor rec_state,
        int num_k_heads, int num_v_heads, int head_k_dim, int head_v_dim,
        int qk_l2norm,
        ST_Tensor *conv_ckpts, ST_Tensor *rec_ckpts, int n_ckpt) {
    if (!hidden || !conv_state || !conv_weight || !a || !b || !a_log_f || !dt_bias_f || !rec_state
            || !conv_ckpts || !rec_ckpts || n_ckpt < 1) {
        set_error("smile_gated_delta_verify_window_fused: null argument");
        return nullptr;
    }
    ST_TRY_BEGIN
#ifdef USE_CUDA
        auto h = hidden->t;          // [B,S,C]
        auto cst = conv_state->t;    // [B,C,K-1]
        auto rst = rec_state->t;     // [B,Hv,Dk,Dv] float
        if (!h.is_cuda() || h.dim() != 3 || cst.dim() != 3 || rst.dim() != 4
                || !h.is_contiguous() || !cst.is_contiguous() || !rst.is_contiguous()
                || rst.scalar_type() != c10::ScalarType::Float
                || cst.scalar_type() != h.scalar_type()) {
            set_error("smile_gated_delta_verify_window_fused: unsupported layout/dtype");
            return nullptr;
        }
        const int64_t B = h.size(0), S = h.size(1), C = h.size(2);
        const int64_t K = conv_weight->t.size(-1);
        const int64_t Hv = num_v_heads;
        if (n_ckpt < 1 || n_ckpt > S || S > kGatedDeltaMaxCkpt || cst.size(0) != B || cst.size(1) != C
                || cst.size(2) != K - 1 || rst.size(0) != B || rst.size(1) != Hv
                || rst.size(2) != head_k_dim || rst.size(3) != head_v_dim) {
            set_error("smile_gated_delta_verify_window_fused: shape mismatch");
            return nullptr;
        }
        GatedDeltaDtype dt;
        switch (h.scalar_type()) {
            case c10::ScalarType::Float: dt = GatedDeltaDtype::kFloat; break;
            case c10::ScalarType::BFloat16: dt = GatedDeltaDtype::kBFloat16; break;
            case c10::ScalarType::Half: dt = GatedDeltaDtype::kHalf; break;
            default:
                set_error("smile_gated_delta_verify_window_fused: unsupported dtype");
                return nullptr;
        }
        auto w = conv_weight->t.reshape({C, K}).contiguous().to(h.scalar_type());
        GatedDeltaConvCkpt cck{};
        GatedDeltaCkpt rck{};
        cck.n = rck.n = static_cast<int>(n_ckpt);
        for (int i = 0; i < n_ckpt; ++i) {
            if (!conv_ckpts[i] || !rec_ckpts[i]) {
                set_error("smile_gated_delta_verify_window_fused: null checkpoint");
                return nullptr;
            }
            auto &ct = conv_ckpts[i]->t;
            auto &rt = rec_ckpts[i]->t;
            if (!ct.is_contiguous() || ct.scalar_type() != h.scalar_type() || ct.numel() < cst.numel()
                    || !rt.is_contiguous() || rt.scalar_type() != c10::ScalarType::Float
                    || rt.numel() < rst.numel()) {
                set_error("smile_gated_delta_verify_window_fused: invalid checkpoint tensor");
                return nullptr;
            }
            cck.ptr[i] = ct.data_ptr();
            rck.ptr[i] = rt.data_ptr<float>();
        }
        c10::cuda::CUDAGuard guard(h.device());
        cudaStream_t stream = at::cuda::getCurrentCUDAStream(h.device().index()).stream();
        auto fopt = h.options().dtype(c10::ScalarType::Float);
        auto q = torch::empty({B, Hv, S, (int64_t)head_k_dim}, fopt);
        auto k = torch::empty({B, Hv, S, (int64_t)head_k_dim}, fopt);
        auto v = torch::empty({B, Hv, S, (int64_t)head_v_dim}, fopt);
        int rc = smile_causal_conv1d_window_split_qkv_cuda(
                h.data_ptr(), cst.data_ptr(), w.data_ptr(), dt,
                q.data_ptr<float>(), k.data_ptr<float>(), v.data_ptr<float>(),
                B, C, K, S, num_k_heads, num_v_heads, head_k_dim, head_v_dim,
                &cck, stream);
        if (rc != 0) {
            set_error(smile_gated_delta_last_error());
            return nullptr;
        }
        if (a->t.scalar_type() != c10::ScalarType::BFloat16 || b->t.scalar_type() != c10::ScalarType::BFloat16
                || h.scalar_type() != c10::ScalarType::BFloat16 || !a->t.is_contiguous() || !b->t.is_contiguous()
                || a->t.numel() != B * S * Hv || b->t.numel() != B * S * Hv
                || a_log_f->t.scalar_type() != c10::ScalarType::Float || dt_bias_f->t.scalar_type() != c10::ScalarType::Float
                || head_k_dim != 128 || head_v_dim % 32 != 0) {
            set_error("smile_gated_delta_verify_window_fused: unsupported dtype/shape");
            return nullptr;
        }
        auto out = torch::empty({B, S, Hv, (int64_t)head_v_dim}, h.options());
        const float scale = 1.0f / std::sqrt(static_cast<float>(head_k_dim));
        rc = smile_gated_delta_recurrent_gates_cuda(
                q.data_ptr<float>(), k.data_ptr<float>(), v.data_ptr<float>(),
                a->t.data_ptr(), b->t.data_ptr(), a_log_f->t.data_ptr<float>(), dt_bias_f->t.data_ptr<float>(),
                rst.data_ptr<float>(), out.data_ptr(), B, Hv, S, head_k_dim, head_v_dim,
                scale, qk_l2norm, stream, &rck);
        if (rc != 0) {
            set_error(smile_gated_delta_last_error());
            return nullptr;
        }
        return new ST_Tensor_{ out };
#else
        set_error("smile_gated_delta_verify_window_fused: CUDA only");
        return nullptr;
#endif
    ST_TRY_END
    return nullptr;
}

ST_Tensor smile_gated_delta_compute_g(
        ST_Tensor a, ST_Tensor a_log, ST_Tensor dt_bias) {
    if (!a || !a_log || !dt_bias) {
        set_error("smile_gated_delta_compute_g: null tensor");
        return nullptr;
    }
    ST_TRY_BEGIN
        auto af = a->t.to(c10::ScalarType::Float);
        auto alog = a_log->t.to(c10::ScalarType::Float);
        auto dt = dt_bias->t.to(c10::ScalarType::Float);
        // g = -exp(A_log) * softplus(a + dt_bias)
        auto g = (-alog.exp()) * torch::softplus(af + dt);
        return new ST_Tensor_{ g.contiguous() };
    ST_TRY_END
    return nullptr;
}

ST_Tensor smile_gated_delta_compute_gates(
        ST_Tensor a, ST_Tensor b, ST_Tensor a_log, ST_Tensor dt_bias,
        ST_Tensor *out_beta) {
    if (!a || !b || !a_log || !dt_bias || !out_beta) {
        set_error("smile_gated_delta_compute_gates: null tensor");
        return nullptr;
    }
    ST_TRY_BEGIN
        auto af = a->t.to(c10::ScalarType::Float);
        auto bf = b->t.to(c10::ScalarType::Float);
        auto alog = a_log->t.to(c10::ScalarType::Float);
        auto dt = dt_bias->t.to(c10::ScalarType::Float);
        auto beta = torch::sigmoid(bf).contiguous();
        auto g = ((-alog.exp()) * torch::softplus(af + dt)).contiguous();
        *out_beta = new ST_Tensor_{ beta };
        return new ST_Tensor_{ g };
    ST_TRY_END
    return nullptr;
}

ST_Tensor smile_repeat_kv_heads(ST_Tensor x, int rep) {
    if (!x) {
        set_error("smile_repeat_kv_heads: null tensor");
        return nullptr;
    }
    if (rep < 1) {
        set_error("smile_repeat_kv_heads: rep must be >= 1");
        return nullptr;
    }
    ST_TRY_BEGIN
        if (rep == 1) {
            return new ST_Tensor_{ x->t };
        }
        // [B,S,H,D] → [B,S,H*rep,D]
        auto out = x->t.repeat_interleave(rep, /*dim=*/2);
        return new ST_Tensor_{ out };
    ST_TRY_END
    return nullptr;
}

ST_Tensor smile_rms_norm(ST_Tensor x, ST_Tensor weight, double eps) {
    if (!x || !weight) {
        set_error("smile_rms_norm: null tensor");
        return nullptr;
    }
    ST_TRY_BEGIN
        auto xt = x->t;
        const int64_t D = xt.size(-1);
        // Qwen: scale = 1 + weight (weight init zeros).
        auto scale = weight->t.to(xt.scalar_type()) + 1;
        auto out = at::rms_norm(xt, /*normalized_shape=*/c10::IntArrayRef({D}), scale, eps);
        return new ST_Tensor_{ out.contiguous() };
    ST_TRY_END
    return nullptr;
}

ST_Tensor smile_resize_bicubic_aa(ST_Tensor x, int out_h, int out_w) {
    if (!x || out_h <= 0 || out_w <= 0) {
        set_error("smile_resize_bicubic_aa: null tensor or non-positive size");
        return nullptr;
    }
    ST_TRY_BEGIN
        auto t = x->t;
        if (t.dim() != 4) {
            set_error("smile_resize_bicubic_aa: expected [N, C, H, W]");
            return nullptr;
        }
        // torchvision.transforms.v2.functional.resize(antialias=True): uint8 CPU tensors go through ATen's native
        // uint8 kernel (fixed-point weights), which is NOT the same as interpolating in float and rounding (up to
        // several levels apart on noisy images); other inputs are interpolated in float.
        namespace F = torch::nn::functional;
        auto opts = F::InterpolateFuncOptions()
                .size(std::vector<int64_t>{out_h, out_w})
                .mode(torch::kBicubic)
                .align_corners(false)
                .antialias(true);
        at::Tensor r;
        if (t.scalar_type() == at::kByte && t.device().is_cpu()) {
            r = F::interpolate(t, opts).clamp(0, 255);
        } else if (t.scalar_type() == at::kByte) {
            r = F::interpolate(t.to(at::kFloat), opts).round().clamp(0, 255).to(at::kByte);
        } else {
            r = F::interpolate(t, opts);
        }
        return new ST_Tensor_{ r.contiguous() };
    ST_TRY_END
    return nullptr;
}

ST_Tensor smile_rms_norm_gated(
        ST_Tensor x, ST_Tensor gate, ST_Tensor weight, double eps) {
    if (!x || !gate || !weight) {
        set_error("smile_rms_norm_gated: null tensor");
        return nullptr;
    }
    ST_TRY_BEGIN
        auto xt = x->t;
        const int64_t D = xt.size(-1);
        auto w = weight->t.to(xt.scalar_type());
        auto normed = at::rms_norm(xt, c10::IntArrayRef({D}), w, eps);
        auto out = normed * torch::silu(gate->t.to(xt.scalar_type()));
        return new ST_Tensor_{ out.contiguous() };
    ST_TRY_END
    return nullptr;
}

ST_Tensor smile_mul_sigmoid(ST_Tensor x, ST_Tensor gate) {
    if (!x || !gate) {
        set_error("smile_mul_sigmoid: null tensor");
        return nullptr;
    }
    ST_TRY_BEGIN
        auto out = x->t * torch::sigmoid(gate->t.to(x->t.scalar_type()));
        return new ST_Tensor_{ out.contiguous() };
    ST_TRY_END
    return nullptr;
}

static torch::Tensor causal_conv1d_update_libtorch(
        torch::Tensor hidden, torch::Tensor conv_state, torch::Tensor weight) {
    // hidden [B,C,L], state [B,C,K-1], weight [C,K]
    auto B = hidden.size(0);
    auto C = hidden.size(1);
    auto L = hidden.size(2);
    auto w = weight.dim() == 3 ? weight.reshape({C, weight.size(-1)}) : weight;
    auto K = w.size(1);
    auto state_len = conv_state.size(2);
    auto cat = torch::cat({conv_state, hidden}, /*dim=*/2); // [B,C,state_len+L]
    auto out = torch::zeros({B, C, L}, hidden.options());
    for (int64_t k = 0; k < K; ++k) {
        auto slice = cat.narrow(/*dim=*/2, k, L);
        auto wk = w.select(1, k).view({1, C, 1});
        out.add_(slice * wk);
    }
    // Roll state: last state_len columns of cat
    if (state_len > 0) {
        conv_state.copy_(cat.narrow(/*dim=*/2, cat.size(2) - state_len, state_len));
    }
    return torch::silu(out);
}

static std::tuple<torch::Tensor, torch::Tensor, torch::Tensor>
causal_conv1d_update_split_qkv_libtorch(
        torch::Tensor hidden, torch::Tensor conv_state, torch::Tensor weight,
        int num_k_heads, int num_v_heads, int head_k_dim, int head_v_dim) {
    auto out = causal_conv1d_update_libtorch(hidden, conv_state, weight);
    auto B = hidden.size(0);
    const int64_t key_dim = static_cast<int64_t>(num_k_heads) * head_k_dim;
    const int64_t value_dim = static_cast<int64_t>(num_v_heads) * head_v_dim;
    auto q_raw = out.narrow(1, 0, key_dim).reshape({B, 1, num_k_heads, head_k_dim});
    auto k_raw = out.narrow(1, key_dim, key_dim).reshape({B, 1, num_k_heads, head_k_dim});
    auto v = out.narrow(1, 2 * key_dim, value_dim)
            .reshape({B, 1, num_v_heads, head_v_dim});
    const int rep = num_v_heads / num_k_heads;
    auto q = q_raw.repeat_interleave(rep, /*dim=*/2);
    auto k = k_raw.repeat_interleave(rep, /*dim=*/2);
    return {q.contiguous(), k.contiguous(), v.contiguous()};
}

static torch::Tensor rotate_half_neox(const torch::Tensor& x) {
    const int64_t d = x.size(-1);
    const int64_t half = d / 2;
    auto x1 = x.narrow(/*dim=*/-1, /*start=*/0, /*length=*/half);
    auto x2 = x.narrow(/*dim=*/-1, /*start=*/half, /*length=*/half);
    return torch::cat({-x2, x1}, /*dim=*/-1);
}

/** Broadcast cos/sin to {@code [B,S,1,R]} for {@code [B,S,H,D]} Q/K. */
static torch::Tensor broadcast_cos_sin(torch::Tensor table, const torch::Tensor& xq) {
    const int64_t batch = xq.size(0);
    const int64_t x_seq = xq.size(1);
    if (table.dim() == 1) {
        table = table.view({1, table.size(0)});
    }
    if (table.dim() == 3) {
        const int64_t b = table.size(0);
        const int64_t seq = table.size(1);
        const int64_t rot = table.size(2);
        if (b == batch && seq == x_seq && batch > 1) {
            return table.contiguous().view({batch, seq, 1, rot});
        }
        table = table.reshape({seq, rot});
    }
    if (table.dim() != 2) {
        throw std::runtime_error("smile_apply_rotary_pos_emb: cos/sin must be [S,R], [B,S,R], or [R]");
    }
    const int64_t seq = table.size(0);
    const int64_t rot = table.size(1);
    if (seq != x_seq) {
        throw std::runtime_error("smile_apply_rotary_pos_emb: cos/sin seqLen mismatch");
    }
    return table.contiguous().view({1, seq, 1, rot});
}

static torch::Tensor apply_rotate_half_rope(
        const torch::Tensor& x, const torch::Tensor& cos_b, const torch::Tensor& sin_b,
        int64_t rotary_dim) {
    const int64_t head_dim = x.size(-1);
    auto dtype = x.scalar_type();
    auto x_rot = x.narrow(-1, 0, rotary_dim).to(c10::ScalarType::Float);
    auto emb = x_rot * cos_b + rotate_half_neox(x_rot) * sin_b;
    emb = emb.to(dtype);
    if (rotary_dim == head_dim) {
        return emb;
    }
    auto x_pass = x.narrow(-1, rotary_dim, head_dim - rotary_dim);
    return torch::cat({emb, x_pass}, /*dim=*/-1);
}

ST_Tensor smile_apply_rotary_pos_emb(
        ST_Tensor xq, ST_Tensor xk, ST_Tensor cos, ST_Tensor sin,
        int rotary_dim, ST_Tensor *out_k) {
    if (!xq || !xk || !cos || !sin || !out_k) {
        set_error("smile_apply_rotary_pos_emb: null tensor");
        return nullptr;
    }
    if (rotary_dim <= 0 || (rotary_dim & 1) != 0) {
        set_error("smile_apply_rotary_pos_emb: rotary_dim must be positive and even");
        return nullptr;
    }
    *out_k = nullptr;
    ST_TRY_BEGIN
        auto q = xq->t;
        auto k = xk->t;
        if (q.dim() != 4 || k.dim() != 4) {
            set_error("smile_apply_rotary_pos_emb: xq/xk must be rank-4 [B,S,H,D]");
            return nullptr;
        }
        const int64_t head_dim = q.size(-1);
        if (rotary_dim > head_dim) {
            set_error("smile_apply_rotary_pos_emb: rotary_dim > head_dim");
            return nullptr;
        }
        auto cos_b = broadcast_cos_sin(cos->t.to(c10::ScalarType::Float), q);
        auto sin_b = broadcast_cos_sin(sin->t.to(c10::ScalarType::Float), q);
        auto q_out = apply_rotate_half_rope(q, cos_b, sin_b, rotary_dim);
        auto k_out = apply_rotate_half_rope(k, cos_b, sin_b, rotary_dim);
        *out_k = new ST_Tensor_{ k_out.contiguous() };
        return new ST_Tensor_{ q_out.contiguous() };
    ST_TRY_END
    return nullptr;
}

ST_Tensor smile_causal_conv1d_update(
        ST_Tensor hidden, ST_Tensor conv_state, ST_Tensor weight) {
    if (!hidden || !conv_state || !weight) {
        set_error("smile_causal_conv1d_update: null tensor");
        return nullptr;
    }
    ST_TRY_BEGIN
        auto h = hidden->t;
        auto st = conv_state->t;
        auto w0 = weight->t;
        if (h.dim() != 3 || st.dim() != 3) {
            set_error("smile_causal_conv1d_update: hidden/state must be rank-3");
            return nullptr;
        }
        auto B = h.size(0);
        auto C = h.size(1);
        auto w = w0.dim() == 3 ? w0.reshape({C, w0.size(-1)}) : w0;
        if (w.dim() != 2 || w.size(0) != C) {
            set_error("smile_causal_conv1d_update: weight must be [C,K]");
            return nullptr;
        }
        auto K = w.size(1);
        auto state_len = st.size(2);
        if (state_len != K - 1) {
            set_error("smile_causal_conv1d_update: conv_state length must be K-1");
            return nullptr;
        }
        if (st.size(0) != B || st.size(1) != C) {
            set_error("smile_causal_conv1d_update: state batch/channel mismatch");
            return nullptr;
        }

#ifdef USE_CUDA
        auto L = h.size(2);
        // Fast path: decode S=1 fused CUDA kernel.
        if (h.is_cuda() && L == 1 && K >= 1 && K <= 16) {
            c10::cuda::CUDAGuard guard(h.device());
            cudaStream_t stream = at::cuda::getCurrentCUDAStream(h.device().index()).stream();
            auto dtype = h.scalar_type();
            auto hf = h.contiguous().to(c10::ScalarType::Float);
            auto wf = w.contiguous().to(c10::ScalarType::Float);
            torch::Tensor stf;
            const bool state_alias = st.scalar_type() == c10::ScalarType::Float
                    && st.is_contiguous();
            if (state_alias) {
                stf = st;
            } else {
                stf = st.contiguous().to(c10::ScalarType::Float);
            }
            auto out_f = torch::empty({B, C, 1}, hf.options());
            int rc = smile_causal_conv1d_update_decode_cuda(
                    hf.data_ptr<float>(),
                    stf.data_ptr<float>(),
                    wf.data_ptr<float>(),
                    out_f.data_ptr<float>(),
                    B, C, K,
                    stream);
            if (rc == 0) {
                if (!state_alias) {
                    st.copy_(stf.to(st.scalar_type()));
                }
                auto out = out_f.to(dtype);
                return new ST_Tensor_{ out };
            }
            // Fall through to libtorch on kernel failure.
        }
#endif
        auto out = causal_conv1d_update_libtorch(h, st, w);
        return new ST_Tensor_{ out };
    ST_TRY_END
    return nullptr;
}

ST_Tensor smile_causal_conv1d_update_split_qkv(
        ST_Tensor hidden, ST_Tensor conv_state, ST_Tensor weight,
        int num_k_heads, int num_v_heads, int head_k_dim, int head_v_dim,
        ST_Tensor *out_k, ST_Tensor *out_v) {
    if (!hidden || !conv_state || !weight || !out_k || !out_v) {
        set_error("smile_causal_conv1d_update_split_qkv: null tensor");
        return nullptr;
    }
    *out_k = nullptr;
    *out_v = nullptr;
    if (num_k_heads < 1 || num_v_heads < 1 || head_k_dim < 1 || head_v_dim < 1
            || num_v_heads % num_k_heads != 0) {
        set_error("smile_causal_conv1d_update_split_qkv: invalid head layout");
        return nullptr;
    }
    ST_TRY_BEGIN
        auto h = hidden->t;
        auto st = conv_state->t;
        auto w0 = weight->t;
        if (h.dim() != 3 || st.dim() != 3) {
            set_error("smile_causal_conv1d_update_split_qkv: hidden/state must be rank-3");
            return nullptr;
        }
        auto B = h.size(0);
        auto C = h.size(1);
        auto L = h.size(2);
        auto w = w0.dim() == 3 ? w0.reshape({C, w0.size(-1)}) : w0;
        if (w.dim() != 2 || w.size(0) != C) {
            set_error("smile_causal_conv1d_update_split_qkv: weight must be [C,K]");
            return nullptr;
        }
        auto K = w.size(1);
        auto state_len = st.size(2);
        if (state_len != K - 1) {
            set_error("smile_causal_conv1d_update_split_qkv: conv_state length must be K-1");
            return nullptr;
        }
        if (st.size(0) != B || st.size(1) != C) {
            set_error("smile_causal_conv1d_update_split_qkv: state batch/channel mismatch");
            return nullptr;
        }
        const int64_t key_dim = static_cast<int64_t>(num_k_heads) * head_k_dim;
        const int64_t value_dim = static_cast<int64_t>(num_v_heads) * head_v_dim;
        if (C != 2 * key_dim + value_dim) {
            set_error("smile_causal_conv1d_update_split_qkv: channel count mismatch");
            return nullptr;
        }
        if (L != 1) {
            set_error("smile_causal_conv1d_update_split_qkv: decode requires L==1");
            return nullptr;
        }

#ifdef USE_CUDA
        if (h.is_cuda() && K >= 1 && K <= 16) {
            c10::cuda::CUDAGuard guard(h.device());
            cudaStream_t stream = at::cuda::getCurrentCUDAStream(h.device().index()).stream();
            auto dtype = h.scalar_type();
            auto hf = h.contiguous().to(c10::ScalarType::Float);
            auto wf = w.contiguous().to(c10::ScalarType::Float);
            torch::Tensor stf;
            const bool state_alias = st.scalar_type() == c10::ScalarType::Float
                    && st.is_contiguous();
            if (state_alias) {
                stf = st;
            } else {
                stf = st.contiguous().to(c10::ScalarType::Float);
            }
            auto q_f = torch::empty({B, 1, num_v_heads, head_k_dim}, hf.options());
            auto k_f = torch::empty({B, 1, num_v_heads, head_k_dim}, hf.options());
            auto v_f = torch::empty({B, 1, num_v_heads, head_v_dim}, hf.options());
            int rc = smile_causal_conv1d_update_split_qkv_cuda(
                    hf.data_ptr<float>(),
                    stf.data_ptr<float>(),
                    wf.data_ptr<float>(),
                    q_f.data_ptr<float>(),
                    k_f.data_ptr<float>(),
                    v_f.data_ptr<float>(),
                    B, C, K,
                    num_k_heads, num_v_heads, head_k_dim, head_v_dim,
                    stream);
            if (rc == 0) {
                if (!state_alias) {
                    st.copy_(stf.to(st.scalar_type()));
                }
                *out_k = new ST_Tensor_{ k_f.to(dtype) };
                *out_v = new ST_Tensor_{ v_f.to(dtype) };
                return new ST_Tensor_{ q_f.to(dtype) };
            }
        }
#endif
        auto split = causal_conv1d_update_split_qkv_libtorch(
                h, st, w, num_k_heads, num_v_heads, head_k_dim, head_v_dim);
        *out_k = new ST_Tensor_{ std::get<1>(split) };
        *out_v = new ST_Tensor_{ std::get<2>(split) };
        return new ST_Tensor_{ std::get<0>(split) };
    ST_TRY_END
    return nullptr;
}

ST_Tensor smile_gated_delta_decode_fused(
        ST_Tensor hidden, ST_Tensor conv_state, ST_Tensor conv_weight_f,
        ST_Tensor a, ST_Tensor b, ST_Tensor a_log_f, ST_Tensor dt_bias_f, ST_Tensor rec_state,
        int num_k_heads, int num_v_heads, int head_k_dim, int head_v_dim) {
    if (!hidden || !conv_state || !conv_weight_f || !a || !b || !a_log_f || !dt_bias_f || !rec_state) {
        return nullptr;
    }
    ST_TRY_BEGIN
#ifdef USE_CUDA
        const auto &h = hidden->t;
        const auto &cst = conv_state->t;
        const auto &w = conv_weight_f->t;
        const auto &rst = rec_state->t;
        const auto bf = c10::ScalarType::BFloat16;
        const auto fl = c10::ScalarType::Float;
        if (!h.is_cuda() || h.scalar_type() != bf || !h.is_contiguous() || cst.scalar_type() != bf
                || !cst.is_contiguous() || w.scalar_type() != fl || !w.is_contiguous() || w.dim() != 2
                || a->t.scalar_type() != bf || b->t.scalar_type() != bf
                || !a->t.is_contiguous() || !b->t.is_contiguous()
                || a_log_f->t.scalar_type() != fl || dt_bias_f->t.scalar_type() != fl
                || !a_log_f->t.is_contiguous() || !dt_bias_f->t.is_contiguous()
                || rst.scalar_type() != fl || !rst.is_contiguous() || rst.dim() != 4) {
            return nullptr;
        }
        const int64_t B = h.size(0);
        const int64_t C = h.size(1);
        if ((h.dim() == 3 && h.size(2) != 1) || (h.dim() != 2 && h.dim() != 3) || cst.dim() != 3
                || cst.size(0) != B || cst.size(1) != C || w.size(0) != C || cst.size(2) != w.size(1) - 1
                || a->t.numel() != B * num_v_heads || b->t.numel() != B * num_v_heads
                || a_log_f->t.numel() != num_v_heads || dt_bias_f->t.numel() != num_v_heads
                || rst.size(0) != B || rst.size(1) != num_v_heads || rst.size(2) != head_k_dim
                || rst.size(3) != head_v_dim || num_k_heads < 1 || num_v_heads % num_k_heads != 0) {
            return nullptr;
        }
        c10::cuda::CUDAGuard guard(h.device());
        cudaStream_t stream = at::cuda::getCurrentCUDAStream(h.device().index()).stream();
        auto fopt = h.options().dtype(fl);
        auto q = torch::empty({B, num_v_heads, head_k_dim}, fopt);
        auto k = torch::empty({B, num_v_heads, head_k_dim}, fopt);
        auto v = torch::empty({B, num_v_heads, head_v_dim}, fopt);
        auto out = torch::empty({B * num_v_heads, head_v_dim}, h.options());
        const float scale = 1.0f / std::sqrt(static_cast<float>(head_k_dim));
        int rc = smile_gated_delta_decode_fused_cuda(
                h.data_ptr(), cst.data_ptr(), w.data_ptr<float>(), a->t.data_ptr(), b->t.data_ptr(),
                a_log_f->t.data_ptr<float>(), dt_bias_f->t.data_ptr<float>(), rst.data_ptr<float>(),
                q.data_ptr<float>(), k.data_ptr<float>(), v.data_ptr<float>(), out.data_ptr(),
                B, C, static_cast<int>(w.size(1)), num_k_heads, num_v_heads, head_k_dim, head_v_dim,
                scale, stream);
        if (rc != 0) {
            return nullptr; // unsupported shape: nothing was launched
        }
        return new ST_Tensor_{ out };
#else
        return nullptr;
#endif
    ST_TRY_END
    return nullptr;
}

ST_Tensor smile_flashinfer_paged_attention(
        ST_Tensor query,
        ST_Tensor k_cache,
        ST_Tensor v_cache,
        ST_Tensor paged_kv_indptr,
        ST_Tensor paged_kv_indices,
        ST_Tensor paged_kv_last_page_len,
        int page_size,
        int num_kv_heads,
        int head_dim,
        int cache_len,
        double scale,
        float k_scale,
        float v_scale,
        int is_causal,
        ST_Tensor attn_mask,
        ST_FlashInferWorkspace workspace) {
#if defined(USE_CUDA) && defined(USE_FLASHINFER)
    if (!query || !k_cache || !v_cache || !paged_kv_indptr
            || !paged_kv_indices || !paged_kv_last_page_len || !workspace) {
        set_error("smile_flashinfer_paged_attention: null argument");
        return nullptr;
    }
    ST_TRY_BEGIN
        int dev = smile_flashinfer_workspace_device_index(workspace);
        c10::cuda::CUDAGuard guard(dev);
        auto q = query->t;
        float sc = scale > 0
                ? static_cast<float>(scale)
                : (1.0f / std::sqrt(static_cast<float>(head_dim > 0 ? head_dim : 1)));
        torch::Tensor out = torch::empty_like(q);
        std::string err;
        const torch::Tensor *mask_ptr = (attn_mask && attn_mask->t.defined())
                ? &attn_mask->t
                : nullptr;
        at::Tensor *float_ws = nullptr;
        at::Tensor *int_ws = nullptr;
        at::Tensor *pinned_ws = nullptr;
        if (smile_flashinfer_workspace_get_tensors(
                workspace, &float_ws, &int_ws, &pinned_ws) != 0) {
            set_error("smile_flashinfer_paged_attention: invalid workspace");
            return nullptr;
        }
        void **runtime_cache = smile_flashinfer_workspace_runtime_cache_slot(workspace);
        int rc = smile_flashinfer_paged_attention_cuda(
                q, k_cache->t, v_cache->t,
                paged_kv_indptr->t, paged_kv_indices->t, paged_kv_last_page_len->t,
                page_size, num_kv_heads, head_dim, cache_len,
                sc, k_scale, v_scale, is_causal, mask_ptr,
                float_ws, int_ws, pinned_ws, runtime_cache,
                out, err);
        if (rc != 0) {
            set_error(err.empty() ? "flashinfer paged attention failed" : err);
            return nullptr;
        }
        return new ST_Tensor_{ out };
    ST_TRY_END
    return nullptr;
#else
    (void)query; (void)k_cache; (void)v_cache;
    (void)paged_kv_indptr; (void)paged_kv_indices; (void)paged_kv_last_page_len;
    (void)page_size; (void)num_kv_heads; (void)head_dim; (void)cache_len;
    (void)scale; (void)k_scale; (void)v_scale;
    (void)is_causal; (void)attn_mask; (void)workspace;
#  ifdef USE_CUDA
    set_error("smile_torch built without USE_FLASHINFER");
#  else
    set_error_no_cuda_build();
#  endif
    return nullptr;
#endif
}

static ST_Tensor flashinfer_paged_attention_verify_impl(
        bool eager_scratch,
        ST_Tensor query,
        ST_Tensor k_cache,
        ST_Tensor v_cache,
        ST_Tensor qo_indptr,
        ST_Tensor kv_indptr,
        ST_Tensor kv_indices,
        ST_Tensor kv_last_page_len,
        int page_size,
        int num_kv_heads,
        int head_dim,
        int qo_len,
        double scale,
        float k_scale,
        float v_scale,
        int is_causal,
        ST_FlashInferWorkspace workspace) {
#if defined(USE_CUDA) && defined(USE_FLASHINFER)
    if (!query || !k_cache || !v_cache || !qo_indptr || !kv_indptr
            || !kv_indices || !kv_last_page_len || !workspace) {
        set_error("smile_flashinfer_paged_attention_verify: null argument");
        return nullptr;
    }
    ST_TRY_BEGIN
        int dev = smile_flashinfer_workspace_device_index(workspace);
        c10::cuda::CUDAGuard guard(dev);
        auto q = query->t;
        float sc = scale > 0
                ? static_cast<float>(scale)
                : (1.0f / std::sqrt(static_cast<float>(head_dim > 0 ? head_dim : 1)));
        torch::Tensor out = torch::empty_like(q);
        std::string err;
        at::Tensor *float_ws = nullptr;
        at::Tensor *int_ws = nullptr;
        at::Tensor *pinned_ws = nullptr;
        // Dedicated verify scratch (never the shared decode/prefill workspace) —
        // see smile_flashinfer_workspace_get_verify_tensors's doc comment: sharing
        // scratch with decode's DecodePlan let verify's eager PrefillPlan calls
        // clobber a live SMILE_DECODE_CUDA_GRAPH-captured graph's plan data.
        const int ws_rc = eager_scratch
                ? smile_flashinfer_workspace_get_verify_eager_tensors(
                        workspace, &float_ws, &int_ws, &pinned_ws)
                : smile_flashinfer_workspace_get_verify_tensors(
                        workspace, &float_ws, &int_ws, &pinned_ws);
        if (ws_rc != 0) {
            set_error("smile_flashinfer_paged_attention_verify: invalid workspace");
            return nullptr;
        }
        void **runtime_cache = eager_scratch
                ? smile_flashinfer_workspace_eager_runtime_cache_slot(workspace)
                : smile_flashinfer_workspace_runtime_cache_slot(workspace);
        int rc = smile_flashinfer_paged_attention_verify_cuda(
                q, k_cache->t, v_cache->t,
                qo_indptr->t, kv_indptr->t, kv_indices->t, kv_last_page_len->t,
                page_size, num_kv_heads, head_dim, qo_len,
                sc, k_scale, v_scale, is_causal,
                float_ws, int_ws, pinned_ws, runtime_cache,
                out, err);
        if (rc != 0) {
            set_error(err.empty() ? "flashinfer capturable verify attention failed" : err);
            return nullptr;
        }
        return new ST_Tensor_{ out };
    ST_TRY_END
    return nullptr;
#else
    (void)query; (void)k_cache; (void)v_cache;
    (void)qo_indptr; (void)kv_indptr; (void)kv_indices; (void)kv_last_page_len;
    (void)page_size; (void)num_kv_heads; (void)head_dim; (void)qo_len;
    (void)scale; (void)k_scale; (void)v_scale; (void)is_causal; (void)workspace;
#  ifdef USE_CUDA
    set_error("smile_torch built without USE_FLASHINFER");
#  else
    set_error_no_cuda_build();
#  endif
    return nullptr;
#endif
}

ST_Tensor smile_flashinfer_paged_attention_verify(
        ST_Tensor query, ST_Tensor k_cache, ST_Tensor v_cache, ST_Tensor qo_indptr,
        ST_Tensor kv_indptr, ST_Tensor kv_indices, ST_Tensor kv_last_page_len,
        int page_size, int num_kv_heads, int head_dim, int qo_len, double scale,
        float k_scale, float v_scale, int is_causal, ST_FlashInferWorkspace workspace) {
    return flashinfer_paged_attention_verify_impl(
            /*eager_scratch=*/false, query, k_cache, v_cache, qo_indptr, kv_indptr, kv_indices,
            kv_last_page_len, page_size, num_kv_heads, head_dim, qo_len, scale, k_scale, v_scale,
            is_causal, workspace);
}

ST_Tensor smile_flashinfer_paged_attention_verify_eager(
        ST_Tensor query, ST_Tensor k_cache, ST_Tensor v_cache, ST_Tensor qo_indptr,
        ST_Tensor kv_indptr, ST_Tensor kv_indices, ST_Tensor kv_last_page_len,
        int page_size, int num_kv_heads, int head_dim, int qo_len, double scale,
        float k_scale, float v_scale, int is_causal, ST_FlashInferWorkspace workspace) {
    return flashinfer_paged_attention_verify_impl(
            /*eager_scratch=*/true, query, k_cache, v_cache, qo_indptr, kv_indptr, kv_indices,
            kv_last_page_len, page_size, num_kv_heads, head_dim, qo_len, scale, k_scale, v_scale,
            is_causal, workspace);
}

ST_Tensor smile_flashinfer_ragged_attention(
        ST_Tensor query,
        ST_Tensor key,
        ST_Tensor value,
        ST_Tensor indptr,
        int num_kv_heads,
        int head_dim,
        double scale,
        int is_causal,
        ST_Tensor attn_mask) {
#if defined(USE_CUDA) && defined(USE_FLASHINFER)
    if (!query || !key || !value || !indptr) {
        set_error("smile_flashinfer_ragged_attention: null argument");
        return nullptr;
    }
    ST_TRY_BEGIN
        auto q = query->t;
        float sc = scale > 0
                ? static_cast<float>(scale)
                : (1.0f / std::sqrt(static_cast<float>(head_dim > 0 ? head_dim : 1)));
        torch::Tensor out = torch::empty_like(q);
        std::string err;
        const torch::Tensor *mask_ptr = (attn_mask && attn_mask->t.defined())
                ? &attn_mask->t
                : nullptr;
        int rc = smile_flashinfer_ragged_attention_cuda(
                q, key->t, value->t, indptr->t, num_kv_heads, head_dim,
                sc, is_causal, mask_ptr, out, err);
        if (rc != 0) {
            set_error(err.empty() ? "flashinfer ragged attention failed" : err);
            return nullptr;
        }
        return new ST_Tensor_{ out };
    ST_TRY_END
    return nullptr;
#else
    (void)query; (void)key; (void)value; (void)indptr;
    (void)num_kv_heads; (void)head_dim; (void)scale; (void)is_causal; (void)attn_mask;
#  ifdef USE_CUDA
    set_error("smile_torch built without USE_FLASHINFER");
#  else
    set_error_no_cuda_build();
#  endif
    return nullptr;
#endif
}


// ── Generic ATen dispatcher bridge ────────────────────────────────────────────

struct ST_AtenArgs_ { std::vector<c10::IValue> v; };

ST_AtenArgs smile_aten_args_create(void) { return new ST_AtenArgs_{}; }
void smile_aten_args_free(ST_AtenArgs a) { delete a; }
void smile_aten_args_push_generator(ST_AtenArgs a, ST_Generator g) {
    a->v.emplace_back(g ? c10::IValue(g->g) : c10::IValue());
}
void smile_aten_args_push_tensor(ST_AtenArgs a, ST_Tensor t) {
    if (t) a->v.emplace_back(t->t); else a->v.emplace_back();
}
void smile_aten_args_push_none(ST_AtenArgs a) { a->v.emplace_back(); }
void smile_aten_args_push_int(ST_AtenArgs a, int64_t v) { a->v.emplace_back(v); }
void smile_aten_args_push_double(ST_AtenArgs a, double v) { a->v.emplace_back(v); }
void smile_aten_args_push_bool(ST_AtenArgs a, int v) { a->v.emplace_back(static_cast<bool>(v)); }
void smile_aten_args_push_string(ST_AtenArgs a, const char *s) { a->v.emplace_back(std::string(s ? s : "")); }
void smile_aten_args_push_ints(ST_AtenArgs a, const int64_t *v, int64_t n) {
    a->v.emplace_back(std::vector<int64_t>(v, v + n));
}
void smile_aten_args_push_tensors(ST_AtenArgs a, const ST_Tensor *v, int64_t n) {
    c10::List<at::Tensor> list;
    for (int64_t i = 0; i < n; i++) list.push_back(v[i]->t);
    a->v.emplace_back(std::move(list));
}
void smile_aten_args_push_opt_tensors(ST_AtenArgs a, const ST_Tensor *v, int64_t n) {
    c10::List<std::optional<at::Tensor>> list;
    for (int64_t i = 0; i < n; i++) {
        if (v[i]) list.push_back(std::optional<at::Tensor>(v[i]->t)); else list.push_back(std::optional<at::Tensor>());
    }
    a->v.emplace_back(std::move(list));
}

// Shared body of smile_aten_call / smile_aten_call_ex. With grad == false the call runs under NoGradGuard (inference);
// with grad == true the ambient grad mode applies, so the autograd dispatch key records a graph for differentiable ops.
static int aten_call_impl(const char *fn, const char *name, const char *overload, ST_AtenArgs a, ST_Tensor *outputs,
                          int max_outputs, bool grad) {
    if (!name || !a || !outputs) { set_error(std::string(fn) + ": null argument"); return -1; }
    ST_TRY_BEGIN
        std::optional<at::NoGradGuard> no_grad;
        if (!grad) no_grad.emplace();
        auto op = c10::Dispatcher::singleton().findSchemaOrThrow(name, overload ? overload : "");
        std::vector<c10::IValue> stack(a->v.begin(), a->v.end());
        const auto &sargs = op.schema().arguments();
        if (stack.size() > sargs.size()) throw std::runtime_error(std::string(name) + ": too many arguments");
        for (size_t i = stack.size(); i < sargs.size(); i++) {
            if (!sargs[i].default_value().has_value())
                throw std::runtime_error(std::string(name) + ": missing argument '" + sargs[i].name() + "'");
            stack.push_back(*sargs[i].default_value());
        }
        // Boxed calls skip the device guard of the generated C++ API: make the first tensor's device current so
        // composite ops (e.g. ldexp) that allocate or launch on the current device work on devices other than 0.
        c10::OptionalDeviceGuard device_guard;
        for (const auto &iv : stack) {
            if (iv.isTensor() && iv.toTensor().defined()) { device_guard.reset_device(iv.toTensor().device()); break; }
            if (iv.isTensorList()) {
                bool found = false;
                const auto list = iv.toTensorList();
                for (at::Tensor t : list) {
                    if (t.defined()) { device_guard.reset_device(t.device()); found = true; break; }
                }
                if (found) break;
            }
        }
        op.callBoxed(&stack);
        int n = 0;
        for (auto &iv : stack) {
            if (iv.isTensor()) {
                if (n >= max_outputs) throw std::runtime_error(std::string(name) + ": more outputs than max_outputs");
                outputs[n++] = new ST_Tensor_{ iv.toTensor() };
            } else if (iv.isTensorList()) {
                const auto list = iv.toTensorList();
                for (at::Tensor t : list) {
                    if (n >= max_outputs) throw std::runtime_error(std::string(name) + ": more outputs than max_outputs");
                    outputs[n++] = new ST_Tensor_{ t };
                }
            }
        }
        return n;
    ST_TRY_END
    return -1;
}

int smile_aten_call(const char *name, const char *overload, ST_AtenArgs a, ST_Tensor *outputs, int max_outputs) {
    return aten_call_impl("smile_aten_call", name, overload, a, outputs, max_outputs, false);
}

int smile_aten_call_ex(const char *name, const char *overload, ST_AtenArgs a, ST_Tensor *outputs, int max_outputs,
                       int flags) {
    return aten_call_impl("smile_aten_call_ex", name, overload, a, outputs, max_outputs, (flags & ST_ATEN_GRAD) != 0);
}

} // extern "C"


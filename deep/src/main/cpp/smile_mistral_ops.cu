/*
 * Copyright (c) 2010-2026 Haifeng Li. All rights reserved.
 *
 * Mistral 5 fused kernels; see smile_mistral_ops.h. The arithmetic follows the composed ATen chains: float32
 * operations rounded to bfloat16 where the chain stores bfloat16.
 */
#include "smile_mistral_ops.h"

#include <ATen/ATen.h>
#include <ATen/cuda/CUDAContext.h>
#include <c10/cuda/CUDAGuard.h>

#include <cstdint>
#include <cuda_bf16.h>
#include <vector>
#include <stdexcept>
#include <string>

/* smile_torch.cpp */
extern "C" void smile_torch_set_error(const char *msg);
extern "C" void smile_torch_clear_error(void);

struct ST_Tensor_ {
    at::Tensor t;
};

namespace {

constexpr int THREADS = 256;

__device__ __forceinline__ float bf(float v) { return __bfloat162float(__float2bfloat16(v)); }

__device__ __forceinline__ float sigmoidf(float v) { return 1.0f / (1.0f + expf(-v)); }

/** The sum of one value per thread over the block; {@code partial} is shared memory of one float per warp. */
__device__ __forceinline__ float block_sum(float v, float* partial) {
    for (int o = 16; o > 0; o >>= 1) v += __shfl_down_sync(0xffffffffu, v, o);
    const int warps = (blockDim.x + 31) >> 5;
    if ((threadIdx.x & 31) == 0) partial[threadIdx.x >> 5] = v;
    __syncthreads();
    float total = 0.f;
    for (int w = 0; w < warps; w++) total += partial[w];
    return total;
}

__device__ __forceinline__ float block_max(float v, float* partial) {
    for (int o = 16; o > 0; o >>= 1) v = fmaxf(v, __shfl_down_sync(0xffffffffu, v, o));
    const int warps = (blockDim.x + 31) >> 5;
    if ((threadIdx.x & 31) == 0) partial[threadIdx.x >> 5] = v;
    __syncthreads();
    float total = 0.f;
    for (int w = 0; w < warps; w++) total = fmaxf(total, partial[w]);
    return total;
}

__global__ void stream_read_kernel(const __nv_bfloat16* __restrict__ x, const float* __restrict__ factor,
                                   const __nv_bfloat16* __restrict__ w, __nv_bfloat16* __restrict__ y,
                                   int streams, int d, float eps) {
    const __nv_bfloat16* xr = x + (int64_t) blockIdx.x * streams * d;
    float ss = 0.f;
    for (int i = threadIdx.x; i < d; i += blockDim.x) {
        float m = 0.f;
        for (int s = 0; s < streams; s++) m += __bfloat162float(xr[(int64_t) s * d + i]) * factor[s];
        ss += m * m;
    }
    __shared__ float partial[THREADS / 32];
    const float r = rsqrtf(block_sum(ss, partial) / (float) d + eps);
    for (int i = threadIdx.x; i < d; i += blockDim.x) {
        float m = 0.f;
        for (int s = 0; s < streams; s++) m += __bfloat162float(xr[(int64_t) s * d + i]) * factor[s];
        y[(int64_t) blockIdx.x * d + i] = __float2bfloat16(m * r * __bfloat162float(w[i]));
    }
}

template <typename U>
__global__ void stream_write_kernel(const __nv_bfloat16* __restrict__ x, const U* __restrict__ u,
                                    const float* __restrict__ gain, const float* __restrict__ keep,
                                    __nv_bfloat16* __restrict__ y, int64_t n, int streams, int d) {
    for (int64_t i = (int64_t) blockIdx.x * blockDim.x + threadIdx.x; i < n; i += (int64_t) gridDim.x * blockDim.x) {
        const int64_t row = i / ((int64_t) streams * d);
        const int rest = (int) (i - row * streams * d);
        const int s = rest / d;
        y[i] = __float2bfloat16(__bfloat162float(x[i]) * keep[s]
                + static_cast<float>(u[row * d + rest - s * d]) * gain[s]);
    }
}

template <typename T>
__global__ void activation_kernel(const T* __restrict__ x, __nv_bfloat16* __restrict__ y, int64_t n, float clamp,
                                  float inverse) {
    for (int64_t i = (int64_t) blockIdx.x * blockDim.x + threadIdx.x; i < n; i += (int64_t) gridDim.x * blockDim.x) {
        const float v = fmaxf(tanhf(static_cast<float>(x[i]) * inverse) * clamp, 0.f);
        y[i] = __float2bfloat16(v * v);
    }
}

/* one block per (row, group of head_dim values) */
__global__ void gdp_input_kernel(const float* __restrict__ x, const float* __restrict__ conv, float* __restrict__ y,
                                 int steps, int q, int k, int normalized, int head) {
    const int row = blockIdx.x;
    const int batch = row / steps;
    const float* xr = x + ((int64_t) batch * (k - 1 + steps) + row % steps) * q;
    const int from = blockIdx.y * head;
    float ss = 0.f;
    for (int i = from + threadIdx.x; i < from + head && i < q; i += blockDim.x) {
        float v = 0.f;
        for (int j = 0; j < k; j++) v += xr[(int64_t) j * q + i] * conv[(int64_t) i * k + j];
        v = bf(v * sigmoidf(v));
        y[(int64_t) row * q + i] = v;
        ss += v * v;
    }
    if (from >= normalized) return;
    __shared__ float partial[THREADS / 32];
    const float r = rsqrtf(block_sum(ss, partial) + 1e-6f);
    for (int i = from + threadIdx.x; i < from + head; i += blockDim.x) {
        y[(int64_t) row * q + i] *= r;
    }
}

__global__ void gdp_gates_kernel(const __nv_bfloat16* __restrict__ d, const float* __restrict__ a_exp,
                                 const float* __restrict__ dt_bias, const __nv_bfloat16* __restrict__ beta,
                                 float* __restrict__ g, float* __restrict__ b, int64_t n, int heads, int updates,
                                 float lower) {
    for (int64_t i = (int64_t) blockIdx.x * blockDim.x + threadIdx.x; i < n; i += (int64_t) gridDim.x * blockDim.x) {
        const int64_t row = i / heads;
        const int h = (int) (i - row * heads);
        const float v = __bfloat162float(d[i]) + dt_bias[h];
        const float softplus = v <= 20.f ? log1pf(expf(v)) : v;
        const float rate = fmaxf(-(a_exp[h] * softplus), lower);
        for (int u = 0; u < updates; u++) {
            g[(row * updates + u) * heads + h] = u == 0 ? rate : 0.f;
            b[(row * updates + u) * heads + h] = sigmoidf(__bfloat162float(beta[i * updates + u]));
        }
    }
}

/* one block per (row, head) */
__global__ void gdp_output_kernel(const float* __restrict__ o, const __nv_bfloat16* __restrict__ gate,
                                  const __nv_bfloat16* __restrict__ w, __nv_bfloat16* __restrict__ y, int heads,
                                  int d, float eps) {
    const int64_t base = ((int64_t) blockIdx.x * heads + blockIdx.y) * d;
    float ss = 0.f;
    for (int i = threadIdx.x; i < d; i += blockDim.x) {
        const float s = __bfloat162float(gate[base + i]);
        const float v = bf(bf(o[base + i]) * bf(s * sigmoidf(s)));
        y[base + i] = __float2bfloat16(v);
        ss += v * v;
    }
    __shared__ float partial[THREADS / 32];
    const float r = rsqrtf(block_sum(ss, partial) / (float) d + eps);
    for (int i = threadIdx.x; i < d; i += blockDim.x) {
        const float v = __bfloat162float(y[base + i]);
        y[base + i] = __float2bfloat16(v * r * __bfloat162float(w[(int64_t) blockIdx.y * d + i]));
    }
}

/** The e4m3 value nearest to {@code v} (ties to even), for |v| <= 448. */
__device__ __forceinline__ float e4m3(float v) {
    const float a = fabsf(v);
    int e = (int) ((__float_as_uint(a) >> 23) & 0xff) - 127;
    if (e < -6) e = -6;
    const float step = __uint_as_float((unsigned) (e - 3 + 127) << 23);
    return copysignf(rintf(a / step) * step, v);
}

/* one block per group */
template <typename T>
__global__ void fp8_kernel(const T* __restrict__ x, float* __restrict__ q, float* __restrict__ scales,
                           __nv_bfloat16* __restrict__ back, int group) {
    const int64_t base = (int64_t) blockIdx.x * group;
    float m = 0.f;
    for (int i = threadIdx.x; i < group; i += blockDim.x) m = fmaxf(m, fabsf(static_cast<float>(x[base + i])));
    __shared__ float partial[THREADS / 32];
    m = block_max(m, partial);
    const unsigned bits = (__float_as_uint(m / 448.0f) + 0x7FFFFFu) & 0x7F800000u;
    const float scale = __uint_as_float(bits);
    const float inverse = scale == 0.f ? scale : 1.0f / scale;
    if (scales != nullptr && threadIdx.x == 0) scales[blockIdx.x] = scale;
    for (int i = threadIdx.x; i < group; i += blockDim.x) {
        const float v = e4m3(fminf(fmaxf(static_cast<float>(x[base + i]) * inverse, -448.f), 448.f));
        if (q != nullptr) {
            q[base + i] = v;
        } else {
            back[base + i] = __float2bfloat16(v * scale);
        }
    }
}

const at::Tensor& input(ST_Tensor h, const char* what, at::ScalarType type) {
    if (!h || !h->t.is_cuda() || !h->t.is_contiguous() || h->t.scalar_type() != type || h->t.numel() == 0) {
        throw std::runtime_error(std::string("smile_mistral: unsupported ") + what);
    }
    return h->t;
}

void require(bool condition, const char* what) {
    if (!condition) throw std::runtime_error(std::string("smile_mistral: unsupported shapes of ") + what);
}

void launched(const char* what) {
    const cudaError_t e = cudaGetLastError();
    if (e != cudaSuccess) throw std::runtime_error(std::string(what) + ": " + cudaGetErrorString(e));
}

unsigned grid(int64_t n) { return (unsigned) ((n + THREADS - 1) / THREADS); }

template <typename T>
T* data(const at::Tensor& t) { return reinterpret_cast<T*>(t.data_ptr()); }

at::Tensor like(const at::Tensor& t, at::IntArrayRef shape, at::ScalarType type) {
    return at::empty(shape, t.options().dtype(type));
}

}  // namespace

#define SMILE_MISTRAL_TRY try { smile_torch_clear_error();
#define SMILE_MISTRAL_CATCH(value) } catch (const std::exception& e) { smile_torch_set_error(e.what()); return value; }

extern "C" ST_Tensor smile_mistral_stream_read(ST_Tensor streams, ST_Tensor factor, ST_Tensor weight, double eps) {
    SMILE_MISTRAL_TRY
        const at::Tensor& x = input(streams, "streams", at::kBFloat16);
        const at::Tensor& f = input(factor, "factor", at::kFloat);
        const at::Tensor& w = input(weight, "weight", at::kBFloat16);
        const int s = (int) f.numel(), d = (int) w.numel();
        require(x.dim() == 2 && x.size(1) == (int64_t) s * d, "streams");
        c10::cuda::CUDAGuard guard(x.get_device());
        at::Tensor out = like(x, {x.size(0), d}, at::kBFloat16);
        stream_read_kernel<<<(unsigned) x.size(0), THREADS, 0, at::cuda::getCurrentCUDAStream()>>>(
                data<const __nv_bfloat16>(x), data<const float>(f), data<const __nv_bfloat16>(w),
                data<__nv_bfloat16>(out), s, d, (float) eps);
        launched("smile_mistral_stream_read");
        return new ST_Tensor_{ out };
    SMILE_MISTRAL_CATCH(nullptr)
}

extern "C" ST_Tensor smile_mistral_stream_write(ST_Tensor streams, ST_Tensor update, ST_Tensor gain, ST_Tensor keep) {
    SMILE_MISTRAL_TRY
        const at::Tensor& x = input(streams, "streams", at::kBFloat16);
        const at::Tensor& g = input(gain, "gain", at::kFloat);
        const at::Tensor& k = input(keep, "keep", at::kFloat);
        const bool f32 = update && update->t.scalar_type() == at::kFloat;
        const at::Tensor& u = input(update, "update", f32 ? at::kFloat : at::kBFloat16);
        const int s = (int) g.numel();
        require(x.dim() == 2 && u.dim() == 2 && k.numel() == s && u.size(0) == x.size(0) && x.size(1) == s * u.size(1),
                "stream write");
        c10::cuda::CUDAGuard guard(x.get_device());
        at::Tensor out = at::empty_like(x);
        const int d = (int) u.size(1);
        auto st = at::cuda::getCurrentCUDAStream();
        if (f32) {
            stream_write_kernel<float><<<grid(x.numel()), THREADS, 0, st>>>(data<const __nv_bfloat16>(x),
                    data<const float>(u), data<const float>(g), data<const float>(k), data<__nv_bfloat16>(out),
                    x.numel(), s, d);
        } else {
            stream_write_kernel<__nv_bfloat16><<<grid(x.numel()), THREADS, 0, st>>>(data<const __nv_bfloat16>(x),
                    data<const __nv_bfloat16>(u), data<const float>(g), data<const float>(k),
                    data<__nv_bfloat16>(out), x.numel(), s, d);
        }
        launched("smile_mistral_stream_write");
        return new ST_Tensor_{ out };
    SMILE_MISTRAL_CATCH(nullptr)
}

extern "C" ST_Tensor smile_mistral_activation(ST_Tensor in, double clamp) {
    SMILE_MISTRAL_TRY
        const bool f32 = in && in->t.scalar_type() == at::kFloat;
        const at::Tensor& x = input(in, "x", f32 ? at::kFloat : at::kBFloat16);
        c10::cuda::CUDAGuard guard(x.get_device());
        at::Tensor out = like(x, x.sizes(), at::kBFloat16);
        const float c = (float) clamp, inverse = (float) (1.0 / clamp);
        auto st = at::cuda::getCurrentCUDAStream();
        if (f32) {
            activation_kernel<float><<<grid(x.numel()), THREADS, 0, st>>>(data<const float>(x),
                    data<__nv_bfloat16>(out), x.numel(), c, inverse);
        } else {
            activation_kernel<__nv_bfloat16><<<grid(x.numel()), THREADS, 0, st>>>(data<const __nv_bfloat16>(x),
                    data<__nv_bfloat16>(out), x.numel(), c, inverse);
        }
        launched("smile_mistral_activation");
        return new ST_Tensor_{ out };
    SMILE_MISTRAL_CATCH(nullptr)
}

extern "C" ST_Tensor smile_mistral_gdp_input(ST_Tensor extended, ST_Tensor conv, long long normalized, int head) {
    SMILE_MISTRAL_TRY
        const at::Tensor& x = input(extended, "extended", at::kFloat);
        const at::Tensor& c = input(conv, "conv", at::kFloat);
        require(x.dim() == 3 && c.dim() == 2 && c.size(0) == x.size(2) && x.size(1) >= c.size(1) && head > 0
                && head <= 1024 && normalized % head == 0 && normalized <= x.size(2), "linear attention input");
        c10::cuda::CUDAGuard guard(x.get_device());
        const int k = (int) c.size(1), q = (int) x.size(2);
        const int steps = (int) x.size(1) - (k - 1);
        const int64_t rows = x.size(0) * steps;
        at::Tensor out = like(x, {rows, q}, at::kFloat);
        const dim3 blocks((unsigned) rows, (unsigned) ((q + head - 1) / head));
        gdp_input_kernel<<<blocks, head < THREADS ? head : THREADS, 0, at::cuda::getCurrentCUDAStream()>>>(
                data<const float>(x), data<const float>(c), data<float>(out), steps, q, k, (int) normalized, head);
        launched("smile_mistral_gdp_input");
        return new ST_Tensor_{ out };
    SMILE_MISTRAL_CATCH(nullptr)
}

extern "C" int smile_mistral_gdp_gates(ST_Tensor d, ST_Tensor a_exp, ST_Tensor dt_bias, ST_Tensor beta, double lower,
                                       int updates, ST_Tensor *out) {
    SMILE_MISTRAL_TRY
        const at::Tensor& x = input(d, "d", at::kBFloat16);
        const at::Tensor& a = input(a_exp, "a_exp", at::kFloat);
        const at::Tensor& t = input(dt_bias, "dt_bias", at::kFloat);
        const at::Tensor& b = input(beta, "beta", at::kBFloat16);
        const int heads = (int) a.numel();
        require(x.dim() == 2 && x.size(1) == heads && t.numel() == heads && b.dim() == 2 && b.size(0) == x.size(0)
                && b.size(1) == (int64_t) heads * updates, "gates");
        c10::cuda::CUDAGuard guard(x.get_device());
        at::Tensor g = like(x, {x.size(0), updates, heads}, at::kFloat);
        at::Tensor s = like(x, {x.size(0), updates, heads}, at::kFloat);
        gdp_gates_kernel<<<grid(x.numel()), THREADS, 0, at::cuda::getCurrentCUDAStream()>>>(
                data<const __nv_bfloat16>(x), data<const float>(a), data<const float>(t),
                data<const __nv_bfloat16>(b), data<float>(g), data<float>(s), x.numel(), heads, updates,
                (float) lower);
        launched("smile_mistral_gdp_gates");
        out[0] = new ST_Tensor_{ g };
        out[1] = new ST_Tensor_{ s };
        return 0;
    SMILE_MISTRAL_CATCH(-1)
}

extern "C" ST_Tensor smile_mistral_gdp_output(ST_Tensor o, ST_Tensor gate, ST_Tensor weight, double eps) {
    SMILE_MISTRAL_TRY
        const at::Tensor& x = input(o, "o", at::kFloat);
        const at::Tensor& z = input(gate, "gate", at::kBFloat16);
        const at::Tensor& w = input(weight, "weight", at::kBFloat16);
        require(x.dim() == 3 && z.numel() == x.numel() && w.numel() == x.size(1) * x.size(2), "linear attention output");
        c10::cuda::CUDAGuard guard(x.get_device());
        const int heads = (int) x.size(1), d = (int) x.size(2);
        at::Tensor out = like(x, {x.size(0), (int64_t) heads * d}, at::kBFloat16);
        const dim3 blocks((unsigned) x.size(0), (unsigned) heads);
        gdp_output_kernel<<<blocks, d < THREADS ? d : THREADS, 0, at::cuda::getCurrentCUDAStream()>>>(
                data<const float>(x), data<const __nv_bfloat16>(z), data<const __nv_bfloat16>(w),
                data<__nv_bfloat16>(out), heads, d, (float) eps);
        launched("smile_mistral_gdp_output");
        return new ST_Tensor_{ out };
    SMILE_MISTRAL_CATCH(nullptr)
}

extern "C" int smile_mistral_fp8(ST_Tensor in, int group, int out_scales, ST_Tensor *out) {
    SMILE_MISTRAL_TRY
        const bool f32 = in && in->t.scalar_type() == at::kFloat;
        const at::Tensor& x = input(in, "x", f32 ? at::kFloat : at::kBFloat16);
        require(group > 0 && x.dim() >= 1 && x.size(-1) % group == 0, "fp8 quantization");
        c10::cuda::CUDAGuard guard(x.get_device());
        const int64_t groups = x.numel() / group;
        at::Tensor q = like(x, x.sizes(), out_scales ? at::kFloat : at::kBFloat16);
        at::Tensor s;
        if (out_scales) {
            std::vector<int64_t> shape = x.sizes().vec();
            shape.back() /= group;
            s = like(x, shape, at::kFloat);
        }
        float* qp = out_scales ? data<float>(q) : nullptr;
        float* sp = out_scales ? data<float>(s) : nullptr;
        __nv_bfloat16* bp = out_scales ? nullptr : data<__nv_bfloat16>(q);
        const int threads = group < THREADS ? group : THREADS;
        auto st = at::cuda::getCurrentCUDAStream();
        if (f32) {
            fp8_kernel<float><<<(unsigned) groups, threads, 0, st>>>(data<const float>(x), qp, sp, bp, group);
        } else {
            fp8_kernel<__nv_bfloat16><<<(unsigned) groups, threads, 0, st>>>(data<const __nv_bfloat16>(x), qp, sp,
                    bp, group);
        }
        launched("smile_mistral_fp8");
        out[0] = new ST_Tensor_{ q };
        if (out_scales) out[1] = new ST_Tensor_{ s };
        return 0;
    SMILE_MISTRAL_CATCH(-1)
}

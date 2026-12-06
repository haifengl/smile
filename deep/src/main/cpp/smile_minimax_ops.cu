/*
 * Copyright (c) 2010-2026 Haifeng Li. All rights reserved.
 *
 * Fused decode-path kernels; see smile_minimax_ops.h.
 */
#include "smile_minimax_ops.h"

#include <ATen/ATen.h>
#include <ATen/cuda/CUDAContext.h>
#include <c10/cuda/CUDAGuard.h>
#include <torch/torch.h>

#include <algorithm>
#include <cfloat>
#include <cstdlib>
#include <cstring>
#include <cuda_bf16.h>
#include <string>

/* smile_torch.cpp */
extern "C" void smile_torch_set_error(const char *msg);
extern "C" void smile_torch_clear_error(void);

struct ST_Tensor_ {
    at::Tensor t;
};

namespace {

void set_err(const std::string& msg) { smile_torch_set_error(msg.c_str()); }

__device__ __forceinline__ float warp_sum(float v) {
    for (int o = 16; o > 0; o >>= 1) v += __shfl_xor_sync(0xffffffffu, v, o);
    return v;
}

/** Rounds a float to the storage type and back, mimicking an eager op that materialises T. */
template <typename T>
__device__ __forceinline__ float round_to(float v) { return static_cast<float>(static_cast<T>(v)); }

/** Gemma scale (1 + w) as the eager path computes it: w cast to T, +1, rounded to T. */
template <typename T>
__device__ __forceinline__ float gemma_scale(const T* w, int i) {
    return round_to<T>(static_cast<float>(w[i]) + 1.0f);
}

// ---------------------------------------------------------------- RMSNorm

template <typename T>
__global__ void gemma_rms_norm_kernel(const T* __restrict__ x, const T* __restrict__ w, T* __restrict__ y,
                                      int d, float eps) {
    const T* xr = x + (int64_t) blockIdx.x * d;
    T* yr = y + (int64_t) blockIdx.x * d;
    float ss = 0.f;
    for (int i = threadIdx.x; i < d; i += blockDim.x) {
        float v = static_cast<float>(xr[i]);
        ss += v * v;
    }
    __shared__ float partial[32];
    ss = warp_sum(ss);
    if ((threadIdx.x & 31) == 0) partial[threadIdx.x >> 5] = ss;
    __syncthreads();
    if (threadIdx.x < 32) {
        float v = threadIdx.x < (blockDim.x >> 5) ? partial[threadIdx.x] : 0.f;
        v = warp_sum(v);
        if (threadIdx.x == 0) partial[0] = v;
    }
    __syncthreads();
    const float rstd = rsqrtf(partial[0] / (float) d + eps);
    for (int i = threadIdx.x; i < d; i += blockDim.x) {
        yr[i] = static_cast<T>(static_cast<float>(xr[i]) * rstd * gemma_scale<T>(w, i));
    }
}


// ---------------------------------------------------------------- residual add + RMSNorm, SwiGLU

/** sum = x + r (rounded to T like the eager add), y = gemma_rms_norm(sum). One row per block. */
template <typename T>
__global__ void add_gemma_rms_norm_kernel(const T* __restrict__ x, const T* __restrict__ r, const T* __restrict__ w,
                                          T* __restrict__ sum, T* __restrict__ y, int d, float eps) {
    const int64_t off = (int64_t) blockIdx.x * d;
    float ss = 0.f;
    for (int i = threadIdx.x; i < d; i += blockDim.x) {
        const T t = static_cast<T>(static_cast<float>(x[off + i]) + static_cast<float>(r[off + i]));
        sum[off + i] = t;
        const float v = static_cast<float>(t);
        ss += v * v;
    }
    __shared__ float partial[32];
    ss = warp_sum(ss);
    if ((threadIdx.x & 31) == 0) partial[threadIdx.x >> 5] = ss;
    __syncthreads();
    if (threadIdx.x < 32) {
        float v = threadIdx.x < (blockDim.x >> 5) ? partial[threadIdx.x] : 0.f;
        v = warp_sum(v);
        if (threadIdx.x == 0) partial[0] = v;
    }
    __syncthreads();
    const float rstd = rsqrtf(partial[0] / (float) d + eps);
    for (int i = threadIdx.x; i < d; i += blockDim.x) {
        y[off + i] = static_cast<T>(static_cast<float>(sum[off + i]) * rstd * gemma_scale<T>(w, i));
    }
}


/**
 * Row-per-block RMSNorm with 16-byte vector accesses and the whole row held in registers: one read of x (and r), one
 * block reduction, one write. d must be a multiple of the vector width and at most 1024 * width. ADD fuses the residual
 * add (the rounded sum is also written to sum_out).
 */
template <typename T, bool ADD>
__global__ void rms_norm_vec_kernel(const T* __restrict__ x, const T* __restrict__ r, const T* __restrict__ w,
                                    T* __restrict__ sum_out, T* __restrict__ y, int d, float eps) {
    constexpr int VEC = 16 / sizeof(T);
    const int nvec = d / VEC;
    const int tid = threadIdx.x;
    const int64_t row = (int64_t) blockIdx.x * d;
    float v[VEC];
    float ss = 0.f;
    const bool active = tid < nvec;
    if (active) {
        union { uint4 u; T t[VEC]; } xv;
        xv.u = *reinterpret_cast<const uint4*>(x + row + (int64_t) tid * VEC);
        if (ADD) {
            union { uint4 u; T t[VEC]; } rv, sv;
            rv.u = *reinterpret_cast<const uint4*>(r + row + (int64_t) tid * VEC);
            #pragma unroll
            for (int i = 0; i < VEC; ++i) {
                sv.t[i] = static_cast<T>(static_cast<float>(xv.t[i]) + static_cast<float>(rv.t[i]));
                v[i] = static_cast<float>(sv.t[i]);
            }
            *reinterpret_cast<uint4*>(sum_out + row + (int64_t) tid * VEC) = sv.u;
        } else {
            #pragma unroll
            for (int i = 0; i < VEC; ++i) v[i] = static_cast<float>(xv.t[i]);
        }
        #pragma unroll
        for (int i = 0; i < VEC; ++i) ss += v[i] * v[i];
    }
    __shared__ float partial[32];
    ss = warp_sum(ss);
    if ((tid & 31) == 0) partial[tid >> 5] = ss;
    __syncthreads();
    float tot = (tid & 31) < (blockDim.x >> 5) ? partial[tid & 31] : 0.f;
    tot = warp_sum(tot);  // every warp reduces the per-warp partials itself: no second sync needed
    const float rstd = rsqrtf(tot / (float) d + eps);
    if (active) {
        union { uint4 u; T t[VEC]; } wv, yv;
        wv.u = *reinterpret_cast<const uint4*>(w + (int64_t) tid * VEC);
        #pragma unroll
        for (int i = 0; i < VEC; ++i) {
            yv.t[i] = static_cast<T>(v[i] * rstd * round_to<T>(static_cast<float>(wv.t[i]) + 1.0f));
        }
        *reinterpret_cast<uint4*>(y + row + (int64_t) tid * VEC) = yv.u;
    }
}

/** out = silu(gate) * up in float with one rounding. */
template <typename T>
__global__ void silu_mul_kernel(const T* __restrict__ gate, const T* __restrict__ up, T* __restrict__ out, int64_t n) {
    const int64_t i = (int64_t) blockIdx.x * blockDim.x + threadIdx.x;
    if (i >= n) return;
    const float g = static_cast<float>(gate[i]);
    out[i] = static_cast<T>(g / (1.f + expf(-g)) * static_cast<float>(up[i]));
}


// ---------------------------------------------------------------- two small GEMVs, gate multiply, KV write

/** oa = x . wa^T and ob = x . wb^T for a handful of rows (B <= MAXB), bf16 in/out, fp32 accumulation. One block per output column. */
template <int MAXB>
__global__ void gemv2_bf16_kernel(const __nv_bfloat16* __restrict__ x, const __nv_bfloat16* __restrict__ wa,
                                  const __nv_bfloat16* __restrict__ wb, __nv_bfloat16* __restrict__ oa,
                                  __nv_bfloat16* __restrict__ ob, int B, int N, int K) {
    const int col = blockIdx.x;
    const bool second = col >= N;
    const int n = second ? col - N : col;
    const __nv_bfloat16* w = (second ? wb : wa) + (int64_t) n * K;
    float acc[MAXB];
    #pragma unroll
    for (int b = 0; b < MAXB; ++b) acc[b] = 0.f;
    for (int k = threadIdx.x * 8; k < K; k += blockDim.x * 8) {
        union { uint4 u; __nv_bfloat16 t[8]; } wv;
        wv.u = *reinterpret_cast<const uint4*>(w + k);
        #pragma unroll
        for (int b = 0; b < MAXB; ++b) {
            if (b < B) {
                union { uint4 u; __nv_bfloat16 t[8]; } xv;
                xv.u = *reinterpret_cast<const uint4*>(x + (int64_t) b * K + k);
                #pragma unroll
                for (int i = 0; i < 8; ++i) acc[b] += __bfloat162float(wv.t[i]) * __bfloat162float(xv.t[i]);
            }
        }
    }
    __shared__ float partial[MAXB][32];
    const int warp = threadIdx.x >> 5;
    #pragma unroll
    for (int b = 0; b < MAXB; ++b) {
        float v = warp_sum(acc[b]);
        if ((threadIdx.x & 31) == 0) partial[b][warp] = v;
    }
    __syncthreads();
    if (threadIdx.x < B) {
        float v = 0.f;
        for (int wi = 0; wi < (int) (blockDim.x >> 5); ++wi) v += partial[threadIdx.x][wi];
        (second ? ob : oa)[(int64_t) threadIdx.x * N + n] = __float2bfloat16(v);
    }
}

/** out = attn * sigmoid(gate), both rounded to T like the two eager ops; gate has a row (token) and head stride. */
template <typename T>
__global__ void sigmoid_gate_mul_kernel(const T* __restrict__ attn, const T* __restrict__ gate, T* __restrict__ out,
                                        int64_t tokens, int heads, int d, int64_t g_row, int64_t g_hs) {
    const int64_t n = tokens * heads * d;
    for (int64_t i = (int64_t) blockIdx.x * blockDim.x + threadIdx.x; i < n; i += (int64_t) gridDim.x * blockDim.x) {
        const int dd = (int) (i % d);
        const int64_t th = i / d;
        const int h = (int) (th % heads);
        const int64_t t = th / heads;
        const float g = static_cast<float>(gate[t * g_row + (int64_t) h * g_hs + dd]);
        const float sg = round_to<T>(1.f / (1.f + expf(-g)));
        out[i] = static_cast<T>(static_cast<float>(attn[i]) * sg);
    }
}

/** Copies row t of k and v (row_vec 16-byte vectors) into slot slots[t] of the layer's K and V caches. */
__global__ void kv_write_kernel(const uint4* __restrict__ k, const uint4* __restrict__ v, uint4* __restrict__ kc,
                                uint4* __restrict__ vc, const int64_t* __restrict__ slots, int row_vec) {
    const int64_t t = blockIdx.x;
    const int64_t dst = slots[t] * (int64_t) row_vec;
    for (int i = threadIdx.x + blockIdx.y * blockDim.x; i < row_vec; i += blockDim.x * gridDim.y) {
        kc[dst + i] = k[t * row_vec + i];
        vc[dst + i] = v[t * row_vec + i];
    }
}

// ---------------------------------------------------------------- QK norm + RoPE

template <typename T>
__global__ void qk_norm_rope_kernel(const T* __restrict__ q, const T* __restrict__ k,
                                    const T* __restrict__ qw, const T* __restrict__ kw,
                                    const void* __restrict__ cos, const void* __restrict__ sin, int cos_is_float,
                                    T* __restrict__ qo, T* __restrict__ ko, int64_t q_row, int64_t k_row,
                                    int64_t q_hs, int64_t k_hs, int64_t tokens, int hq, int hk, int d, int rot, int cos_rows, float eps) {
    extern __shared__ float smem[];
    const int warp = threadIdx.x >> 5;
    const int lane = threadIdx.x & 31;
    const int64_t item = (int64_t) blockIdx.x * (blockDim.x >> 5) + warp;
    const int heads = hq + hk;
    if (item >= tokens * heads) return;
    float* s = smem + warp * d;

    const int64_t t = item / heads;
    const int h = (int) (item % heads);
    const bool is_q = h < hq;
    const int64_t off = is_q ? (t * hq + h) * (int64_t) d : (t * hk + (h - hq)) * (int64_t) d;
    const T* src = is_q ? q + t * q_row + (int64_t) h * q_hs : k + t * k_row + (int64_t)(h - hq) * k_hs;
    T* dst = (is_q ? qo : ko) + off;
    const T* w = is_q ? qw : kw;

    float ss = 0.f;
    for (int i = lane; i < d; i += 32) {
        float v = static_cast<float>(src[i]);
        s[i] = v;
        ss += v * v;
    }
    ss = warp_sum(ss);
    const float rstd = rsqrtf(ss / (float) d + eps);
    for (int i = lane; i < d; i += 32) {
        s[i] = round_to<T>(s[i] * rstd * gemma_scale<T>(w, i));
    }
    __syncwarp();

    const int64_t row = (t % cos_rows) * (int64_t) rot;
    const int half = rot / 2;
    for (int i = lane; i < d; i += 32) {
        float out = s[i];
        if (i < rot) {
            float c, sn;
            if (cos_is_float) {
                c = ((const float*) cos)[row + i];
                sn = ((const float*) sin)[row + i];
            } else {
                c = static_cast<float>(((const T*) cos)[row + i]);
                sn = static_cast<float>(((const T*) sin)[row + i]);
            }
            float rotated = i < half ? -s[i + half] : s[i - half];
            out = s[i] * c + rotated * sn;
        }
        dst[i] = static_cast<T>(out);
    }
}

// ---------------------------------------------------------------- swigluoai

template <typename T>
__global__ void swiglu_oai_kernel(const T* __restrict__ gate, const T* __restrict__ up, T* __restrict__ out,
                                  int64_t rows, int inter, int64_t gate_stride, int64_t up_stride,
                                  float alpha, float limit) {
    const int64_t n = rows * inter;
    for (int64_t idx = (int64_t) blockIdx.x * blockDim.x + threadIdx.x; idx < n;
         idx += (int64_t) gridDim.x * blockDim.x) {
        const int64_t r = idx / inter;
        const int c = (int) (idx % inter);
        float g = static_cast<float>(gate[r * gate_stride + c]);
        float u = static_cast<float>(up[r * up_stride + c]);
        g = fminf(g, limit);
        u = fminf(fmaxf(u, -limit), limit);
        const float glu = g / (1.0f + __expf(-alpha * g));
        out[idx] = static_cast<T>(glu * (u + 1.0f));
    }
}

// ---------------------------------------------------------------- MoE routing

constexpr int kMaxPerLane = 32;  // E <= 1024

__global__ void moe_route_kernel(const float* __restrict__ logits, const float* __restrict__ bias,
                                 int32_t* __restrict__ ids, float* __restrict__ weights,
                                 int tokens, int experts, int top_k, float scale) {
    const int lane = threadIdx.x & 31;
    const int token = blockIdx.x * (blockDim.x >> 5) + (threadIdx.x >> 5);
    if (token >= tokens) return;
    const int per_lane = experts / 32;
    float score[kMaxPerLane];
    float sel[kMaxPerLane];
    for (int j = 0; j < per_lane; j++) {
        const int e = lane + 32 * j;
        score[j] = 1.0f / (1.0f + __expf(-logits[(int64_t) token * experts + e]));
        sel[j] = score[j] + bias[e];
    }
    float picked_score[16];
    int picked_id[16];
    float total = 0.f;
    for (int r = 0; r < top_k; r++) {
        float best = -FLT_MAX;
        int best_e = 0x7fffffff;
        for (int j = 0; j < per_lane; j++) {
            if (sel[j] > best) {
                best = sel[j];
                best_e = lane + 32 * j;
            }
        }
        for (int o = 16; o > 0; o >>= 1) {
            float ov = __shfl_xor_sync(0xffffffffu, best, o);
            int oe = __shfl_xor_sync(0xffffffffu, best_e, o);
            if (ov > best || (ov == best && oe < best_e)) {
                best = ov;
                best_e = oe;
            }
        }
        // the owner lane reads its unbiased score and retires the expert
        float s = 0.f;
        if ((best_e & 31) == lane) {
            const int j = best_e >> 5;
            for (int jj = 0; jj < per_lane; jj++) {
                if (jj == j) {
                    s = score[jj];
                    sel[jj] = -FLT_MAX;
                }
            }
        }
        s = __shfl_sync(0xffffffffu, s, best_e & 31);
        picked_score[r] = s;
        picked_id[r] = best_e;
        total += s;
    }
    if (lane == 0) {
        for (int r = 0; r < top_k; r++) {
            ids[(int64_t) token * top_k + r] = picked_id[r];
            weights[(int64_t) token * top_k + r] = picked_score[r] / total * scale;
        }
    }
}


// ---------------------------------------------------------------- MSA decode block scoring

constexpr int kMsaMaxGroups = 8;
constexpr int kMsaMaxBlocks = 8192;
constexpr int kMaxGridY = 60000;   // gridDim.y / z limit is 65535

/** Block-max of the raw index dot products. Grid (numBlocks, B); one CTA scores one 128-key block for all groups. */
template <typename T>
__global__ void msa_block_score_kernel(const T* __restrict__ q, const T* __restrict__ cache,
                                       const int64_t* __restrict__ slots, const int* __restrict__ positions,
                                       float* __restrict__ scores, int groups, int d, int length, int block_size,
                                       int num_blocks, int seqlen, int t0) {
    const int blk = blockIdx.x;
    const int t = t0 + blockIdx.y;               // query token; row b = t / seqlen, position = start + t % seqlen
    const int b = t / seqlen;
    const int pos = positions[b] + t % seqlen;
    const int first = blk * block_size;
    const int warp = threadIdx.x >> 5;
    const int lane = threadIdx.x & 31;
    const int warps = blockDim.x >> 5;
    float* out = scores + ((int64_t) t * groups) * num_blocks + blk;
    if (first > pos) {
        if (threadIdx.x < groups) out[(int64_t) threadIdx.x * num_blocks] = -INFINITY;
        return;
    }
    extern __shared__ float smem[];
    float* qs = smem;                      // [groups * d]
    float* red = smem + groups * d;        // [warps * groups]
    for (int i = threadIdx.x; i < groups * d; i += blockDim.x) {
        qs[i] = static_cast<float>(q[(int64_t) t * groups * d + i]);
    }
    __syncthreads();
    float best[kMsaMaxGroups];
    for (int g = 0; g < groups; g++) best[g] = -INFINITY;
    const int last = min(min(first + block_size, length) - 1, pos);
    for (int l = first + warp; l <= last; l += warps) {
        const T* k = cache + slots[(int64_t) b * length + l] * (int64_t) d;
        float part[kMsaMaxGroups];
        for (int g = 0; g < groups; g++) part[g] = 0.f;
        for (int e = lane; e < d; e += 32) {
            const float kv = static_cast<float>(k[e]);
            for (int g = 0; g < groups; g++) part[g] += qs[g * d + e] * kv;
        }
        for (int g = 0; g < groups; g++) best[g] = fmaxf(best[g], warp_sum(part[g]));
    }
    if (lane == 0) {
        for (int g = 0; g < groups; g++) red[warp * groups + g] = best[g];
    }
    __syncthreads();
    if (threadIdx.x < groups) {
        float m = -INFINITY;
        for (int w = 0; w < warps; w++) m = fmaxf(m, red[w * groups + threadIdx.x]);
        out[(int64_t) threadIdx.x * num_blocks] = m;
    }
}

/** Picks the top-k visible blocks per (row, group) and writes the additive mask [B, G, 1, L]. Grid (G, B). */
template <typename T>
__global__ void msa_select_mask_kernel(const float* __restrict__ scores, const int* __restrict__ positions,
                                       T* __restrict__ mask, int* __restrict__ sel, int groups, int length,
                                       int block_size, int num_blocks, int topk, int init_blocks,
                                       int local_blocks, int seqlen, int t0) {
    const int g = blockIdx.x;
    const int t = t0 + blockIdx.y;
    const int b = t / seqlen;
    const int pos = positions[b] + t % seqlen;
    const int visible = pos / block_size + 1;
    const int local_start = max(0, visible - local_blocks);
    extern __shared__ float smem[];
    float* s = smem;                                              // [num_blocks]
    unsigned char* chosen = reinterpret_cast<unsigned char*>(s + num_blocks);
    __shared__ float red_v[32];
    __shared__ int red_i[32];
    const float* src = scores + ((int64_t) t * groups + g) * num_blocks;
    for (int i = threadIdx.x; i < num_blocks; i += blockDim.x) {
        float v = -INFINITY;
        if (i < visible) {
            v = src[i];
            if (i >= local_start) v = 1e29f;
            if (i < init_blocks) v = 1e30f;
        }
        s[i] = v;
        chosen[i] = 0;
    }
    int* sel_row = sel != nullptr ? sel + ((int64_t) t * groups + g) * topk : nullptr;
    for (int r = threadIdx.x; sel_row != nullptr && r < topk; r += blockDim.x) sel_row[r] = -1;
    __syncthreads();
    const int warps = blockDim.x >> 5;
    const int k2 = min(topk, num_blocks);
    for (int r = 0; r < k2; r++) {
        float best = -INFINITY;
        int bi = 0x7fffffff;
        for (int i = threadIdx.x; i < num_blocks; i += blockDim.x) {
            if (s[i] > best) {
                best = s[i];
                bi = i;
            }
        }
        for (int o = 16; o > 0; o >>= 1) {
            float ov = __shfl_xor_sync(0xffffffffu, best, o);
            int oi = __shfl_xor_sync(0xffffffffu, bi, o);
            if (ov > best || (ov == best && oi < bi)) {
                best = ov;
                bi = oi;
            }
        }
        if ((threadIdx.x & 31) == 0) {
            red_v[threadIdx.x >> 5] = best;
            red_i[threadIdx.x >> 5] = bi;
        }
        __syncthreads();
        if (threadIdx.x == 0) {
            float fb = red_v[0];
            int fi = red_i[0];
            for (int w = 1; w < warps; w++) {
                if (red_v[w] > fb || (red_v[w] == fb && red_i[w] < fi)) {
                    fb = red_v[w];
                    fi = red_i[w];
                }
            }
            if (fb > -1e38f) {
                chosen[fi] = 1;
                if (sel_row != nullptr) sel_row[r] = fi;
                s[fi] = -INFINITY;
            }
        }
        __syncthreads();
    }
    if (mask == nullptr) return;
    T* dst = mask + ((int64_t) t * groups + g) * length;   // mask output is decode-only: t == b
    const T zero = static_cast<T>(0.f);
    const T neg_inf = static_cast<T>(-INFINITY);
    for (int l = threadIdx.x; l < length; l += blockDim.x) {
        dst[l] = (l <= pos && chosen[l / block_size]) ? zero : neg_inf;
    }
}

// ---------------------------------------------------------------- block-sparse decode attention

constexpr int kSdBlock = 128;                    // keys per block
constexpr int kSdDim = 128;                      // head dim
constexpr int kSdRowWords = kSdDim / 2 + 1;      // 65 words per smem row: conflict-free column reads
// Query heads per KV group: 16 on one device, 8 when the 64 heads are split over 8 tensor-parallel ranks.
constexpr size_t sd_smem(int rep) { return (size_t) rep * kSdDim * 4 * 2 + (size_t) kSdBlock * kSdRowWords * 4; }

__device__ __forceinline__ void bf16x2_to_float(uint32_t w, float& lo, float& hi) {
    lo = __uint_as_float(w << 16);
    hi = __uint_as_float(w & 0xffff0000u);
}

/**
 * Attention of the kSdRep (16 or 8) query heads of one KV group over one selected 128-key block, in fp32.
 * Writes the block's partial softmax state: max m, sum l and the unnormalised output o per head.
 * Grid (topk, kv_heads, batch), 256 threads.
 */
template <int kSdRep>
__global__ void sparse_decode_partial_kernel(const at::BFloat16* __restrict__ q, const at::BFloat16* __restrict__ kc,
                                             const at::BFloat16* __restrict__ vc, const int64_t* __restrict__ slots,
                                             const int* __restrict__ positions, const int* __restrict__ sel,
                                             float* __restrict__ part_o, float* __restrict__ part_m,
                                             float* __restrict__ part_l, int heads, int kv_heads, int length,
                                             int topk, float scale, int seqlen, int t0) {
    extern __shared__ __align__(16) unsigned char smem_raw[];
    float* qs = reinterpret_cast<float*>(smem_raw);                 // [16][128], pre-scaled
    float* ps = qs + kSdRep * kSdDim;                                // [16][128] scores then probabilities
    uint32_t* kv = reinterpret_cast<uint32_t*>(ps + kSdRep * kSdDim);  // [128][65] words of bf16 pairs
    const int j = blockIdx.x;
    const int g = blockIdx.y;
    const int tl = blockIdx.z;                    // token within this launch (partial buffers are chunk-local)
    const int t = t0 + tl;                        // global query token
    const int b = t / seqlen;
    const int tid = threadIdx.x;
    const int64_t base = ((int64_t) tl * kv_heads + g) * topk + j;
    const int blk = sel[((int64_t) t * kv_heads + g) * topk + j];
    float* m_out = part_m + base * kSdRep;
    float* l_out = part_l + base * kSdRep;
    if (blk < 0) {
        if (tid < kSdRep) {
            m_out[tid] = -INFINITY;
            l_out[tid] = 0.f;
        }
        return;
    }
    const int pos = positions[b] + t % seqlen;
    const int first = blk * kSdBlock;

    const at::BFloat16* qh = q + ((int64_t) t * heads + (int64_t) g * kSdRep) * kSdDim;
    for (int i = tid; i < kSdRep * kSdDim; i += 256) qs[i] = static_cast<float>(qh[i]) * scale;

    auto load_tile = [&](const at::BFloat16* cache) {
        for (int i = tid; i < kSdBlock * (kSdDim / 2); i += 256) {
            const int r = i >> 6;
            const int c = i & 63;
            const int key = first + r;
            uint32_t w = 0;
            if (key < length && key <= pos) {
                const int64_t slot = slots[(int64_t) b * length + key];
                w = reinterpret_cast<const uint32_t*>(cache + (slot * kv_heads + g) * kSdDim)[c];
            }
            kv[r * kSdRowWords + c] = w;
        }
    };
    load_tile(kc);
    __syncthreads();

    {   // scores: thread = (key, half of the heads)
        constexpr int kHalf = kSdRep / 2;
        const int key = tid & (kSdBlock - 1);
        const int h0 = (tid >> 7) * kHalf;
        float acc[kHalf];
        for (int h = 0; h < kHalf; h++) acc[h] = 0.f;
        for (int c = 0; c < kSdDim / 2; c++) {
            float k0, k1;
            bf16x2_to_float(kv[key * kSdRowWords + c], k0, k1);
            for (int h = 0; h < kHalf; h++) {
                acc[h] += qs[(h0 + h) * kSdDim + 2 * c] * k0 + qs[(h0 + h) * kSdDim + 2 * c + 1] * k1;
            }
        }
        const bool valid = first + key < length && first + key <= pos;
        for (int h = 0; h < kHalf; h++) ps[(h0 + h) * kSdBlock + key] = valid ? acc[h] : -INFINITY;
    }
    __syncthreads();
    load_tile(vc);   // K is no longer needed
    if ((tid >> 4) < kSdRep) {   // softmax numerators: 16 lanes per head (whole warps drop out when kSdRep < 16)
        const int h = tid >> 4;
        const int sub = tid & 15;
        float mx = -INFINITY;
        for (int i = 0; i < kSdBlock / 16; i++) mx = fmaxf(mx, ps[h * kSdBlock + sub + 16 * i]);
        for (int o = 8; o > 0; o >>= 1) mx = fmaxf(mx, __shfl_xor_sync(0xffffffffu, mx, o, 16));
        float sum = 0.f;
        for (int i = 0; i < kSdBlock / 16; i++) {
            const int idx = h * kSdBlock + sub + 16 * i;
            const float p = mx == -INFINITY ? 0.f : __expf(ps[idx] - mx);
            ps[idx] = p;
            sum += p;
        }
        for (int o = 8; o > 0; o >>= 1) sum += __shfl_xor_sync(0xffffffffu, sum, o, 16);
        if (sub == 0) {
            m_out[h] = mx;
            l_out[h] = sum;
        }
    }
    __syncthreads();
    {   // o = p @ V: thread = (column pair, kSdRep / 4 heads)
        constexpr int kQuarter = kSdRep / 4;
        const int dp = tid & 63;
        const int h0 = (tid >> 6) * kQuarter;
        float acc[kQuarter][2];
        for (int h = 0; h < kQuarter; h++) acc[h][0] = acc[h][1] = 0.f;
        for (int key = 0; key < kSdBlock; key++) {
            float v0, v1;
            bf16x2_to_float(kv[key * kSdRowWords + dp], v0, v1);
            for (int h = 0; h < kQuarter; h++) {
                const float p = ps[(h0 + h) * kSdBlock + key];
                acc[h][0] += p * v0;
                acc[h][1] += p * v1;
            }
        }
        float* o = part_o + base * kSdRep * kSdDim;
        for (int h = 0; h < kQuarter; h++) {
            reinterpret_cast<float2*>(o + (h0 + h) * kSdDim)[dp] = make_float2(acc[h][0], acc[h][1]);
        }
    }
}

/** Merges the per-block partial softmax states of every head. Grid (kv_heads, batch), 256 threads. */
template <int kSdRep>
__global__ void sparse_decode_combine_kernel(const float* __restrict__ part_o, const float* __restrict__ part_m,
                                             const float* __restrict__ part_l, at::BFloat16* __restrict__ out,
                                             int heads, int kv_heads, int topk, int t0) {
    const int g = blockIdx.x;
    const int tl = blockIdx.y;
    const int64_t base = ((int64_t) tl * kv_heads + g) * topk;
    for (int idx = threadIdx.x; idx < kSdRep * kSdDim; idx += blockDim.x) {
        const int h = idx / kSdDim;
        const int d = idx % kSdDim;
        float mx = -INFINITY;
        for (int j = 0; j < topk; j++) mx = fmaxf(mx, part_m[(base + j) * kSdRep + h]);
        float den = 0.f;
        float num = 0.f;
        if (mx != -INFINITY) {
            for (int j = 0; j < topk; j++) {
                const float mj = part_m[(base + j) * kSdRep + h];
                if (mj == -INFINITY) continue;
                const float w = __expf(mj - mx);
                den += w * part_l[(base + j) * kSdRep + h];
                num += w * part_o[((base + j) * kSdRep + h) * kSdDim + d];
            }
        }
        out[((int64_t)(t0 + tl) * heads + (int64_t) g * kSdRep + h) * kSdDim + d] =
                static_cast<at::BFloat16>(den > 0.f ? num / den : 0.f);
    }
}

// ---------------------------------------------------------------- tensor-core prefill kernels
// For prompts: the same math as the per-token kernels above, but one CTA handles several consecutive query tokens of one
// request, so a key block is read once for all of them (the per-token kernels re-read every block per token, which makes them
// L2-bound) and the dot products run on mma.sync m16n8k16 (bf16 inputs, fp32 accumulation).

namespace mmtc {
constexpr int kKeys = 128;                       // keys per block
constexpr int kD = 128;                          // head dim
constexpr int kRowStride = kD * 2 + 16;          // 272 bytes: conflict-free fragment loads and 16-byte aligned rows
constexpr int kTileBytes = kKeys * kRowStride;   // 34816
constexpr int kAttnTokens = 8;                   // query tokens of an attention CTA (8 heads each)

__device__ __forceinline__ uint32_t su32(const void* p) { return (uint32_t) __cvta_generic_to_shared(p); }
__device__ __forceinline__ void ldsm_x4t(uint32_t& r0, uint32_t& r1, uint32_t& r2, uint32_t& r3, const void* p) {
    asm volatile("ldmatrix.sync.aligned.m8n8.x4.trans.shared.b16 {%0,%1,%2,%3}, [%4];"
                 : "=r"(r0), "=r"(r1), "=r"(r2), "=r"(r3) : "r"(su32(p)));
}
__device__ __forceinline__ void cp16z(void* dst, const void* src, int bytes) {
    asm volatile("cp.async.cg.shared.global [%0], [%1], 16, %2;" :: "r"(su32(dst)), "l"(src), "r"(bytes));
}
__device__ __forceinline__ void cp_commit() { asm volatile("cp.async.commit_group;"); }
template <int N>
__device__ __forceinline__ void cp_wait() { asm volatile("cp.async.wait_group %0;" :: "n"(N)); }
__device__ __forceinline__ void mma16816(float* c, const uint32_t* a, uint32_t b0, uint32_t b1) {
    asm volatile("mma.sync.aligned.m16n8k16.row.col.f32.bf16.bf16.f32 {%0,%1,%2,%3}, {%4,%5,%6,%7}, {%8,%9}, {%0,%1,%2,%3};"
                 : "+f"(c[0]), "+f"(c[1]), "+f"(c[2]), "+f"(c[3])
                 : "r"(a[0]), "r"(a[1]), "r"(a[2]), "r"(a[3]), "r"(b0), "r"(b1));
}
__device__ __forceinline__ uint32_t pack_bf16(float lo, float hi) {
    __nv_bfloat162 v = __floats2bfloat162_rn(lo, hi);
    return *reinterpret_cast<uint32_t*>(&v);
}

/** Loads the 128 keys {@code first..first+127} (rows of 256 bytes at {@code base + slot * stride}) into a padded tile. */
__device__ __forceinline__ void load_keys(unsigned char* tile, const at::BFloat16* base, int64_t slot_stride,
                                          const int64_t* __restrict__ slot_row, int first, int limit, int tid) {
    for (int c = tid; c < kKeys * 16; c += 128) {
        const int row = c >> 4;
        const int chunk = c & 15;
        const int key = first + row;
        const bool ok = key < limit;
        const at::BFloat16* src = base;
        if (ok) src = base + slot_row[key] * slot_stride + chunk * 8;
        cp16z(tile + row * kRowStride + chunk * 16, src, ok ? 16 : 0);
    }
}

/**
 * Block-max of the raw index dot products for 128 / G consecutive tokens of one request and one 128-key block.
 * Grid (num_blocks, ceil(tokens / (128 / G))), 128 threads; q [tokens, G, 128] bf16 (rows = token * G + group),
 * same output as msa_block_score_kernel.
 */
template <int G>
__global__ void __launch_bounds__(128) msa_score_tc_kernel(const at::BFloat16* __restrict__ q,
                                                           const at::BFloat16* __restrict__ cache,
                                                           const int64_t* __restrict__ slots,
                                                           const int* __restrict__ positions, float* __restrict__ scores,
                                                           int length, int num_blocks, int seqlen, int tokens) {
    constexpr int TOK = 128 / G;
    const int blk = blockIdx.x;
    const int t0 = blockIdx.y * TOK;
    const int n_tok = min(TOK, tokens - t0);
    const int b = t0 / seqlen;
    const int pos0 = positions[b] + t0 % seqlen;
    const int pos_last = pos0 + n_tok - 1;
    const int first = blk * kKeys;
    const int tid = threadIdx.x;
    const int warp = tid >> 5;
    const int lane = tid & 31;
    const int gid = lane >> 2;
    const int t4 = lane & 3;
    const int64_t row0 = (int64_t) t0 * G;                   // first flat row of the tile
    const int n_rows = n_tok * G;
    if (first > pos_last) {
        for (int i = tid; i < n_rows; i += 128) scores[(row0 + i) * num_blocks + blk] = -INFINITY;
        return;
    }
    extern __shared__ __align__(16) unsigned char smem_raw[];
    load_keys(smem_raw, cache, kD, slots + (int64_t) b * length, first, min(length, pos_last + 1), tid);
    cp_commit();
    // A fragments of this warp's two m-tiles, straight from global memory; fragment row r of m-tile mt is tile row 16 * (2w + mt) + r
    uint32_t qa[2][8][4];
    int pos_row[2][2];
    for (int mt = 0; mt < 2; mt++) {
        for (int half = 0; half < 2; half++) {
            const int r = 16 * (2 * warp + mt) + gid + 8 * half;
            const bool ok = r < n_rows;
            pos_row[mt][half] = ok ? pos0 + r / G : -1;
            const uint32_t* rp = reinterpret_cast<const uint32_t*>(q + (row0 + r) * kD);
            for (int ks = 0; ks < 8; ks++) {
                qa[mt][ks][half] = ok ? rp[ks * 8 + t4] : 0u;
                qa[mt][ks][2 + half] = ok ? rp[ks * 8 + 4 + t4] : 0u;
            }
        }
    }
    cp_wait<0>();
    __syncthreads();
    float mx[2][2];
    for (int mt = 0; mt < 2; mt++) mx[mt][0] = mx[mt][1] = -INFINITY;
    for (int nt = 0; nt < 16; nt++) {
        float acc[2][4];
        for (int mt = 0; mt < 2; mt++) acc[mt][0] = acc[mt][1] = acc[mt][2] = acc[mt][3] = 0.f;
        const unsigned char* brow = smem_raw + (nt * 8 + gid) * kRowStride + t4 * 4;
        for (int ks = 0; ks < 8; ks++) {
            const uint32_t b0 = *reinterpret_cast<const uint32_t*>(brow + ks * 32);
            const uint32_t b1 = *reinterpret_cast<const uint32_t*>(brow + ks * 32 + 16);
            mma16816(acc[0], qa[0][ks], b0, b1);
            mma16816(acc[1], qa[1][ks], b0, b1);
        }
        const int key = first + nt * 8 + 2 * t4;
        for (int mt = 0; mt < 2; mt++) {
            for (int half = 0; half < 2; half++) {
                const int pr = pos_row[mt][half];
                float v = mx[mt][half];
                if (key <= pr && key < length) v = fmaxf(v, acc[mt][2 * half]);
                if (key + 1 <= pr && key + 1 < length) v = fmaxf(v, acc[mt][2 * half + 1]);
                mx[mt][half] = v;
            }
        }
    }
    for (int mt = 0; mt < 2; mt++) {
        for (int half = 0; half < 2; half++) {
            float v = mx[mt][half];
            v = fmaxf(v, __shfl_xor_sync(0xffffffffu, v, 1));
            v = fmaxf(v, __shfl_xor_sync(0xffffffffu, v, 2));
            const int r = 16 * (2 * warp + mt) + gid + 8 * half;
            if (t4 == 0 && r < n_rows) scores[(row0 + r) * num_blocks + blk] = v;
        }
    }
}

/**
 * Attention of the 8 query heads of one KV group for kAttnTokens consecutive tokens of one request over the union of the
 * blocks they selected (rows of a token that did not select a block ignore it): online softmax, bf16 mma for QK and PV.
 * Grid (ceil(tokens / 8), kv_heads), 128 threads (4 warps of 16 rows = 2 tokens x 8 heads), k/v [slots, kv_heads, 128].
 */
__global__ void __launch_bounds__(128, 2) sparse_attn_tc_kernel(
        const at::BFloat16* __restrict__ q, const at::BFloat16* __restrict__ kc, const at::BFloat16* __restrict__ vc,
        const int64_t* __restrict__ slots, const int* __restrict__ positions, const int* __restrict__ sel,
        at::BFloat16* __restrict__ out, int heads, int kv_heads, int length, int topk, int num_blocks, float scale,
        int seqlen, int tokens) {
    constexpr int REP = 8;
    const int t0 = blockIdx.x * kAttnTokens;
    const int g = blockIdx.y;
    const int n_tok = min(kAttnTokens, tokens - t0);
    const int b = t0 / seqlen;
    const int pos0 = positions[b] + t0 % seqlen;
    const int pos_last = pos0 + n_tok - 1;
    const int tid = threadIdx.x;
    const int warp = tid >> 5;
    const int lane = tid & 31;
    const int gid = lane >> 2;
    const int t4 = lane & 3;
    extern __shared__ __align__(16) unsigned char smem_raw[];
    unsigned char* kt = smem_raw;
    unsigned char* vt = smem_raw + kTileBytes;
    uint32_t* mask = reinterpret_cast<uint32_t*>(smem_raw + 2 * kTileBytes);       // 4 blocks per word, one byte each
    const int mask_words = (num_blocks + 3) >> 2;
    for (int i = tid; i < mask_words; i += 128) mask[i] = 0u;
    __syncthreads();
    for (int i = tid; i < n_tok * topk; i += 128) {
        const int tl = i / topk;
        const int blk = sel[((int64_t) (t0 + tl) * kv_heads + g) * topk + (i - tl * topk)];
        if (blk >= 0 && blk < num_blocks) atomicOr(&mask[blk >> 2], 1u << ((blk & 3) * 8 + tl));
    }
    // Q fragments: this warp's rows are tokens 2w, 2w+1 x 8 heads
    uint32_t qa[8][4];
    int pos_row[2];
    for (int half = 0; half < 2; half++) {
        const int tl = 2 * warp + half;
        const bool ok = tl < n_tok;
        pos_row[half] = ok ? pos0 + tl : -1;
        const uint32_t* rp = reinterpret_cast<const uint32_t*>(q + ((int64_t) (t0 + tl) * heads + (int64_t) g * REP + gid) * kD);
        for (int ks = 0; ks < 8; ks++) {
            qa[ks][half] = ok ? rp[ks * 8 + t4] : 0u;
            qa[ks][2 + half] = ok ? rp[ks * 8 + 4 + t4] : 0u;
        }
    }
    float o[16][4];
    for (int d = 0; d < 16; d++) o[d][0] = o[d][1] = o[d][2] = o[d][3] = 0.f;
    float m_run[2] = {-INFINITY, -INFINITY};     // base-2 scaled scores
    float l_run[2] = {0.f, 0.f};                 // per-thread partial sums (quad-reduced at the end)
    const float sc = scale * 1.4426950408889634f;
    const int last_blk = min(pos_last / kKeys, num_blocks - 1);
    const int64_t* slot_row = slots + (int64_t) b * length;
    const int limit = min(length, pos_last + 1);
    __syncthreads();
    for (int blk = 0; blk <= last_blk; blk++) {
        const uint32_t bits = (mask[blk >> 2] >> ((blk & 3) * 8)) & 0xffu;
        if (bits == 0u) continue;                      // uniform across the CTA
        const int first = blk * kKeys;
        load_keys(kt, kc + (int64_t) g * kD, (int64_t) kv_heads * kD, slot_row, first, limit, tid);
        cp_commit();
        load_keys(vt, vc + (int64_t) g * kD, (int64_t) kv_heads * kD, slot_row, first, limit, tid);
        cp_commit();
        cp_wait<1>();
        __syncthreads();
        float s[16][4];
        for (int nt = 0; nt < 16; nt++) {
            s[nt][0] = s[nt][1] = s[nt][2] = s[nt][3] = 0.f;
            const unsigned char* brow = kt + (nt * 8 + gid) * kRowStride + t4 * 4;
            for (int ks = 0; ks < 8; ks++) {
                mma16816(s[nt], qa[ks], *reinterpret_cast<const uint32_t*>(brow + ks * 32),
                         *reinterpret_cast<const uint32_t*>(brow + ks * 32 + 16));
            }
        }
        // mask, scale and the new running max of the two rows (token 2w + half, head gid)
        float rmax[2] = {-INFINITY, -INFINITY};
        for (int half = 0; half < 2; half++) {
            const bool selected = ((bits >> (2 * warp + half)) & 1u) != 0u;
            const int pr = pos_row[half];
            for (int nt = 0; nt < 16; nt++) {
                const int key = first + nt * 8 + 2 * t4;
                for (int e = 0; e < 2; e++) {
                    const bool ok = selected && key + e <= pr && key + e < length;
                    const float v = ok ? s[nt][2 * half + e] * sc : -INFINITY;
                    s[nt][2 * half + e] = v;
                    rmax[half] = fmaxf(rmax[half], v);
                }
            }
            rmax[half] = fmaxf(rmax[half], __shfl_xor_sync(0xffffffffu, rmax[half], 1));
            rmax[half] = fmaxf(rmax[half], __shfl_xor_sync(0xffffffffu, rmax[half], 2));
        }
        float alpha[2];
        float mnew[2];
        for (int half = 0; half < 2; half++) {
            mnew[half] = fmaxf(m_run[half], rmax[half]);
            alpha[half] = mnew[half] == -INFINITY ? 1.f : exp2f(m_run[half] - mnew[half]);   // exp2(-inf) = 0 when m_run = -inf
            m_run[half] = mnew[half];
            l_run[half] *= alpha[half];
        }
        for (int d = 0; d < 16; d++) {
            o[d][0] *= alpha[0];
            o[d][1] *= alpha[0];
            o[d][2] *= alpha[1];
            o[d][3] *= alpha[1];
        }
        uint32_t pa[8][4];
        for (int nt = 0; nt < 16; nt++) {
            float p[4];
            for (int e = 0; e < 4; e++) {
                const int half = e >> 1;
                p[e] = mnew[half] == -INFINITY ? 0.f : exp2f(s[nt][e] - mnew[half]);
            }
            l_run[0] += p[0] + p[1];
            l_run[1] += p[2] + p[3];
            const int j = nt >> 1;
            if ((nt & 1) == 0) {
                pa[j][0] = pack_bf16(p[0], p[1]);
                pa[j][1] = pack_bf16(p[2], p[3]);
            } else {
                pa[j][2] = pack_bf16(p[0], p[1]);
                pa[j][3] = pack_bf16(p[2], p[3]);
            }
        }
        cp_wait<0>();
        __syncthreads();
        for (int j = 0; j < 8; j++) {
            for (int dt = 0; dt < 16; dt += 2) {
                uint32_t r0, r1, r2, r3;
                const int mrow = lane & 7;
                const int mat = lane >> 3;                       // 0: (keys lo, dt) 1: (keys hi, dt) 2: (lo, dt+1) 3: (hi, dt+1)
                const unsigned char* addr = vt + (16 * j + mrow + (mat & 1) * 8) * kRowStride + ((dt + (mat >> 1)) * 8) * 2;
                ldsm_x4t(r0, r1, r2, r3, addr);
                mma16816(o[dt], pa[j], r0, r1);
                mma16816(o[dt + 1], pa[j], r2, r3);
            }
        }
        __syncthreads();                                          // both tiles are rewritten by the next block
    }
    for (int half = 0; half < 2; half++) {
        float l = l_run[half];
        l += __shfl_xor_sync(0xffffffffu, l, 1);
        l += __shfl_xor_sync(0xffffffffu, l, 2);
        const float inv = l > 0.f ? 1.f / l : 0.f;
        const int tl = 2 * warp + half;
        if (tl >= n_tok) continue;
        at::BFloat16* orow = out + ((int64_t) (t0 + tl) * heads + (int64_t) g * REP + gid) * kD;
        for (int dt = 0; dt < 16; dt++) {
            *reinterpret_cast<uint32_t*>(orow + dt * 8 + 2 * t4) = pack_bf16(o[dt][2 * half] * inv, o[dt][2 * half + 1] * inv);
        }
    }
}

/**
 * Decode / short-window scoring: one thread per key, the 128 keys of a block in parallel (the per-token kernel above walks them
 * one after the other and is latency-bound at small batch). Grid (num_blocks, tokens), 128 threads, d = 128.
 */
__global__ void __launch_bounds__(128) msa_score_keys_kernel(const at::BFloat16* __restrict__ q,
                                                             const at::BFloat16* __restrict__ cache,
                                                             const int64_t* __restrict__ slots,
                                                             const int* __restrict__ positions, float* __restrict__ scores,
                                                             int groups, int length, int num_blocks, int seqlen, int t0) {
    const int blk = blockIdx.x;
    const int t = t0 + blockIdx.y;
    const int b = t / seqlen;
    const int pos = positions[b] + t % seqlen;
    const int first = blk * kKeys;
    const int tid = threadIdx.x;
    float* out = scores + ((int64_t) t * groups) * num_blocks + blk;
    if (first > pos) {
        if (tid < groups) out[(int64_t) tid * num_blocks] = -INFINITY;
        return;
    }
    __shared__ float qs[8 * kD];
    __shared__ float red[4][8];
    for (int i = tid; i < groups * kD; i += 128) qs[i] = static_cast<float>(q[(int64_t) t * groups * kD + i]);
    const int key = first + tid;
    const bool valid = key < length && key <= pos;
    // the slot load does not depend on the staged query: issue it first
    int64_t slot = 0;
    if (valid) slot = slots[(int64_t) b * length + key];
    __syncthreads();
    float acc[8];
    for (int g = 0; g < 8; g++) acc[g] = 0.f;
    if (valid) {
        const uint4* row = reinterpret_cast<const uint4*>(cache + slot * kD);
        uint4 v[16];
        for (int c = 0; c < 16; c++) v[c] = row[c];
        for (int c = 0; c < 16; c++) {
            const uint32_t w[4] = {v[c].x, v[c].y, v[c].z, v[c].w};
            float kv[8];
            for (int e = 0; e < 4; e++) {
                kv[2 * e] = __uint_as_float(w[e] << 16);
                kv[2 * e + 1] = __uint_as_float(w[e] & 0xffff0000u);
            }
            for (int g = 0; g < 8; g++) {
                if (g < groups) {
                    float a = acc[g];
                    for (int e = 0; e < 8; e++) a += qs[g * kD + c * 8 + e] * kv[e];
                    acc[g] = a;
                }
            }
        }
    }
    const int warp = tid >> 5;
    const int lane = tid & 31;
    for (int g = 0; g < 8; g++) {
        if (g >= groups) break;
        float m = valid ? acc[g] : -INFINITY;
        for (int o = 16; o > 0; o >>= 1) m = fmaxf(m, __shfl_xor_sync(0xffffffffu, m, o));
        if (lane == 0) red[warp][g] = m;
    }
    __syncthreads();
    if (tid < groups) {
        out[(int64_t) tid * num_blocks] = fmaxf(fmaxf(red[0][tid], red[1][tid]), fmaxf(red[2][tid], red[3][tid]));
    }
}

bool tc_enabled() {
    static const bool on = [] { const char* e = std::getenv("SMILE_MM_TC"); return e == nullptr || std::strcmp(e, "0") != 0; }();
    return on;
}
}  // namespace mmtc

at::Tensor require_cuda(const ST_Tensor t, const char* what) {
    if (!t || !t->t.defined() || !t->t.is_cuda()) {
        throw std::runtime_error(std::string(what) + " must be a CUDA tensor");
    }
    return t->t;
}

#define DISPATCH_FLOAT(DTYPE, NAME, ...)                                                          \
    [&] {                                                                                         \
        switch (DTYPE) {                                                                          \
            case at::kBFloat16: { using T = at::BFloat16; return __VA_ARGS__(); }                 \
            case at::kHalf: { using T = at::Half; return __VA_ARGS__(); }                         \
            case at::kFloat: { using T = float; return __VA_ARGS__(); }                           \
            default: throw std::runtime_error(std::string(NAME) + ": unsupported dtype");         \
        }                                                                                         \
    }()

cudaStream_t stream_of(const at::Tensor& t) { return at::cuda::getCurrentCUDAStream(t.get_device()).stream(); }

void check_launch(const char* name) {
    cudaError_t st = cudaGetLastError();
    if (st != cudaSuccess) {
        throw std::runtime_error(std::string(name) + ": CUDA error: " + cudaGetErrorString(st));
    }
}

}  // namespace

extern "C" int smile_minimax_ops_available(void) { return 1; }

extern "C" ST_Tensor smile_gemma_rms_norm(ST_Tensor x, ST_Tensor w, double eps) {
    try {
        smile_torch_clear_error();
        at::Tensor xt = require_cuda(x, "smile_gemma_rms_norm: x").contiguous();
        const int64_t d = xt.size(-1);
        at::Tensor wt = require_cuda(w, "smile_gemma_rms_norm: w").to(xt.scalar_type()).contiguous();
        if (wt.numel() != d) throw std::runtime_error("smile_gemma_rms_norm: weight length != last dim");
        c10::cuda::CUDAGuard guard(xt.get_device());
        at::Tensor y = at::empty_like(xt);
        const int64_t rows = xt.numel() / d;
        if (rows == 0) return new ST_Tensor_{ y };
        const int threads = d >= 1024 ? 512 : (d >= 256 ? 256 : 64);
        const int vec = 16 / (int) xt.element_size();
        if (d % vec == 0 && d / vec <= 1024 && d >= 256 && xt.data_ptr() && ((uintptr_t) xt.data_ptr() % 16) == 0
                && ((uintptr_t) wt.data_ptr() % 16) == 0) {
            const int vthreads = (int) (((d / vec) + 31) / 32 * 32);
            DISPATCH_FLOAT(xt.scalar_type(), "smile_gemma_rms_norm", [&] {
                rms_norm_vec_kernel<T, false><<<(unsigned) rows, vthreads, 0, stream_of(xt)>>>(
                        xt.data_ptr<T>(), nullptr, wt.data_ptr<T>(), nullptr, y.data_ptr<T>(), (int) d, (float) eps);
                return 0;
            });
            check_launch("smile_gemma_rms_norm");
            return new ST_Tensor_{ y };
        }
        DISPATCH_FLOAT(xt.scalar_type(), "smile_gemma_rms_norm", [&] {
            gemma_rms_norm_kernel<T><<<(unsigned) rows, threads, 0, stream_of(xt)>>>(
                    xt.data_ptr<T>(), wt.data_ptr<T>(), y.data_ptr<T>(), (int) d, (float) eps);
            return 0;
        });
        check_launch("smile_gemma_rms_norm");
        return new ST_Tensor_{ y };
    } catch (const std::exception& e) {
        set_err(e.what());
        return nullptr;
    }
}

extern "C" ST_Tensor smile_add_gemma_rms_norm(ST_Tensor x, ST_Tensor r, ST_Tensor w, double eps, ST_Tensor *out_sum) {
    try {
        smile_torch_clear_error();
        *out_sum = nullptr;
        at::Tensor xt = require_cuda(x, "smile_add_gemma_rms_norm: x").contiguous();
        at::Tensor rt = require_cuda(r, "smile_add_gemma_rms_norm: r").contiguous();
        if (xt.sizes() != rt.sizes() || xt.scalar_type() != rt.scalar_type()) {
            throw std::runtime_error("smile_add_gemma_rms_norm: x and r must have the same shape and dtype");
        }
        const int64_t d = xt.size(-1);
        at::Tensor wt = require_cuda(w, "smile_add_gemma_rms_norm: w").to(xt.scalar_type()).contiguous();
        if (wt.numel() != d) throw std::runtime_error("smile_add_gemma_rms_norm: weight length != last dim");
        c10::cuda::CUDAGuard guard(xt.get_device());
        at::Tensor sum = at::empty_like(xt);
        at::Tensor y = at::empty_like(xt);
        const int64_t rows = xt.numel() / d;
        if (rows > 0) {
            const int threads = d >= 1024 ? 512 : (d >= 256 ? 256 : 64);
            const int vec = 16 / (int) xt.element_size();
            const bool vectorized = d % vec == 0 && d / vec <= 1024 && d >= 256
                    && ((uintptr_t) xt.data_ptr() % 16) == 0 && ((uintptr_t) rt.data_ptr() % 16) == 0
                    && ((uintptr_t) wt.data_ptr() % 16) == 0;
            if (vectorized) {
                const int vthreads = (int) (((d / vec) + 31) / 32 * 32);
                DISPATCH_FLOAT(xt.scalar_type(), "smile_add_gemma_rms_norm", [&] {
                    rms_norm_vec_kernel<T, true><<<(unsigned) rows, vthreads, 0, stream_of(xt)>>>(
                            xt.data_ptr<T>(), rt.data_ptr<T>(), wt.data_ptr<T>(), sum.data_ptr<T>(), y.data_ptr<T>(),
                            (int) d, (float) eps);
                    return 0;
                });
                check_launch("smile_add_gemma_rms_norm");
                *out_sum = new ST_Tensor_{ sum };
                return new ST_Tensor_{ y };
            }
            DISPATCH_FLOAT(xt.scalar_type(), "smile_add_gemma_rms_norm", [&] {
                add_gemma_rms_norm_kernel<T><<<(unsigned) rows, threads, 0, stream_of(xt)>>>(
                        xt.data_ptr<T>(), rt.data_ptr<T>(), wt.data_ptr<T>(), sum.data_ptr<T>(), y.data_ptr<T>(),
                        (int) d, (float) eps);
                return 0;
            });
            check_launch("smile_add_gemma_rms_norm");
        }
        *out_sum = new ST_Tensor_{ sum };
        return new ST_Tensor_{ y };
    } catch (const std::exception& e) {
        set_err(e.what());
        return nullptr;
    }
}

extern "C" ST_Tensor smile_silu_mul(ST_Tensor gate, ST_Tensor up) {
    try {
        smile_torch_clear_error();
        at::Tensor g = require_cuda(gate, "smile_silu_mul: gate").contiguous();
        at::Tensor u = require_cuda(up, "smile_silu_mul: up").contiguous();
        if (g.sizes() != u.sizes() || g.scalar_type() != u.scalar_type()) {
            throw std::runtime_error("smile_silu_mul: gate and up must have the same shape and dtype");
        }
        c10::cuda::CUDAGuard guard(g.get_device());
        at::Tensor out = at::empty_like(g);
        const int64_t n = g.numel();
        if (n > 0) {
            DISPATCH_FLOAT(g.scalar_type(), "smile_silu_mul", [&] {
                silu_mul_kernel<T><<<(unsigned) ((n + 255) / 256), 256, 0, stream_of(g)>>>(
                        g.data_ptr<T>(), u.data_ptr<T>(), out.data_ptr<T>(), n);
                return 0;
            });
            check_launch("smile_silu_mul");
        }
        return new ST_Tensor_{ out };
    } catch (const std::exception& e) {
        set_err(e.what());
        return nullptr;
    }
}

extern "C" ST_Tensor smile_gemv2(ST_Tensor x, ST_Tensor wa, ST_Tensor wb, ST_Tensor *out_b) {
    try {
        smile_torch_clear_error();
        *out_b = nullptr;
        at::Tensor xt = require_cuda(x, "smile_gemv2: x").contiguous();
        at::Tensor a = require_cuda(wa, "smile_gemv2: wa");
        at::Tensor b = require_cuda(wb, "smile_gemv2: wb");
        if (xt.scalar_type() != at::kBFloat16 || a.scalar_type() != at::kBFloat16 || b.scalar_type() != at::kBFloat16
                || !a.is_contiguous() || !b.is_contiguous() || a.dim() != 2 || a.sizes() != b.sizes()) {
            throw std::runtime_error("smile_gemv2: bf16 contiguous [N,K] weights of one shape required");
        }
        const int64_t K = a.size(1), N = a.size(0);
        const int64_t rows = xt.numel() / K;
        if (xt.size(-1) != K || rows < 1 || rows > 8 || K % 8 != 0
                || ((uintptr_t) xt.data_ptr() % 16) || ((uintptr_t) a.data_ptr() % 16) || ((uintptr_t) b.data_ptr() % 16)) {
            throw std::runtime_error("smile_gemv2: unsupported shape/alignment");
        }
        c10::cuda::CUDAGuard guard(xt.get_device());
        at::Tensor oa = at::empty({rows, N}, xt.options());
        at::Tensor ob = at::empty({rows, N}, xt.options());
        gemv2_bf16_kernel<8><<<(unsigned) (2 * N), 128, 0, stream_of(xt)>>>(
                (const __nv_bfloat16*) xt.data_ptr(), (const __nv_bfloat16*) a.data_ptr(),
                (const __nv_bfloat16*) b.data_ptr(), (__nv_bfloat16*) oa.data_ptr(), (__nv_bfloat16*) ob.data_ptr(),
                (int) rows, (int) N, (int) K);
        check_launch("smile_gemv2");
        *out_b = new ST_Tensor_{ ob };
        return new ST_Tensor_{ oa };
    } catch (const std::exception& e) {
        set_err(e.what());
        return nullptr;
    }
}

extern "C" ST_Tensor smile_sigmoid_gate_mul(ST_Tensor attn, ST_Tensor gate) {
    try {
        smile_torch_clear_error();
        at::Tensor at_ = require_cuda(attn, "smile_sigmoid_gate_mul: attn").contiguous();
        at::Tensor g = require_cuda(gate, "smile_sigmoid_gate_mul: gate");
        if (g.dim() != 4 || g.stride(3) != 1 || g.stride(0) != g.size(1) * g.stride(1) || g.scalar_type() != at_.scalar_type()
                || at_.numel() != g.numel()) {
            throw std::runtime_error("smile_sigmoid_gate_mul: gate must be [B,S,H,D] with unit D stride matching attn");
        }
        c10::cuda::CUDAGuard guard(at_.get_device());
        at::Tensor out = at::empty_like(at_);
        const int64_t tokens = g.size(0) * g.size(1);
        const int64_t n = at_.numel();
        if (n > 0) {
            DISPATCH_FLOAT(at_.scalar_type(), "smile_sigmoid_gate_mul", [&] {
                sigmoid_gate_mul_kernel<T><<<(unsigned) std::min<int64_t>((n + 255) / 256, 4096), 256, 0, stream_of(at_)>>>(
                        at_.data_ptr<T>(), g.data_ptr<T>(), out.data_ptr<T>(), tokens, (int) g.size(2), (int) g.size(3),
                        g.stride(1), g.stride(2));
                return 0;
            });
            check_launch("smile_sigmoid_gate_mul");
        }
        return new ST_Tensor_{ out };
    } catch (const std::exception& e) {
        set_err(e.what());
        return nullptr;
    }
}

// ------------------------------------------------------------------------------------------------ Qwen4 sparse prefill attention

/**
 * Attention of the 8 query heads of one KV head over a per-row list of cache positions (-1 = none), head_dim 256.
 * One block (8 warps) per (row, kv head): a warp walks every 8th listed token with an online softmax (a lane owns 8
 * dims of every head), the warps are merged through shared memory. q [rows, heads, 256], k/v [kv_heads, cap, 256].
 */
__global__ void __launch_bounds__(256, 1) q4_sparse_prefill_kernel(
        const __nv_bfloat16* __restrict__ q, const __nv_bfloat16* __restrict__ kc, const __nv_bfloat16* __restrict__ vc,
        const int64_t* __restrict__ tokens, __nv_bfloat16* __restrict__ out, int heads, int kv_heads, int64_t cap,
        int width, float scale, const __nv_bfloat16* __restrict__ gate, int64_t gate_row, int64_t gate_head) {
    constexpr int REP = 8, HD = 256;
    const int row = blockIdx.x, g = blockIdx.y;
    const int warp = threadIdx.x >> 5, lane = threadIdx.x & 31;
    extern __shared__ float sm[];
    float* sacc = sm;                          // [8 warps][8 heads][256]
    float* sm_m = sacc + 8 * REP * HD;         // [8][8]
    float* sm_l = sm_m + 64;

    float qf[REP][8];
    const __nv_bfloat16* qrow = q + ((int64_t) row * heads + (int64_t) g * REP) * HD + lane * 8;
    #pragma unroll
    for (int h = 0; h < REP; h++) {
        uint4 u = *reinterpret_cast<const uint4*>(qrow + h * HD);
        const __nv_bfloat16* b = reinterpret_cast<const __nv_bfloat16*>(&u);
        #pragma unroll
        for (int i = 0; i < 8; i++) qf[h][i] = __bfloat162float(b[i]) * scale;
    }
    float m[REP], l[REP], acc[REP][8];
    #pragma unroll
    for (int h = 0; h < REP; h++) {
        m[h] = -INFINITY;
        l[h] = 0.f;
        #pragma unroll
        for (int i = 0; i < 8; i++) acc[h][i] = 0.f;
    }
    const __nv_bfloat16* kbase = kc + (int64_t) g * cap * HD + lane * 8;
    const __nv_bfloat16* vbase = vc + (int64_t) g * cap * HD + lane * 8;
    const int64_t* tk = tokens + (int64_t) row * width;
    const bool b4 = lane & 16, b3 = lane & 8, b2 = lane & 4;
    for (int j = warp; j < width; j += 8) {
        const int64_t tok = tk[j];
        if (tok < 0) continue;
        uint4 ku = *reinterpret_cast<const uint4*>(kbase + tok * HD);
        uint4 vu = *reinterpret_cast<const uint4*>(vbase + tok * HD);
        const __nv_bfloat16* kb = reinterpret_cast<const __nv_bfloat16*>(&ku);
        float kf[8];
        #pragma unroll
        for (int i = 0; i < 8; i++) kf[i] = __bfloat162float(kb[i]);
        float p[REP];
        #pragma unroll
        for (int h = 0; h < REP; h++) {
            float d = 0.f;
            #pragma unroll
            for (int i = 0; i < 8; i++) d = fmaf(qf[h][i], kf[i], d);
            p[h] = d;
        }
        // reduce-scatter over the lanes: lane ends with head ((lane>>4)&1)*4 + ((lane>>3)&1)*2 + ((lane>>2)&1)
        float a4[4];
        #pragma unroll
        for (int i = 0; i < 4; i++) {
            float send = b4 ? p[i] : p[i + 4], keep = b4 ? p[i + 4] : p[i];
            a4[i] = keep + __shfl_xor_sync(0xffffffffu, send, 16);
        }
        float a2[2];
        #pragma unroll
        for (int i = 0; i < 2; i++) {
            float send = b3 ? a4[i] : a4[i + 2], keep = b3 ? a4[i + 2] : a4[i];
            a2[i] = keep + __shfl_xor_sync(0xffffffffu, send, 8);
        }
        float a1;
        {
            float send = b2 ? a2[0] : a2[1], keep = b2 ? a2[1] : a2[0];
            a1 = keep + __shfl_xor_sync(0xffffffffu, send, 4);
        }
        a1 += __shfl_xor_sync(0xffffffffu, a1, 2);
        a1 += __shfl_xor_sync(0xffffffffu, a1, 1);
        float s[REP];
        #pragma unroll
        for (int h = 0; h < REP; h++) {
            s[h] = __shfl_sync(0xffffffffu, a1, ((h >> 2) << 4) | (((h >> 1) & 1) << 3) | ((h & 1) << 2));
        }
        const __nv_bfloat16* vb = reinterpret_cast<const __nv_bfloat16*>(&vu);
        float vf[8];
        #pragma unroll
        for (int i = 0; i < 8; i++) vf[i] = __bfloat162float(vb[i]);
        // The running maximum rarely grows after the first tokens, so the rescale of the accumulators (and its exponential) is
        // skipped for a head whose maximum did not change; the test is warp-uniform for the common case (no head changes).
        bool grew = false;
        #pragma unroll
        for (int h = 0; h < REP; h++) {
            grew |= s[h] > m[h];
        }
        if (__any_sync(0xffffffffu, grew)) {
            #pragma unroll
            for (int h = 0; h < REP; h++) {
                const float mn = fmaxf(m[h], s[h]);
                const float alpha = __expf(m[h] - mn);
                l[h] *= alpha;
                m[h] = mn;
                #pragma unroll
                for (int i = 0; i < 8; i++) acc[h][i] *= alpha;
            }
        }
        #pragma unroll
        for (int h = 0; h < REP; h++) {
            const float pe = __expf(s[h] - m[h]);
            l[h] += pe;
            #pragma unroll
            for (int i = 0; i < 8; i++) acc[h][i] = fmaf(pe, vf[i], acc[h][i]);
        }
    }
    #pragma unroll
    for (int h = 0; h < REP; h++) {
        float* dst = sacc + ((warp * REP + h) * HD) + lane * 8;
        #pragma unroll
        for (int i = 0; i < 8; i++) dst[i] = acc[h][i];
        if (lane == 0) {
            sm_m[warp * REP + h] = m[h];
            sm_l[warp * REP + h] = l[h];
        }
    }
    __syncthreads();
    const int h = threadIdx.x >> 5, d0 = (threadIdx.x & 31) * 8;
    float mx = -INFINITY;
    for (int w = 0; w < 8; w++) mx = fmaxf(mx, sm_m[w * REP + h]);
    float den = 0.f, o[8] = {0.f, 0.f, 0.f, 0.f, 0.f, 0.f, 0.f, 0.f};
    for (int w = 0; w < 8; w++) {
        const float mw = sm_m[w * REP + h];
        const float f = mw == -INFINITY ? 0.f : __expf(mw - mx);
        den += sm_l[w * REP + h] * f;
        #pragma unroll
        for (int i = 0; i < 8; i++) o[i] = fmaf(sacc[(w * REP + h) * HD + d0 + i], f, o[i]);
    }
    const float inv = den > 0.f ? 1.f / den : 0.f;
    __nv_bfloat16* orow = out + ((int64_t) row * heads + (int64_t) g * REP + h) * HD + d0;
    if (gate == nullptr) {
        #pragma unroll
        for (int i = 0; i < 8; i++) orow[i] = __float2bfloat16(o[i] * inv);
    } else {
        // out = bf16(bf16(attention) * bf16(sigmoid(gate)))
        const __nv_bfloat16* grow = gate + (int64_t) row * gate_row + (int64_t) (g * REP + h) * gate_head + d0;
        #pragma unroll
        for (int i = 0; i < 8; i++) {
            const float a = __bfloat162float(__float2bfloat16(o[i] * inv));
            const float sg = __bfloat162float(__float2bfloat16(1.f / (1.f + __expf(-__bfloat162float(grow[i])))));
            orow[i] = __float2bfloat16(a * sg);
        }
    }
}

/** out [rows, heads, 256] bf16; tokens int64 [rows, width] with -1 for none. */
extern "C" ST_Tensor smile_qwen4_sparse_prefill(ST_Tensor q, ST_Tensor k, ST_Tensor v, ST_Tensor tokens, double scale,
                                                ST_Tensor gate, int64_t gate_offset, int64_t gate_row, int64_t gate_head) {
    try {
        smile_torch_clear_error();
        at::Tensor qt = require_cuda(q, "smile_qwen4_sparse_prefill: q").contiguous();
        const at::Tensor& kt = require_cuda(k, "smile_qwen4_sparse_prefill: k");
        const at::Tensor& vt = require_cuda(v, "smile_qwen4_sparse_prefill: v");
        at::Tensor tk = require_cuda(tokens, "smile_qwen4_sparse_prefill: tokens").contiguous();
        if (qt.dim() != 3 || qt.size(2) != 256 || qt.scalar_type() != at::kBFloat16 || kt.dim() != 3 || kt.size(2) != 256
                || kt.scalar_type() != at::kBFloat16 || vt.sizes() != kt.sizes() || vt.scalar_type() != at::kBFloat16
                || kt.stride(2) != 1 || kt.stride(1) != 256 || vt.stride(1) != 256 || kt.stride(0) != vt.stride(0)
                || tk.dim() != 2 || tk.scalar_type() != at::kLong || tk.size(0) != qt.size(0)
                || qt.size(1) != kt.size(0) * 8) {
            throw std::runtime_error("smile_qwen4_sparse_prefill: bf16 q [R, 8*kv, 256], k/v [kv, cap, 256] (row-contiguous), int64 tokens [R, W]");
        }
        c10::cuda::CUDAGuard guard(qt.get_device());
        const int64_t rows = qt.size(0), kv = kt.size(0);
        at::Tensor out = at::empty_like(qt);
        if (rows > 0 && tk.size(1) > 0) {
            // k and v share one layout; the kernel needs their per-head strides to equal cap * 256
            if (kt.stride(0) != kt.size(1) * 256) throw std::runtime_error("smile_qwen4_sparse_prefill: k/v must be dense");
            const size_t smem = (size_t) (8 * 8 * 256 + 128) * sizeof(float);
            cudaFuncSetAttribute(q4_sparse_prefill_kernel, cudaFuncAttributeMaxDynamicSharedMemorySize, (int) smem);
            q4_sparse_prefill_kernel<<<dim3((unsigned) rows, (unsigned) kv), 256, smem, stream_of(qt)>>>(
                    (const __nv_bfloat16*) qt.data_ptr(), (const __nv_bfloat16*) kt.data_ptr(),
                    (const __nv_bfloat16*) vt.data_ptr(), tk.data_ptr<int64_t>(), (__nv_bfloat16*) out.data_ptr(),
                    (int) qt.size(1), (int) kv, kt.size(1), (int) tk.size(1), (float) scale,
                    gate ? (const __nv_bfloat16*) gate->t.data_ptr() + gate_offset : nullptr, gate_row, gate_head);
            check_launch("smile_qwen4_sparse_prefill");
        }
        return new ST_Tensor_{ out };
    } catch (const std::exception& e) {
        set_err(e.what());
        return nullptr;
    }
}

// ------------------------------------------------------------------------------------------------ Qwen4 decode step

__device__ __forceinline__ float q4_rnd(float v) { return __bfloat162float(__float2bfloat16(v)); }

__device__ __forceinline__ float blk_sum(float v, float* red) {
    const int lane = threadIdx.x & 31, warp = threadIdx.x >> 5;
    for (int o = 16; o > 0; o >>= 1) v += __shfl_xor_sync(0xffffffffu, v, o);
    __syncthreads();
    if (lane == 0) red[warp] = v;
    __syncthreads();
    float t = 0.f;
    for (int i = 0; i < (blockDim.x >> 5); i++) t += red[i];
    return t;
}

/** Gemma norm of buf[0..D) (float of bf16 inputs), rounded to bf16 values, in place. */
__device__ __forceinline__ void q4_norm(float* buf, const float* w, int D, float eps, float* red) {
    float ss = 0.f;
    for (int i = threadIdx.x; i < D; i += blockDim.x) ss += buf[i] * buf[i];
    ss = blk_sum(ss, red);
    const float r = rsqrtf(__fadd_rn(ss / D, eps));
    for (int i = threadIdx.x; i < D; i += blockDim.x) buf[i] = q4_rnd(__fmul_rn(__fmul_rn(buf[i], r), w[i]));
    __syncthreads();
}

/** Neox rotary embedding of the first rd entries of buf (values already bf16-rounded), writes bf16 to dst. */
__device__ __forceinline__ void q4_rope_store(const float* buf, __nv_bfloat16* dst, int D, int rd, const float* invf, float pos) {
    const int half = rd / 2;
    for (int i = threadIdx.x; i < D; i += blockDim.x) {
        float v = buf[i];
        if (i < half) {
            const float ang = __fmul_rn(pos, invf[i]);
            const float c = cosf(ang), s = sinf(ang);
            v = __fsub_rn(__fmul_rn(buf[i], c), __fmul_rn(buf[i + half], s));
        } else if (i < rd) {
            const float ang = __fmul_rn(pos, invf[i - half]);
            const float c = cosf(ang), s = sinf(ang);
            v = __fadd_rn(__fmul_rn(buf[i], c), __fmul_rn(buf[i - half], s));
        }
        dst[i] = __float2bfloat16(v);
    }
}

/**
 * Prepares one decode token of a sparse attention layer: q (norm + rope), k (norm + rope, written to the cache), v (written),
 * the indexer queries (norm + rope) and the raw indexer key (written). One block per vector.
 */
__global__ void q4_decode_prep_kernel(
        const __nv_bfloat16* __restrict__ qg, const __nv_bfloat16* __restrict__ kp, const __nv_bfloat16* __restrict__ vp,
        const __nv_bfloat16* __restrict__ pq, const float* __restrict__ qn, const float* __restrict__ kn,
        const float* __restrict__ iqn, const float* __restrict__ invf, const float* __restrict__ ropef,
        const int64_t* __restrict__ posl, __nv_bfloat16* kc, __nv_bfloat16* vc, __nv_bfloat16* raw, int64_t cap,
        __nv_bfloat16* __restrict__ q_out, __nv_bfloat16* __restrict__ qi_out, int nh, int nkv, int ih, int hd, int idim,
        int rd, float eps) {
    __shared__ float buf[256];
    __shared__ float red[32];
    const int b = blockIdx.x;
    const int64_t pos = posl[0];
    const float rpos = ropef[0];
    const __nv_bfloat16* src = nullptr;
    const float* w = nullptr;
    __nv_bfloat16* dst = nullptr;
    int D = hd;
    int kind = 0;   // 0: normed + roped, 1: copy
    if (b < nh) {
        src = qg + (int64_t) b * 2 * hd; w = qn; dst = q_out + (int64_t) b * hd;
    } else if (b < nh + nkv) {
        const int g = b - nh;
        src = kp + (int64_t) g * hd; w = kn; dst = kc + ((int64_t) g * cap + pos) * hd;
    } else if (b < nh + 2 * nkv) {
        const int g = b - nh - nkv;
        src = vp + (int64_t) g * hd; dst = vc + ((int64_t) g * cap + pos) * hd; kind = 1;
    } else if (b < nh + 2 * nkv + ih) {
        const int h = b - nh - 2 * nkv;
        src = pq + (int64_t) h * idim; w = iqn; dst = qi_out + (int64_t) h * idim; D = idim;
    } else {
        src = pq + (int64_t) ih * idim; dst = raw + pos * idim; D = idim; kind = 1;
    }
    if (kind == 1) {
        for (int i = threadIdx.x; i < D; i += blockDim.x) dst[i] = src[i];
        return;
    }
    for (int i = threadIdx.x; i < D; i += blockDim.x) buf[i] = __bfloat162float(src[i]);
    __syncthreads();
    q4_norm(buf, w, D, eps, red);
    q4_rope_store(buf, dst, D, rd, invf, rpos);
}

/** The group that ends at this token (a boundary only when (pos + 1) % ratio == 0): mean, norm, rope, store. */
__global__ void q4_index_pool_kernel(
        const __nv_bfloat16* __restrict__ raw, __nv_bfloat16* __restrict__ comp, const int64_t* __restrict__ posl,
        const float* __restrict__ ropef, const float* __restrict__ ikn, const float* __restrict__ invf, int idim, int ratio,
        int rd, float eps) {
    const int64_t pos = posl[0];
    if ((pos + 1) % ratio != 0) return;
    __shared__ float buf[256];
    __shared__ float red[32];
    const int64_t nb = (pos + 1) / ratio;
    for (int i = threadIdx.x; i < idim; i += blockDim.x) {
        float acc = 0.f;
        for (int j = 0; j < ratio; j++) {
            int64_t r = pos - (ratio - 1) + j;
            if (r < 0) r = 0;
            acc += __bfloat162float(raw[r * idim + i]);
        }
        buf[i] = q4_rnd(acc / ratio);
    }
    __syncthreads();
    q4_norm(buf, ikn, idim, eps, red);
    const float gpos = fmaxf(__fsub_rn(ropef[0], (float) (ratio - 1)), 0.f);
    q4_rope_store(buf, comp + (nb - 1) * idim, idim, rd, invf, gpos);
}

/** scores[b] = sum over heads of relu(bf16(q_h . k_b)) for the visible blocks, -inf beyond. One warp per block. */
__global__ void q4_index_scores_kernel(
        const __nv_bfloat16* __restrict__ qi, const __nv_bfloat16* __restrict__ comp, const int64_t* __restrict__ posl,
        float* __restrict__ scores, int blocks, int ih, int idim, int ratio) {
    extern __shared__ float qs[];     // [ih][idim]
    for (int i = threadIdx.x; i < ih * idim; i += blockDim.x) qs[i] = __bfloat162float(qi[i]);
    __syncthreads();
    const int warp = threadIdx.x >> 5, lane = threadIdx.x & 31;
    const int blk = blockIdx.x * (blockDim.x >> 5) + warp;
    if (blk >= blocks) return;
    const int64_t nb = (posl[0] + 1) / ratio;
    if (blk >= nb) {
        if (lane == 0) scores[blk] = -INFINITY;
        return;
    }
    float k[4];
    const __nv_bfloat16* kr = comp + (int64_t) blk * idim;
    #pragma unroll
    for (int j = 0; j < 4; j++) k[j] = __bfloat162float(kr[lane + 32 * j]);     // idim == 128
    float total = 0.f;
    for (int h = 0; h < ih; h++) {
        float d = 0.f;
        #pragma unroll
        for (int j = 0; j < 4; j++) d = fmaf(qs[h * idim + lane + 32 * j], k[j], d);
        for (int o = 16; o > 0; o >>= 1) d += __shfl_xor_sync(0xffffffffu, d, o);
        total += fmaxf(q4_rnd(d), 0.f);
    }
    if (lane == 0) scores[blk] = total;
}

/** The attended positions of the token: the top blocks' tokens (-1 for a masked block) and the open group's tail. */
__global__ void q4_decode_tokens_kernel(
        const float* __restrict__ vals, const int64_t* __restrict__ idx, const int64_t* __restrict__ posl,
        int64_t* __restrict__ tokens, int top, int ratio) {
    const int width = top * ratio + (ratio - 1);
    const int64_t pos = posl[0];
    const int64_t nb = (pos + 1) / ratio;
    for (int j = blockIdx.x * blockDim.x + threadIdx.x; j < width; j += gridDim.x * blockDim.x) {
        int64_t t;
        if (j < top * ratio) {
            const int i = j / ratio, o = j % ratio;
            t = isfinite(vals[i]) ? idx[i] * ratio + o : -1;
        } else {
            const int64_t c = nb * ratio + (j - top * ratio);
            t = c <= pos ? c : -1;
        }
        tokens[j] = t;
    }
}

/** DeltaNet output: bf16(rmsnorm(core) * w * sigmoid(z)) per row of {@code dv} values. */
__global__ void q4_gdn_gated_norm_kernel(
        const __nv_bfloat16* __restrict__ core, const __nv_bfloat16* __restrict__ z, const float* __restrict__ w,
        __nv_bfloat16* __restrict__ out, int dv, float eps) {
    __shared__ float red[32];
    const int64_t base = (int64_t) blockIdx.x * dv;
    float ss = 0.f;
    for (int i = threadIdx.x; i < dv; i += blockDim.x) {
        const float c = __bfloat162float(core[base + i]);
        ss += c * c;
    }
    ss = blk_sum(ss, red);
    const float r = rsqrtf(__fadd_rn(ss / dv, eps));
    for (int i = threadIdx.x; i < dv; i += blockDim.x) {
        const float n = __fmul_rn(__fmul_rn(__bfloat162float(core[base + i]), r), w[i]);
        const float sg = 1.f / (1.f + __expf(-__bfloat162float(z[base + i])));
        out[base + i] = __float2bfloat16(__fmul_rn(n, sg));
    }
}

extern "C" ST_Tensor smile_q4_decode_prep(ST_Tensor qg, ST_Tensor kp, ST_Tensor vp, ST_Tensor pq, ST_Tensor qn, ST_Tensor kn,
                                          ST_Tensor iqn, ST_Tensor invf, ST_Tensor ropef, ST_Tensor posl, ST_Tensor kc,
                                          ST_Tensor vc, ST_Tensor raw, int rd, double eps, ST_Tensor *out_qi) {
    try {
        smile_torch_clear_error();
        *out_qi = nullptr;
        const at::Tensor& G = require_cuda(qg, "smile_q4_decode_prep: qg");
        const at::Tensor& K = require_cuda(kc, "smile_q4_decode_prep: kc");
        const at::Tensor& R = require_cuda(raw, "smile_q4_decode_prep: raw");
        const int64_t nkv = K.size(0), cap = K.size(1), hd = K.size(2), idim = R.size(1);
        const int64_t nh = G.numel() / (2 * hd);
        const int64_t ih = require_cuda(pq, "smile_q4_decode_prep: pq").numel() / idim - 1;
        if (hd > 256 || idim > 256 || !K.is_contiguous() || !R.is_contiguous() || !vc->t.is_contiguous()) {
            throw std::runtime_error("smile_q4_decode_prep: unsupported shapes");
        }
        c10::cuda::CUDAGuard guard(G.get_device());
        at::Tensor qo = at::empty({nh, hd}, G.options());
        at::Tensor qio = at::empty({ih, idim}, G.options());
        const unsigned blocks = (unsigned) (nh + 2 * nkv + ih + 1);
        q4_decode_prep_kernel<<<blocks, 256, 0, stream_of(G)>>>(
                (const __nv_bfloat16*) G.data_ptr(), (const __nv_bfloat16*) kp->t.data_ptr(),
                (const __nv_bfloat16*) vp->t.data_ptr(), (const __nv_bfloat16*) pq->t.data_ptr(), qn->t.data_ptr<float>(),
                kn->t.data_ptr<float>(), iqn->t.data_ptr<float>(), invf->t.data_ptr<float>(), ropef->t.data_ptr<float>(),
                posl->t.data_ptr<int64_t>(), (__nv_bfloat16*) K.data_ptr(), (__nv_bfloat16*) vc->t.data_ptr(),
                (__nv_bfloat16*) R.data_ptr(), cap, (__nv_bfloat16*) qo.data_ptr(), (__nv_bfloat16*) qio.data_ptr(),
                (int) nh, (int) nkv, (int) ih, (int) hd, (int) idim, rd, (float) eps);
        check_launch("smile_q4_decode_prep");
        *out_qi = new ST_Tensor_{ qio };
        return new ST_Tensor_{ qo };
    } catch (const std::exception& e) {
        set_err(e.what());
        return nullptr;
    }
}

extern "C" int smile_q4_index_pool(ST_Tensor raw, ST_Tensor comp, ST_Tensor posl, ST_Tensor ropef, ST_Tensor ikn, ST_Tensor invf,
                                   int ratio, int rd, double eps) {
    try {
        smile_torch_clear_error();
        const at::Tensor& R = require_cuda(raw, "smile_q4_index_pool: raw");
        const at::Tensor& C = require_cuda(comp, "smile_q4_index_pool: comp");
        const int idim = (int) R.size(1);
        if (idim > 256 || !R.is_contiguous() || !C.is_contiguous()) throw std::runtime_error("smile_q4_index_pool: unsupported shapes");
        c10::cuda::CUDAGuard guard(R.get_device());
        q4_index_pool_kernel<<<1, 128, 0, stream_of(R)>>>(
                (const __nv_bfloat16*) R.data_ptr(), (__nv_bfloat16*) C.data_ptr(), posl->t.data_ptr<int64_t>(),
                ropef->t.data_ptr<float>(), ikn->t.data_ptr<float>(), invf->t.data_ptr<float>(), idim, ratio, rd, (float) eps);
        check_launch("smile_q4_index_pool");
        return 0;
    } catch (const std::exception& e) {
        set_err(e.what());
        return -1;
    }
}

extern "C" ST_Tensor smile_q4_index_scores(ST_Tensor qi, ST_Tensor comp, ST_Tensor posl, int blocks, int ratio) {
    try {
        smile_torch_clear_error();
        const at::Tensor& Q = require_cuda(qi, "smile_q4_index_scores: qi");
        const at::Tensor& C = require_cuda(comp, "smile_q4_index_scores: comp");
        const int ih = (int) Q.size(0), idim = (int) Q.size(1);
        if (idim != 128 || !C.is_contiguous() || C.size(0) < blocks) throw std::runtime_error("smile_q4_index_scores: needs idim 128");
        c10::cuda::CUDAGuard guard(Q.get_device());
        at::Tensor out = at::empty({1, blocks}, Q.options().dtype(at::kFloat));
        const int threads = 256;
        q4_index_scores_kernel<<<(blocks + 7) / 8, threads, (size_t) ih * idim * sizeof(float), stream_of(Q)>>>(
                (const __nv_bfloat16*) Q.data_ptr(), (const __nv_bfloat16*) C.data_ptr(), posl->t.data_ptr<int64_t>(),
                out.data_ptr<float>(), blocks, ih, idim, ratio);
        check_launch("smile_q4_index_scores");
        return new ST_Tensor_{ out };
    } catch (const std::exception& e) {
        set_err(e.what());
        return nullptr;
    }
}

extern "C" ST_Tensor smile_q4_decode_tokens(ST_Tensor vals, ST_Tensor idx, ST_Tensor posl, int top, int ratio) {
    try {
        smile_torch_clear_error();
        const at::Tensor& V = require_cuda(vals, "smile_q4_decode_tokens: vals");
        if (V.scalar_type() != at::kFloat || idx->t.scalar_type() != at::kLong || !V.is_contiguous() || !idx->t.is_contiguous()) {
            throw std::runtime_error("smile_q4_decode_tokens: float values and int64 indices required");
        }
        c10::cuda::CUDAGuard guard(V.get_device());
        const int width = top * ratio + (ratio - 1);
        at::Tensor out = at::empty({1, width}, V.options().dtype(at::kLong));
        q4_decode_tokens_kernel<<<(width + 255) / 256, 256, 0, stream_of(V)>>>(
                V.data_ptr<float>(), idx->t.data_ptr<int64_t>(), posl->t.data_ptr<int64_t>(), out.data_ptr<int64_t>(), top, ratio);
        check_launch("smile_q4_decode_tokens");
        return new ST_Tensor_{ out };
    } catch (const std::exception& e) {
        set_err(e.what());
        return nullptr;
    }
}

extern "C" ST_Tensor smile_q4_gdn_gated_norm(ST_Tensor core, ST_Tensor z, ST_Tensor w, double eps) {
    try {
        smile_torch_clear_error();
        at::Tensor C = require_cuda(core, "smile_q4_gdn_gated_norm: core").contiguous();
        at::Tensor Z = require_cuda(z, "smile_q4_gdn_gated_norm: z").contiguous();
        if (C.scalar_type() != at::kBFloat16 || Z.scalar_type() != at::kBFloat16 || C.sizes() != Z.sizes() || C.dim() != 2
                || w->t.scalar_type() != at::kFloat || w->t.numel() != C.size(1)) {
            throw std::runtime_error("smile_q4_gdn_gated_norm: bf16 [R, dv] core and z and a float [dv] weight required");
        }
        c10::cuda::CUDAGuard guard(C.get_device());
        at::Tensor out = at::empty_like(C);
        const int dv = (int) C.size(1);
        q4_gdn_gated_norm_kernel<<<(unsigned) C.size(0), dv >= 128 ? 128 : 64, 0, stream_of(C)>>>(
                (const __nv_bfloat16*) C.data_ptr(), (const __nv_bfloat16*) Z.data_ptr(), w->t.data_ptr<float>(),
                (__nv_bfloat16*) out.data_ptr(), dv, (float) eps);
        check_launch("smile_q4_gdn_gated_norm");
        return new ST_Tensor_{ out };
    } catch (const std::exception& e) {
        set_err(e.what());
        return nullptr;
    }
}

// ------------------------------------------------------------------------------------------------ Qwen4 hyper-connections
// Each kernel reproduces the bf16 rounding points of the torch op sequence it replaces.

__device__ __forceinline__ float hc_rnd(float v) { return __bfloat162float(__float2bfloat16(v)); }

/** One block per (row, branch): y = bf16(x * rsqrt(mean(x^2) + eps) * w) over a group of {@code dim} values. */
__global__ void hc_norm_kernel(const __nv_bfloat16* __restrict__ x, const float* __restrict__ w,
                               __nv_bfloat16* __restrict__ y, int dim, int hc, float eps) {
    const int64_t base = (int64_t) blockIdx.x * dim;
    float ss = 0.f;
    for (int i = threadIdx.x; i < dim; i += blockDim.x) {
        float v = __bfloat162float(x[base + i]);
        ss += v * v;
    }
    __shared__ float smem[32];
    const int lane = threadIdx.x & 31, warp = threadIdx.x >> 5;
    for (int o = 16; o > 0; o >>= 1) ss += __shfl_xor_sync(0xffffffffu, ss, o);
    if (lane == 0) smem[warp] = ss;
    __syncthreads();
    float tot = 0.f;
    for (int i = 0; i < (blockDim.x >> 5); i++) tot += smem[i];
    const float r = rsqrtf(tot / dim + eps);
    const int64_t woff = (int64_t) (blockIdx.x % hc) * dim;
    for (int i = threadIdx.x; i < dim; i += blockDim.x) {
        y[base + i] = __float2bfloat16(__bfloat162float(x[base + i]) * r * w[woff + i]);
    }
}

/** out[t, i] = bf16(sum_b bf16(bf16(sigmoid(g[t, b, i])) * n[t, b, i]) / hc). */
__global__ void hc_gate_mix_kernel(const __nv_bfloat16* __restrict__ g, const __nv_bfloat16* __restrict__ n,
                                   __nv_bfloat16* __restrict__ out, int64_t tokens, int hc, int dim) {
    const int64_t total = tokens * dim;
    for (int64_t idx = (int64_t) blockIdx.x * blockDim.x + threadIdx.x; idx < total; idx += (int64_t) gridDim.x * blockDim.x) {
        const int64_t t = idx / dim;
        const int i = (int) (idx - t * dim);
        float acc = 0.f;
        for (int b = 0; b < hc; b++) {
            const int64_t o = (t * hc + b) * dim + i;
            const float sg = hc_rnd(1.f / (1.f + __expf(-__bfloat162float(g[o]))));
            acc += hc_rnd(sg * __bfloat162float(n[o]));
        }
        out[idx] = __float2bfloat16(acc / hc);
    }
}

/** out[t, b, i] = bf16(x[t, b, i] + bf16(blockOut[t, i] * inj[t, b])), inj = bf16(2 * bf16(sigmoid(bf16(proj[t, b] / hc)))). */
__global__ void hc_combine_kernel(const __nv_bfloat16* __restrict__ x, const __nv_bfloat16* __restrict__ blk,
                                  const __nv_bfloat16* __restrict__ proj, __nv_bfloat16* __restrict__ out,
                                  int64_t tokens, int hc, int dim) {
    const int64_t total = tokens * hc * dim;
    for (int64_t idx = (int64_t) blockIdx.x * blockDim.x + threadIdx.x; idx < total; idx += (int64_t) gridDim.x * blockDim.x) {
        const int64_t tb = idx / dim;
        const int i = (int) (idx - tb * dim);
        const int64_t t = tb / hc;
        const float d = hc_rnd(__bfloat162float(proj[tb]) / hc);
        const float sg = hc_rnd(1.f / (1.f + __expf(-d)));
        const float inj = hc_rnd(sg * 2.f);
        const float m = hc_rnd(__bfloat162float(blk[t * dim + i]) * inj);
        out[idx] = __float2bfloat16(__bfloat162float(x[idx]) + m);
    }
}

/** {@code bf16(gemma rms norm)} of {@code x [T, hc*dim]} per branch with a float32 factor {@code w [hc*dim]} (= 1 + weight). */
extern "C" ST_Tensor smile_hc_norm(ST_Tensor x, ST_Tensor w, double eps, int64_t hc) {
    try {
        smile_torch_clear_error();
        at::Tensor xt = require_cuda(x, "smile_hc_norm: x").contiguous();
        at::Tensor wt = require_cuda(w, "smile_hc_norm: w").contiguous();
        if (xt.scalar_type() != at::kBFloat16 || wt.scalar_type() != at::kFloat || xt.dim() != 2 || hc < 1
                || xt.size(1) % hc != 0 || wt.numel() != xt.size(1)) {
            throw std::runtime_error("smile_hc_norm: bf16 [T, hc*dim] and float [hc*dim] required");
        }
        c10::cuda::CUDAGuard guard(xt.get_device());
        const int64_t dim = xt.size(1) / hc, t = xt.size(0);
        at::Tensor y = at::empty_like(xt);
        if (t > 0) {
            // one block per (row, branch); blockIdx.x % hc is the branch
            hc_norm_kernel<<<(unsigned) (t * hc), 256, 0, stream_of(xt)>>>(
                    (const __nv_bfloat16*) xt.data_ptr(), wt.data_ptr<float>(), (__nv_bfloat16*) y.data_ptr(), (int) dim, (int) hc, (float) eps);
            check_launch("smile_hc_norm");
        }
        return new ST_Tensor_{ y };
    } catch (const std::exception& e) {
        set_err(e.what());
        return nullptr;
    }
}

extern "C" ST_Tensor smile_hc_gate_mix(ST_Tensor g, ST_Tensor n, int64_t hc) {
    try {
        smile_torch_clear_error();
        at::Tensor gt = require_cuda(g, "smile_hc_gate_mix: g").contiguous();
        at::Tensor nt = require_cuda(n, "smile_hc_gate_mix: n").contiguous();
        if (gt.scalar_type() != at::kBFloat16 || nt.scalar_type() != at::kBFloat16 || gt.sizes() != nt.sizes()
                || gt.dim() != 2 || hc < 1 || gt.size(1) % hc != 0) {
            throw std::runtime_error("smile_hc_gate_mix: matching bf16 [T, hc*dim] required");
        }
        c10::cuda::CUDAGuard guard(gt.get_device());
        const int64_t dim = gt.size(1) / hc, t = gt.size(0);
        at::Tensor out = at::empty({t, dim}, gt.options());
        if (t > 0) {
            const int64_t total = t * dim;
            hc_gate_mix_kernel<<<(unsigned) std::min<int64_t>((total + 255) / 256, 4096), 256, 0, stream_of(gt)>>>(
                    (const __nv_bfloat16*) gt.data_ptr(), (const __nv_bfloat16*) nt.data_ptr(),
                    (__nv_bfloat16*) out.data_ptr(), t, (int) hc, (int) dim);
            check_launch("smile_hc_gate_mix");
        }
        return new ST_Tensor_{ out };
    } catch (const std::exception& e) {
        set_err(e.what());
        return nullptr;
    }
}

extern "C" ST_Tensor smile_hc_combine(ST_Tensor x, ST_Tensor blk, ST_Tensor proj, int64_t hc) {
    try {
        smile_torch_clear_error();
        at::Tensor xt = require_cuda(x, "smile_hc_combine: x").contiguous();
        at::Tensor bt = require_cuda(blk, "smile_hc_combine: blockOut").contiguous();
        at::Tensor pt = require_cuda(proj, "smile_hc_combine: proj").contiguous();
        if (xt.scalar_type() != at::kBFloat16 || bt.scalar_type() != at::kBFloat16 || pt.scalar_type() != at::kBFloat16
                || xt.dim() != 2 || hc < 1 || xt.size(1) % hc != 0 || bt.numel() != xt.numel() / hc
                || pt.numel() != xt.size(0) * hc) {
            throw std::runtime_error("smile_hc_combine: bf16 x [T, hc*dim], blockOut [T, dim], proj [T, hc] required");
        }
        c10::cuda::CUDAGuard guard(xt.get_device());
        const int64_t dim = xt.size(1) / hc, t = xt.size(0);
        at::Tensor out = at::empty_like(xt);
        if (t > 0) {
            const int64_t total = t * hc * dim;
            hc_combine_kernel<<<(unsigned) std::min<int64_t>((total + 255) / 256, 4096), 256, 0, stream_of(xt)>>>(
                    (const __nv_bfloat16*) xt.data_ptr(), (const __nv_bfloat16*) bt.data_ptr(),
                    (const __nv_bfloat16*) pt.data_ptr(), (__nv_bfloat16*) out.data_ptr(), t, (int) hc, (int) dim);
            check_launch("smile_hc_combine");
        }
        return new ST_Tensor_{ out };
    } catch (const std::exception& e) {
        set_err(e.what());
        return nullptr;
    }
}

/** Returns 0 when written, -1 (error set) when the layout is unsupported; nothing is written then. */
extern "C" int smile_kv_write(ST_Tensor k_layer, ST_Tensor v_layer, ST_Tensor k, ST_Tensor v, ST_Tensor slots) {
    try {
        smile_torch_clear_error();
        const at::Tensor& kc = require_cuda(k_layer, "smile_kv_write: k_layer");
        const at::Tensor& vc = require_cuda(v_layer, "smile_kv_write: v_layer");
        const at::Tensor& kt = require_cuda(k, "smile_kv_write: k");
        const at::Tensor& vt = require_cuda(v, "smile_kv_write: v");
        const at::Tensor& sl = require_cuda(slots, "smile_kv_write: slots");
        if (!kc.is_contiguous() || !vc.is_contiguous() || !kt.is_contiguous() || !vt.is_contiguous()
                || kc.scalar_type() != kt.scalar_type() || vc.scalar_type() != vt.scalar_type()
                || kt.scalar_type() != vt.scalar_type() || sl.scalar_type() != at::kLong || !sl.is_contiguous()
                || kt.numel() != vt.numel() || kt.numel() % std::max<int64_t>(sl.numel(), 1) != 0) {
            throw std::runtime_error("smile_kv_write: unsupported dtype/layout");
        }
        const int64_t tokens = sl.numel();
        if (tokens == 0) return 0;
        const int64_t row_elems = kt.numel() / tokens;
        const int64_t row_bytes = row_elems * kt.element_size();
        if (row_bytes % 16 != 0 || kc.numel() % row_elems != 0 || vc.numel() % row_elems != 0
                || ((uintptr_t) kt.data_ptr() % 16) || ((uintptr_t) vt.data_ptr() % 16)
                || ((uintptr_t) kc.data_ptr() % 16) || ((uintptr_t) vc.data_ptr() % 16)) {
            throw std::runtime_error("smile_kv_write: unsupported row size/alignment");
        }
        c10::cuda::CUDAGuard guard(kt.get_device());
        const int row_vec = (int) (row_bytes / 16);
        dim3 grid((unsigned) tokens, (unsigned) std::min(4, (row_vec + 255) / 256));
        kv_write_kernel<<<grid, 256, 0, stream_of(kt)>>>(
                (const uint4*) kt.data_ptr(), (const uint4*) vt.data_ptr(), (uint4*) kc.data_ptr(),
                (uint4*) vc.data_ptr(), sl.data_ptr<int64_t>(), row_vec);
        check_launch("smile_kv_write");
        return 0;
    } catch (const std::exception& e) {
        set_err(e.what());
        return -1;
    }
}

extern "C" ST_Tensor smile_qk_norm_rope(ST_Tensor q, ST_Tensor k, ST_Tensor qw, ST_Tensor kw,
                                        ST_Tensor cos, ST_Tensor sin, int rotary_dim, double eps,
                                        ST_Tensor *out_k) {
    try {
        smile_torch_clear_error();
        *out_k = nullptr;
        at::Tensor qt = require_cuda(q, "smile_qk_norm_rope: q");
        at::Tensor kt = require_cuda(k, "smile_qk_norm_rope: k");
        // Slices of a fused projection are fine: heads must be contiguous and tokens uniformly strided.
        // Heads may be strided (Qwen interleaves a gate after every query head); only D must be unit stride.
        auto token_strided = [](const at::Tensor& t) {
            return t.dim() == 4 && t.stride(3) == 1 && t.stride(2) >= t.size(3)
                   && t.stride(0) == t.size(1) * t.stride(1);
        };
        if (!token_strided(qt)) qt = qt.contiguous();
        if (!token_strided(kt)) kt = kt.contiguous();
        if (qt.dim() != 4 || kt.dim() != 4 || qt.scalar_type() != kt.scalar_type()) {
            throw std::runtime_error("smile_qk_norm_rope: q/k must be rank-4 [B,S,H,D] of one dtype");
        }
        const int64_t d = qt.size(3);
        if (kt.size(3) != d || kt.size(0) != qt.size(0) || kt.size(1) != qt.size(1)) {
            throw std::runtime_error("smile_qk_norm_rope: q/k shape mismatch");
        }
        if (rotary_dim <= 0 || (rotary_dim & 1) != 0 || rotary_dim > d) {
            throw std::runtime_error("smile_qk_norm_rope: invalid rotary_dim");
        }
        const auto dtype = qt.scalar_type();
        at::Tensor qwt = require_cuda(qw, "smile_qk_norm_rope: qw").to(dtype).contiguous();
        at::Tensor kwt = require_cuda(kw, "smile_qk_norm_rope: kw").to(dtype).contiguous();
        at::Tensor ct = require_cuda(cos, "smile_qk_norm_rope: cos").reshape({-1, rotary_dim});
        at::Tensor st = require_cuda(sin, "smile_qk_norm_rope: sin").reshape({-1, rotary_dim});
        if (ct.scalar_type() != at::kFloat && ct.scalar_type() != dtype) ct = ct.to(at::kFloat);
        if (st.scalar_type() != ct.scalar_type()) st = st.to(ct.scalar_type());
        ct = ct.contiguous();
        st = st.contiguous();
        const int64_t tokens = qt.size(0) * qt.size(1);
        const int hq = (int) qt.size(2);
        const int hk = (int) kt.size(2);
        if (ct.size(0) <= 0 || (tokens % ct.size(0)) != 0) {
            throw std::runtime_error("smile_qk_norm_rope: cos rows do not divide the token count");
        }
        c10::cuda::CUDAGuard guard(qt.get_device());
        at::Tensor qo = at::empty(qt.sizes(), qt.options());
        at::Tensor ko = at::empty(kt.sizes(), kt.options());
        const int warps = 4;
        const int64_t items = tokens * (hq + hk);
        const unsigned blocks = (unsigned) ((items + warps - 1) / warps);
        const size_t smem = (size_t) warps * d * sizeof(float);
        DISPATCH_FLOAT(dtype, "smile_qk_norm_rope", [&] {
            qk_norm_rope_kernel<T><<<blocks, warps * 32, smem, stream_of(qt)>>>(
                    qt.data_ptr<T>(), kt.data_ptr<T>(), qwt.data_ptr<T>(), kwt.data_ptr<T>(),
                    ct.data_ptr(), st.data_ptr(), ct.scalar_type() == at::kFloat ? 1 : 0,
                    qo.data_ptr<T>(), ko.data_ptr<T>(), qt.stride(1), kt.stride(1), qt.stride(2), kt.stride(2), tokens, hq, hk, (int) d, rotary_dim,
                    (int) ct.size(0), (float) eps);
            return 0;
        });
        check_launch("smile_qk_norm_rope");
        *out_k = new ST_Tensor_{ ko };
        return new ST_Tensor_{ qo };
    } catch (const std::exception& e) {
        set_err(e.what());
        return nullptr;
    }
}

extern "C" ST_Tensor smile_swiglu_oai(ST_Tensor gate, ST_Tensor up, double alpha, double limit) {
    try {
        smile_torch_clear_error();
        at::Tensor g = require_cuda(gate, "smile_swiglu_oai: gate");
        at::Tensor u = require_cuda(up, "smile_swiglu_oai: up");
        if (g.dim() != 2 || u.sizes() != g.sizes() || g.scalar_type() != u.scalar_type()
            || g.stride(1) != 1 || u.stride(1) != 1) {
            throw std::runtime_error("smile_swiglu_oai: gate/up must be matching [T, I] with unit column stride");
        }
        c10::cuda::CUDAGuard guard(g.get_device());
        at::Tensor out = at::empty({g.size(0), g.size(1)}, g.options());
        const int64_t n = out.numel();
        if (n == 0) return new ST_Tensor_{ out };
        const int threads = 256;
        const unsigned blocks = (unsigned) std::min<int64_t>((n + threads - 1) / threads, 4096);
        DISPATCH_FLOAT(g.scalar_type(), "smile_swiglu_oai", [&] {
            swiglu_oai_kernel<T><<<blocks, threads, 0, stream_of(g)>>>(
                    g.data_ptr<T>(), u.data_ptr<T>(), out.data_ptr<T>(), g.size(0), (int) g.size(1),
                    g.stride(0), u.stride(0), (float) alpha, (float) limit);
            return 0;
        });
        check_launch("smile_swiglu_oai");
        return new ST_Tensor_{ out };
    } catch (const std::exception& e) {
        set_err(e.what());
        return nullptr;
    }
}

extern "C" ST_Tensor smile_moe_route(ST_Tensor logits, ST_Tensor bias, int top_k, double scale,
                                     ST_Tensor *out_weights) {
    try {
        smile_torch_clear_error();
        *out_weights = nullptr;
        at::Tensor l = require_cuda(logits, "smile_moe_route: logits");
        at::Tensor b = require_cuda(bias, "smile_moe_route: bias");
        if (l.scalar_type() != at::kFloat || b.scalar_type() != at::kFloat || l.dim() != 2) {
            throw std::runtime_error("smile_moe_route: logits [T,E] and bias must be float32");
        }
        const int64_t tokens = l.size(0);
        const int64_t experts = l.size(1);
        if (experts % 32 != 0 || experts > 32 * kMaxPerLane || b.numel() != experts) {
            throw std::runtime_error("smile_moe_route: E must be a multiple of 32, at most 1024, and match bias");
        }
        if (top_k <= 0 || top_k > 16 || top_k > experts) {
            throw std::runtime_error("smile_moe_route: top_k must be in [1, 16]");
        }
        l = l.contiguous();
        b = b.contiguous();
        c10::cuda::CUDAGuard guard(l.get_device());
        at::Tensor ids = at::empty({tokens, top_k}, l.options().dtype(at::kInt));
        at::Tensor weights = at::empty({tokens, top_k}, l.options());
        if (tokens > 0) {
            const int warps = 4;
            moe_route_kernel<<<(unsigned) ((tokens + warps - 1) / warps), warps * 32, 0, stream_of(l)>>>(
                    l.data_ptr<float>(), b.data_ptr<float>(), ids.data_ptr<int32_t>(), weights.data_ptr<float>(),
                    (int) tokens, (int) experts, top_k, (float) scale);
            check_launch("smile_moe_route");
        }
        *out_weights = new ST_Tensor_{ weights };
        return new ST_Tensor_{ ids };
    } catch (const std::exception& e) {
        set_err(e.what());
        return nullptr;
    }
}

extern "C" ST_Tensor smile_msa_decode_mask(ST_Tensor q, ST_Tensor cache, ST_Tensor slots, ST_Tensor positions,
                                           int length, int block_size, int topk, int init_blocks,
                                           int local_blocks) {
    try {
        smile_torch_clear_error();
        at::Tensor qt = require_cuda(q, "smile_msa_decode_mask: q").contiguous();
        at::Tensor ct = require_cuda(cache, "smile_msa_decode_mask: cache");
        at::Tensor st = require_cuda(slots, "smile_msa_decode_mask: slots");
        at::Tensor pt = require_cuda(positions, "smile_msa_decode_mask: positions");
        if (qt.dim() != 3 || ct.scalar_type() != qt.scalar_type() || !ct.is_contiguous()) {
            throw std::runtime_error("smile_msa_decode_mask: q [B,G,D] and a contiguous cache of the same dtype");
        }
        const int batch = (int) qt.size(0);
        const int groups = (int) qt.size(1);
        const int d = (int) qt.size(2);
        if (groups > kMsaMaxGroups || d % 32 != 0 || d > 256 || ct.numel() % d != 0 || ct.size(-1) != d
            || (ct.dim() == 3 && ct.size(1) != 1)) {
            throw std::runtime_error("smile_msa_decode_mask: unsupported shape (groups <= 8, one shared key head)");
        }
        if (st.scalar_type() != at::kLong || st.numel() != (int64_t) batch * length
            || pt.scalar_type() != at::kInt || pt.numel() != batch) {
            throw std::runtime_error("smile_msa_decode_mask: slots must be int64 [B*L], positions int32 [B]");
        }
        const int num_blocks = (length + block_size - 1) / block_size;
        if (num_blocks > kMsaMaxBlocks || block_size <= 0 || length <= 0) {
            throw std::runtime_error("smile_msa_decode_mask: too many blocks for the shared-memory scorer");
        }
        st = st.contiguous();
        pt = pt.contiguous();
        c10::cuda::CUDAGuard guard(qt.get_device());
        at::Tensor scores = at::empty({batch, groups, num_blocks}, qt.options().dtype(at::kFloat));
        at::Tensor mask = at::empty({batch, groups, 1, length}, qt.options());
        const int threads1 = 128;
        const size_t smem1 = ((size_t) groups * d + (threads1 / 32) * groups) * sizeof(float);
        const size_t smem2 = (size_t) num_blocks * (sizeof(float) + 1);
        DISPATCH_FLOAT(qt.scalar_type(), "smile_msa_decode_mask", [&] {
            msa_block_score_kernel<T><<<dim3(num_blocks, batch), threads1, smem1, stream_of(qt)>>>(
                    qt.data_ptr<T>(), ct.data_ptr<T>(), st.data_ptr<int64_t>(), pt.data_ptr<int>(),
                    scores.data_ptr<float>(), groups, d, length, block_size, num_blocks, 1, 0);
            msa_select_mask_kernel<T><<<dim3(groups, batch), 256, smem2, stream_of(qt)>>>(
                    scores.data_ptr<float>(), pt.data_ptr<int>(), mask.data_ptr<T>(), nullptr, groups, length,
                    block_size, num_blocks, topk, init_blocks, local_blocks, 1, 0);
            return 0;
        });
        check_launch("smile_msa_decode_mask");
        return new ST_Tensor_{ mask };
    } catch (const std::exception& e) {
        set_err(e.what());
        return nullptr;
    }
}

extern "C" ST_Tensor smile_msa_decode_select(ST_Tensor q, ST_Tensor cache, ST_Tensor slots, ST_Tensor positions,
                                             int length, int block_size, int topk, int init_blocks,
                                             int local_blocks, int seqlen) {
    try {
        smile_torch_clear_error();
        at::Tensor qt = require_cuda(q, "smile_msa_decode_select: q").contiguous();
        at::Tensor ct = require_cuda(cache, "smile_msa_decode_select: cache");
        at::Tensor st = require_cuda(slots, "smile_msa_decode_select: slots");
        at::Tensor pt = require_cuda(positions, "smile_msa_decode_select: positions");
        if (qt.dim() != 3 || ct.scalar_type() != qt.scalar_type() || !ct.is_contiguous()) {
            throw std::runtime_error("smile_msa_decode_select: q [B,G,D] and a contiguous cache of the same dtype");
        }
        const int tokens = (int) qt.size(0);
        const int batch = (int) pt.numel();
        const int groups = (int) qt.size(1);
        const int d = (int) qt.size(2);
        if (groups > kMsaMaxGroups || d % 32 != 0 || d > 256 || ct.size(-1) != d
            || (ct.dim() == 3 && ct.size(1) != 1)) {
            throw std::runtime_error("smile_msa_decode_select: unsupported shape (groups <= 8, one shared key head)");
        }
        if (seqlen <= 0 || tokens != batch * seqlen || st.scalar_type() != at::kLong
            || st.numel() != (int64_t) batch * length || pt.scalar_type() != at::kInt || topk <= 0) {
            throw std::runtime_error("smile_msa_decode_select: slots must be int64 [B*L], positions int32 [B]");
        }
        const int num_blocks = (length + block_size - 1) / block_size;
        if (num_blocks > kMsaMaxBlocks || block_size <= 0 || length <= 0) {
            throw std::runtime_error("smile_msa_decode_select: too many blocks for the shared-memory scorer");
        }
        st = st.contiguous();
        pt = pt.contiguous();
        c10::cuda::CUDAGuard guard(qt.get_device());
        at::Tensor scores = at::empty({tokens, groups, num_blocks}, qt.options().dtype(at::kFloat));
        at::Tensor sel = at::empty({tokens, groups, topk}, qt.options().dtype(at::kInt));
        const int threads1 = 128;
        const size_t smem1 = ((size_t) groups * d + (threads1 / 32) * groups) * sizeof(float);
        const size_t smem2 = (size_t) num_blocks * (sizeof(float) + 1);
        const int score_tok = groups == 1 || groups == 2 || groups == 4 || groups == 8 ? 128 / groups : 0;
        if (mmtc::tc_enabled() && qt.scalar_type() == at::kBFloat16 && score_tok > 0 && d == mmtc::kD && block_size == mmtc::kKeys
            && tokens >= score_tok && (batch == 1 || seqlen % score_tok == 0)
            && (tokens + score_tok - 1) / score_tok <= 65535) {
            static bool attr_done[64][4] = {};
            const int dev = qt.get_device();
            const int variant = groups == 1 ? 0 : groups == 2 ? 1 : groups == 4 ? 2 : 3;
            const dim3 grid(num_blocks, (tokens + score_tok - 1) / score_tok);
            const bool set_attr = dev >= 0 && dev < 64 && !attr_done[dev][variant];
            const size_t tile = mmtc::kTileBytes;
#define MM_SCORE_TC(G)                                                                                                    \
            if (groups == G) {                                                                                           \
                if (set_attr) cudaFuncSetAttribute(mmtc::msa_score_tc_kernel<G>, cudaFuncAttributeMaxDynamicSharedMemorySize, (int) tile); \
                mmtc::msa_score_tc_kernel<G><<<grid, 128, tile, stream_of(qt)>>>(                                        \
                        qt.data_ptr<at::BFloat16>(), ct.data_ptr<at::BFloat16>(), st.data_ptr<int64_t>(), pt.data_ptr<int>(), \
                        scores.data_ptr<float>(), length, num_blocks, seqlen, tokens);                                   \
            }
            MM_SCORE_TC(1) MM_SCORE_TC(2) MM_SCORE_TC(4) MM_SCORE_TC(8)
#undef MM_SCORE_TC
            if (set_attr) attr_done[dev][variant] = true;
            for (int t0 = 0; t0 < tokens; t0 += kMaxGridY) {
                const int n = std::min(kMaxGridY, tokens - t0);
                msa_select_mask_kernel<at::BFloat16><<<dim3(groups, n), 256, smem2, stream_of(qt)>>>(
                        scores.data_ptr<float>(), pt.data_ptr<int>(), nullptr, sel.data_ptr<int>(), groups, length,
                        block_size, num_blocks, topk, init_blocks, local_blocks, seqlen, t0);
            }
            check_launch("smile_msa_decode_select");
            return new ST_Tensor_{ sel };
        }
        if (mmtc::tc_enabled() && qt.scalar_type() == at::kBFloat16 && d == mmtc::kD && block_size == mmtc::kKeys) {
            for (int t0 = 0; t0 < tokens; t0 += kMaxGridY) {
                const int n = std::min(kMaxGridY, tokens - t0);
                mmtc::msa_score_keys_kernel<<<dim3(num_blocks, n), 128, 0, stream_of(qt)>>>(
                        qt.data_ptr<at::BFloat16>(), ct.data_ptr<at::BFloat16>(), st.data_ptr<int64_t>(), pt.data_ptr<int>(),
                        scores.data_ptr<float>(), groups, length, num_blocks, seqlen, t0);
                msa_select_mask_kernel<at::BFloat16><<<dim3(groups, n), 256, smem2, stream_of(qt)>>>(
                        scores.data_ptr<float>(), pt.data_ptr<int>(), nullptr, sel.data_ptr<int>(), groups, length,
                        block_size, num_blocks, topk, init_blocks, local_blocks, seqlen, t0);
            }
            check_launch("smile_msa_decode_select");
            return new ST_Tensor_{ sel };
        }
        DISPATCH_FLOAT(qt.scalar_type(), "smile_msa_decode_select", [&] {
            for (int t0 = 0; t0 < tokens; t0 += kMaxGridY) {
                const int n = std::min(kMaxGridY, tokens - t0);
                msa_block_score_kernel<T><<<dim3(num_blocks, n), threads1, smem1, stream_of(qt)>>>(
                        qt.data_ptr<T>(), ct.data_ptr<T>(), st.data_ptr<int64_t>(), pt.data_ptr<int>(),
                        scores.data_ptr<float>(), groups, d, length, block_size, num_blocks, seqlen, t0);
                msa_select_mask_kernel<T><<<dim3(groups, n), 256, smem2, stream_of(qt)>>>(
                        scores.data_ptr<float>(), pt.data_ptr<int>(), nullptr, sel.data_ptr<int>(), groups, length,
                        block_size, num_blocks, topk, init_blocks, local_blocks, seqlen, t0);
            }
            return 0;
        });
        check_launch("smile_msa_decode_select");
        return new ST_Tensor_{ sel };
    } catch (const std::exception& e) {
        set_err(e.what());
        return nullptr;
    }
}

extern "C" ST_Tensor smile_sparse_decode_attention(ST_Tensor q, ST_Tensor k_layer, ST_Tensor v_layer,
                                                   ST_Tensor slots, ST_Tensor positions, ST_Tensor sel,
                                                   int length, double scale, int seqlen) {
    try {
        smile_torch_clear_error();
        at::Tensor qt = require_cuda(q, "smile_sparse_decode_attention: q").contiguous();
        at::Tensor kt = require_cuda(k_layer, "smile_sparse_decode_attention: k");
        at::Tensor vt = require_cuda(v_layer, "smile_sparse_decode_attention: v");
        at::Tensor st = require_cuda(slots, "smile_sparse_decode_attention: slots");
        at::Tensor pt = require_cuda(positions, "smile_sparse_decode_attention: positions");
        at::Tensor lt = require_cuda(sel, "smile_sparse_decode_attention: sel");
        if (qt.dim() != 3 || qt.scalar_type() != at::kBFloat16 || kt.scalar_type() != at::kBFloat16
            || vt.scalar_type() != at::kBFloat16 || !kt.is_contiguous() || !vt.is_contiguous()
            || kt.dim() != 3 || vt.sizes() != kt.sizes()) {
            throw std::runtime_error("smile_sparse_decode_attention: bf16 q [B,H,D] and contiguous k/v [slots,G,D]");
        }
        const int tokens = (int) qt.size(0);
        const int batch = (int) pt.numel();
        const int heads = (int) qt.size(1);
        const int kv_heads = (int) kt.size(1);
        const int rep = kv_heads > 0 ? heads / kv_heads : 0;
        if (qt.size(2) != kSdDim || kt.size(2) != kSdDim || kv_heads <= 0 || heads != kv_heads * rep
            || (rep != 16 && rep != 8)) {
            throw std::runtime_error("smile_sparse_decode_attention: needs head_dim 128 and 16 or 8 query heads per KV head");
        }
        if (lt.scalar_type() != at::kInt || lt.dim() != 3 || lt.size(0) != tokens || lt.size(1) != kv_heads
            || st.scalar_type() != at::kLong || st.numel() != (int64_t) batch * length
            || pt.scalar_type() != at::kInt || seqlen <= 0 || tokens != batch * seqlen) {
            throw std::runtime_error("smile_sparse_decode_attention: sel/slots/positions have the wrong shape or dtype");
        }
        const int topk = (int) lt.size(2);
        st = st.contiguous();
        pt = pt.contiguous();
        lt = lt.contiguous();
        c10::cuda::CUDAGuard guard(qt.get_device());
        // The attribute is per device (ranks run on different devices). Set it once per device, during the eager
        // warmup, so nothing but stream work happens while a CUDA graph is being captured.
        static bool attr_done[64][2] = {};
        const int dev = qt.get_device();
        if (dev < 0 || dev >= 64) throw std::runtime_error("smile_sparse_decode_attention: device index out of range");
        const int variant = rep == 16 ? 0 : 1;
        if (!attr_done[dev][variant]) {
            const cudaError_t attr = rep == 16
                    ? cudaFuncSetAttribute(sparse_decode_partial_kernel<16>, cudaFuncAttributeMaxDynamicSharedMemorySize,
                                           (int) sd_smem(16))
                    : cudaFuncSetAttribute(sparse_decode_partial_kernel<8>, cudaFuncAttributeMaxDynamicSharedMemorySize,
                                           (int) sd_smem(8));
            if (attr != cudaSuccess) {
                throw std::runtime_error(std::string("smile_sparse_decode_attention: ") + cudaGetErrorString(attr));
            }
            attr_done[dev][variant] = true;
        }
        if (mmtc::tc_enabled() && rep == 8 && kv_heads <= 65535 && tokens >= 512 && (batch == 1 || seqlen % mmtc::kAttnTokens == 0)) {
            const int num_blocks = (length + kSdBlock - 1) / kSdBlock;
            const size_t smem = 2 * (size_t) mmtc::kTileBytes + (size_t) ((num_blocks + 3) / 4) * 4;
            static bool attr_done_tc[64] = {};
            if (dev >= 0 && dev < 64 && !attr_done_tc[dev]) {
                cudaFuncSetAttribute(mmtc::sparse_attn_tc_kernel, cudaFuncAttributeMaxDynamicSharedMemorySize, 100 * 1024);
                attr_done_tc[dev] = true;
            }
            if (smem <= 100 * 1024) {
                at::Tensor out_tc = at::empty({tokens, heads, kSdDim}, qt.options());
                mmtc::sparse_attn_tc_kernel<<<dim3((tokens + mmtc::kAttnTokens - 1) / mmtc::kAttnTokens, kv_heads), 128, smem,
                                              stream_of(qt)>>>(
                        qt.data_ptr<at::BFloat16>(), kt.data_ptr<at::BFloat16>(), vt.data_ptr<at::BFloat16>(),
                        st.data_ptr<int64_t>(), pt.data_ptr<int>(), lt.data_ptr<int>(), out_tc.data_ptr<at::BFloat16>(), heads,
                        kv_heads, length, topk, num_blocks, (float) scale, seqlen, tokens);
                check_launch("smile_sparse_decode_attention");
                return new ST_Tensor_{ out_tc };
            }
        }
        // Partial softmax state is chunk-local: bound the workspace (~256 MB) and loop over token chunks.
        const int64_t per_token = (int64_t) kv_heads * topk * rep * kSdDim * 4;
        const int chunk = (int) std::max<int64_t>(1, std::min<int64_t>(
                std::min<int64_t>(tokens, kMaxGridY), (256LL << 20) / per_token));
        const int64_t parts = (int64_t) chunk * kv_heads * topk;
        at::Tensor part_o = at::empty({parts, rep, kSdDim}, qt.options().dtype(at::kFloat));
        at::Tensor part_m = at::empty({parts, rep}, qt.options().dtype(at::kFloat));
        at::Tensor part_l = at::empty({parts, rep}, qt.options().dtype(at::kFloat));
        at::Tensor out = at::empty({tokens, heads, kSdDim}, qt.options());
        for (int t0 = 0; t0 < tokens; t0 += chunk) {
            const int n = std::min(chunk, tokens - t0);
            if (rep == 16) {
                sparse_decode_partial_kernel<16><<<dim3(topk, kv_heads, n), 256, sd_smem(16), stream_of(qt)>>>(
                        qt.data_ptr<at::BFloat16>(), kt.data_ptr<at::BFloat16>(), vt.data_ptr<at::BFloat16>(),
                        st.data_ptr<int64_t>(), pt.data_ptr<int>(), lt.data_ptr<int>(), part_o.data_ptr<float>(),
                        part_m.data_ptr<float>(), part_l.data_ptr<float>(), heads, kv_heads, length, topk,
                        (float) scale, seqlen, t0);
                sparse_decode_combine_kernel<16><<<dim3(kv_heads, n), 256, 0, stream_of(qt)>>>(
                        part_o.data_ptr<float>(), part_m.data_ptr<float>(), part_l.data_ptr<float>(),
                        out.data_ptr<at::BFloat16>(), heads, kv_heads, topk, t0);
            } else {
                sparse_decode_partial_kernel<8><<<dim3(topk, kv_heads, n), 256, sd_smem(8), stream_of(qt)>>>(
                        qt.data_ptr<at::BFloat16>(), kt.data_ptr<at::BFloat16>(), vt.data_ptr<at::BFloat16>(),
                        st.data_ptr<int64_t>(), pt.data_ptr<int>(), lt.data_ptr<int>(), part_o.data_ptr<float>(),
                        part_m.data_ptr<float>(), part_l.data_ptr<float>(), heads, kv_heads, length, topk,
                        (float) scale, seqlen, t0);
                sparse_decode_combine_kernel<8><<<dim3(kv_heads, n), 256, 0, stream_of(qt)>>>(
                        part_o.data_ptr<float>(), part_m.data_ptr<float>(), part_l.data_ptr<float>(),
                        out.data_ptr<at::BFloat16>(), heads, kv_heads, topk, t0);
            }
        }
        check_launch("smile_sparse_decode_attention");
        return new ST_Tensor_{ out };
    } catch (const std::exception& e) {
        set_err(e.what());
        return nullptr;
    }
}

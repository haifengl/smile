/*
 * Copyright (c) 2010-2026 Haifeng Li. All rights reserved.
 *
 * Fused CUDA kernels for Mistral 5: each replaces a chain of small ATen calls (a decode step of the composed chains
 * launches about nine thousand kernels). Functions return NULL / non-zero on error and set the thread-local error
 * string; the caller falls back to the composed ATen path. All inputs are contiguous CUDA tensors.
 */
#pragma once

#include "smile_torch.h"

#ifdef __cplusplus
extern "C" {
#endif

/**
 * Reads the mixture of the residual streams and normalizes it: m = sum_s streams[s] * factor[s],
 * out = m * rsqrt(mean(m^2) + eps) * weight. streams: bf16 [rows, S * D]; factor: float32 [S]; weight: bf16 [D].
 * Returns bf16 [rows, D].
 */
SMILE_API ST_Tensor smile_mistral_stream_read(ST_Tensor streams, ST_Tensor factor, ST_Tensor weight, double eps);

/**
 * Writes an update into the streams: out[s] = streams[s] * keep[s] + update * gain[s]. streams: bf16 [rows, S * D];
 * update: bf16 or float32 [rows, D]; gain, keep: float32 [S]. Returns bf16 [rows, S * D].
 */
SMILE_API ST_Tensor smile_mistral_stream_write(ST_Tensor streams, ST_Tensor update, ST_Tensor gain, ST_Tensor keep);

/** {@code relu(clamp * tanh(x / clamp))^2} of bf16 or float32 x, in bf16. */
SMILE_API ST_Tensor smile_mistral_activation(ST_Tensor x, double clamp);

/**
 * The input of linear attention: the depthwise convolution over the last positions, SiLU, rounding to bf16 and the
 * L2 normalization of every head of q and k. extended: float32 [batch, K - 1 + steps, Q]; conv: float32 [Q, K];
 * the first normalized values of a row are normalized in groups of head_dim. Returns float32 [batch * steps, Q].
 */
SMILE_API ST_Tensor smile_mistral_gdp_input(ST_Tensor extended, ST_Tensor conv, long long normalized, int head_dim);

/**
 * The gates of linear attention. d: bf16 [rows, H]; a_exp, dt_bias: float32 [H]; beta: bf16 [rows, H * U]. Writes
 * out[0] = float32 [rows, U, H], the logarithm of the decay in the first update and zero in the others, and out[1] =
 * float32 [rows, U, H], the step sizes. Returns 0 on success.
 */
SMILE_API int smile_mistral_gdp_gates(ST_Tensor d, ST_Tensor a_exp, ST_Tensor dt_bias, ST_Tensor beta, double lower,
                                      int updates, ST_Tensor *out);

/**
 * The gated, normalized output of linear attention: v = bf16(bf16(o) * bf16(silu(gate))), normalized over each head
 * and scaled by weight. o: float32 [rows, H, V]; gate: bf16 [rows, H * V]; weight: bf16 [H * V]. Returns bf16
 * [rows, H * V].
 */
SMILE_API ST_Tensor smile_mistral_gdp_output(ST_Tensor o, ST_Tensor gate, ST_Tensor weight, double eps);

/**
 * Fake quantization of the last dimension to fp8 e4m3 with one power-of-two scale per group of values. x: bf16 or
 * float32 [.., n * group]. Writes out[0] = float32 quantized values shaped like x and out[1] = float32 scales
 * [.., n]; with out_scales == 0 writes out[0] only, scaled back, in bf16. Returns 0 on success.
 */
SMILE_API int smile_mistral_fp8(ST_Tensor x, int group, int out_scales, ST_Tensor *out);

#ifdef __cplusplus
}
#endif

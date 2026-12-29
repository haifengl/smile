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
 * smile_torch.h — Stable C API (Hourglass pattern) over libtorch.
 *
 * All libtorch C++ types are hidden behind opaque handles.  Every function
 * that can fail stores a NUL-terminated error message retrievable via
 * smile_last_error() and returns NULL / a sentinel value.
 *
 * Thread-safety: each handle is NOT thread-safe on its own.  Share handles
 * across threads only under external locking, or use separate handle sets
 * per thread.
 *
 * Ownership: every "create" or "clone" function returns a new handle that the
 * caller owns and MUST release by calling the matching "free" function.
 * Functions that return a "view" or "borrow" (names contain "_borrow") do NOT
 * transfer ownership — do NOT free them.
 */

#pragma once

#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

/* =========================================================================
 * ABI helpers
 * ========================================================================= */

#if defined(_WIN32) || defined(__CYGWIN__)
#  ifdef SMILE_TORCH_BUILD
#    define SMILE_API __declspec(dllexport)
#  else
#    define SMILE_API __declspec(dllimport)
#  endif
#else
#  define SMILE_API __attribute__((visibility("default")))
#endif

/* =========================================================================
 * Opaque handle types
 *
 * Each "ST_Xxx" is a pointer to an opaque C++ object.  All are typedef'd
 * to distinct struct pointers so the C compiler catches type mismatches.
 * ========================================================================= */

typedef struct ST_Tensor_        *ST_Tensor;
typedef struct ST_TensorOptions_ *ST_TensorOptions;
typedef struct ST_Scalar_        *ST_Scalar;
typedef struct ST_Device_        *ST_Device;
typedef struct ST_Module_        *ST_Module;
typedef struct ST_ModuleList_    *ST_ModuleList;
typedef struct ST_Linear_        *ST_Linear;
typedef struct ST_Conv1d_        *ST_Conv1d;
typedef struct ST_Conv2d_        *ST_Conv2d;
typedef struct ST_BatchNorm1d_   *ST_BatchNorm1d;
typedef struct ST_BatchNorm2d_   *ST_BatchNorm2d;
typedef struct ST_Dropout_       *ST_Dropout;
typedef struct ST_Embedding_     *ST_Embedding;
typedef struct ST_GroupNorm_     *ST_GroupNorm;
typedef struct ST_LayerNorm_     *ST_LayerNorm;
typedef struct ST_MaxPool2d_     *ST_MaxPool2d;
typedef struct ST_AvgPool2d_     *ST_AvgPool2d;
typedef struct ST_AdaptiveAvgPool2d_ *ST_AdaptiveAvgPool2d;
typedef struct ST_GRU_           *ST_GRU;
typedef struct ST_LSTM_          *ST_LSTM;
typedef struct ST_PackedSequence_ *ST_PackedSequence;
typedef struct ST_Optimizer_     *ST_Optimizer;
typedef struct ST_InputArchive_  *ST_InputArchive;
typedef struct ST_OutputArchive_ *ST_OutputArchive;
typedef struct ST_NoGradGuard_   *ST_NoGradGuard;
typedef struct ST_TensorIndex_   *ST_TensorIndex;
typedef struct ST_TensorIndexVec_ *ST_TensorIndexVec;
typedef struct ST_TensorVec_     *ST_TensorVec;
typedef struct ST_NamedTensors_  *ST_NamedTensors;
typedef struct ST_Slice_         *ST_Slice;

/* =========================================================================
 * Scalar type enum  (mirrors torch::ScalarType)
 * ========================================================================= */

typedef enum {
    ST_DTYPE_BYTE            =   0,   /* uint8  */
    ST_DTYPE_CHAR            =   1,   /* int8   */
    ST_DTYPE_SHORT           =   2,   /* int16  */
    ST_DTYPE_INT             =   3,   /* int32  */
    ST_DTYPE_LONG            =   4,   /* int64  */
    ST_DTYPE_HALF            =   5,   /* float16 */
    ST_DTYPE_FLOAT           =   6,   /* float32 */
    ST_DTYPE_DOUBLE          =   7,   /* float64 */
    ST_DTYPE_COMPLEX_HALF    =   8,   /* complex float16 */
    ST_DTYPE_COMPLEX_FLOAT   =   9,   /* complex float32 */
    ST_DTYPE_COMPLEX_DOUBLE  =  10,   /* complex float64 */
    ST_DTYPE_BOOL            =  11,
    ST_DTYPE_QUINT8          =  12,
    ST_DTYPE_QINT8           =  13,
    ST_DTYPE_QINT32          =  14,
    ST_DTYPE_BFLOAT16        =  15,
    ST_DTYPE_QUInt4x2        =  16,
    ST_DTYPE_QUInt2x4        =  17,
    ST_DTYPE_Bits1x8         =  18,
    ST_DTYPE_Bits2x4         =  19,
    ST_DTYPE_Bits4x2         =  20,
    ST_DTYPE_Bits8           =  21,
    ST_DTYPE_Bits16          =  22,
    ST_DTYPE_Float8_e5m2     =  23,
    ST_DTYPE_Float8_e4m3fn   =  24,
    ST_DTYPE_Float8_e5m2fnuz =  25,
    ST_DTYPE_Float8_e4m3fnuz =  26,
    ST_DTYPE_UInt16          =  27,
    ST_DTYPE_UInt32          =  28,
    ST_DTYPE_UInt64          =  29,
    ST_DTYPE_UNDEFINED       = 255
} ST_DType;

/* =========================================================================
 * Memory layout enum  (mirrors torch::Layout)
 * ========================================================================= */

typedef enum {
    ST_LAYOUT_STRIDED     = 0,
    ST_LAYOUT_SPARSE_COO  = 1,
    ST_LAYOUT_SPARSE_CSR  = 2,
    ST_LAYOUT_MKLDNN      = 3
} ST_Layout;

/* =========================================================================
 * Device type enum  (mirrors torch::DeviceType)
 * ========================================================================= */

typedef enum {
    ST_DEVICE_CPU  = 0,
    ST_DEVICE_CUDA = 1,
    ST_DEVICE_MPS  = 9
} ST_DeviceType;

/* =========================================================================
 * Reduction enum  (mirrors torch::Reduction::Reduction)
 * ========================================================================= */

typedef enum {
    ST_REDUCTION_NONE  = 0,
    ST_REDUCTION_MEAN  = 1,
    ST_REDUCTION_SUM   = 2
} ST_Reduction;

/* =========================================================================
 * Padding-mode enum  (mirrors torch::nn::detail::conv_padding_mode_t)
 * ========================================================================= */

typedef enum {
    ST_PAD_ZEROS     = 0,
    ST_PAD_REFLECT   = 1,
    ST_PAD_REPLICATE = 2,
    ST_PAD_CIRCULAR  = 3
} ST_PaddingMode;

/* =========================================================================
 * Error handling
 * ========================================================================= */

/** Returns a NUL-terminated description of the last error, or "" if none. */
SMILE_API const char *smile_last_error(void);

/* =========================================================================
 * CUDA / Device utilities
 * ========================================================================= */

/** Returns 1 if a CUDA device is available, 0 otherwise. */
SMILE_API int smile_cuda_is_available(void);

/** Returns the number of available CUDA devices (0 if none). */
SMILE_API int smile_cuda_device_count(void);

/** Returns the CUDA-runtime version string into buf (at most buf_len bytes).
 *  Returns 0 on success, -1 on failure. */
SMILE_API int smile_cuda_runtime_version(char *buf, int buf_len);

/** Returns the name of CUDA device at index into buf. */
SMILE_API int smile_cuda_device_name(int device_index, char *buf, int buf_len);

/** Returns the total memory (bytes) of CUDA device at index, or -1 on error. */
SMILE_API int64_t smile_cuda_total_memory(int device_index);

/**
 * Writes the free and total device memory (bytes) for {@code device_index}
 * into {@code free_bytes} and {@code total_bytes}. Returns 0 on success, -1 on error.
 */
SMILE_API int smile_cuda_mem_get_info(int device_index, int64_t *free_bytes, int64_t *total_bytes);

/**
 * Releases unused CUDACachingAllocator blocks (and cuBLAS workspaces that pin
 * those blocks) so nvidia-smi free memory can recover after inference.
 */
SMILE_API void smile_cuda_empty_cache(void);

/**
 * Writes CUDACachingAllocator live/reserved bytes for {@code device_index}.
 * {@code allocated_bytes} is storage held by live tensors; {@code reserved_bytes}
 * is the cudaMalloc footprint (includes free cached blocks). Returns 0 on
 * success, -1 on error.
 */
SMILE_API int smile_cuda_allocator_stats(int device_index,
                                         int64_t *allocated_bytes,
                                         int64_t *reserved_bytes);

/** Returns 1 if BF16 is supported on current CUDA device. */
SMILE_API int smile_cuda_is_bf16_supported(void);

/**
 * Writes the CUDA compute capability of {@code device_index} into
 * {@code major} and {@code minor}. Returns 0 on success, -1 on error.
 */
SMILE_API int smile_cuda_compute_capability(int device_index, int *major, int *minor);

/**
 * Scaled FP8 matrix multiply (LibTorch {@code at::_scaled_mm} / cuBLASLt).
 * {@code a} and {@code b} must be Float8; {@code scale_a}/{@code scale_b} are
 * float scales. Returns a new tensor owned by the caller, or NULL on error.
 * Unavailable builds set an error and return NULL.
 */
SMILE_API ST_Tensor smile_scaled_mm(ST_Tensor a, ST_Tensor b,
                                    ST_Tensor scale_a, ST_Tensor scale_b,
                                    int out_dtype);

/**
 * Block-scaled FP8 matrix multiply via LibTorch {@code at::_scaled_mm_v2}.
 * {@code recipe_a}/{@code recipe_b} are {@code at::blas::ScalingType} ordinals
 * (e.g. BlockWise1x128=4, BlockWise128x128=5). Returns NULL on error.
 */
SMILE_API ST_Tensor smile_scaled_mm_v2(ST_Tensor a, ST_Tensor b,
                                       ST_Tensor scale_a, ST_Tensor scale_b,
                                       int recipe_a, int recipe_b,
                                       int out_dtype);

/**
 * Dynamic BlockWise1x128 activation quantize: {@code input [M,K]} (K multiple of
 * 128) → FP8 {@code [M,K]} and float32 scales {@code [M, K/128]}.
 * {@code *scale_out} is owned by the caller. Returns NULL on error.
 */
SMILE_API ST_Tensor smile_fp8_quant_1x128(ST_Tensor input, ST_Tensor *scale_out);

/** Returns 1 if MPS (Apple Silicon GPU) is available. */
SMILE_API int smile_mps_is_available(void);

/** Frees cached MPS memory. */
SMILE_API void smile_mps_empty_cache(void);

/** Returns the number of CPU threads used by PyTorch. */
SMILE_API int smile_get_num_threads(void);

/** Sets the number of CPU threads used by PyTorch. */
SMILE_API void smile_set_num_threads(int n);

/* ---- Device handle ---- */

/** Creates a Device handle.  device_type is ST_DeviceType; index is -1 for default. */
SMILE_API ST_Device smile_device_create(int device_type, int8_t index);

SMILE_API void smile_device_free(ST_Device d);

/** Returns 1 if device is CPU. */
SMILE_API int smile_device_is_cpu(ST_Device d);

/** Returns 1 if device is CUDA. */
SMILE_API int smile_device_is_cuda(ST_Device d);

/** Returns 1 if device is MPS. */
SMILE_API int smile_device_is_mps(ST_Device d);

/** Returns the device index (-1 for CPU or single-device). */
SMILE_API int8_t smile_device_index(ST_Device d);

/** Copies the device string (e.g. "cpu", "cuda:0") into buf. */
SMILE_API int smile_device_str(ST_Device d, char *buf, int buf_len);

/* =========================================================================
 * TensorOptions
 * ========================================================================= */

SMILE_API ST_TensorOptions smile_tensor_options_create(void);
SMILE_API void              smile_tensor_options_free(ST_TensorOptions opts);

/** Sets the dtype; pass ST_DTYPE_UNDEFINED to clear. */
SMILE_API ST_TensorOptions smile_tensor_options_dtype(ST_TensorOptions opts, ST_DType dtype);

/** Sets the device; pass NULL to clear. */
SMILE_API ST_TensorOptions smile_tensor_options_device(ST_TensorOptions opts, ST_Device device);

/** Sets the memory layout. */
SMILE_API ST_TensorOptions smile_tensor_options_layout(ST_TensorOptions opts, ST_Layout layout);

/** Sets requires_grad; pass -1 to clear. */
SMILE_API ST_TensorOptions smile_tensor_options_requires_grad(ST_TensorOptions opts, int requires_grad);

/* =========================================================================
 * Scalar
 * ========================================================================= */

SMILE_API ST_Scalar smile_scalar_from_int(int64_t value);
SMILE_API ST_Scalar smile_scalar_from_float(double value);
SMILE_API void      smile_scalar_free(ST_Scalar s);

/* =========================================================================
 * Tensor — Construction
 * ========================================================================= */

SMILE_API void smile_tensor_free(ST_Tensor t);

/** Returns a deep copy of the tensor. */
SMILE_API ST_Tensor smile_tensor_clone(ST_Tensor t);

/* Factory functions — opts may be NULL for defaults */
SMILE_API ST_Tensor smile_tensor_eye(const int64_t *shape, int ndim, ST_TensorOptions opts);
SMILE_API ST_Tensor smile_tensor_full(const int64_t *shape, int ndim, ST_Scalar value, ST_TensorOptions opts);
SMILE_API ST_Tensor smile_tensor_empty(const int64_t *shape, int ndim, ST_TensorOptions opts);
SMILE_API ST_Tensor smile_tensor_zeros(const int64_t *shape, int ndim, ST_TensorOptions opts);
SMILE_API ST_Tensor smile_tensor_ones(const int64_t *shape, int ndim, ST_TensorOptions opts);
SMILE_API ST_Tensor smile_tensor_rand(const int64_t *shape, int ndim, ST_TensorOptions opts);
SMILE_API ST_Tensor smile_tensor_randn(const int64_t *shape, int ndim, ST_TensorOptions opts);

/** arange(start, end, step) with optional dtype */
SMILE_API ST_Tensor smile_tensor_arange(double start, double end, double step, ST_TensorOptions opts);

/* From raw host data (data is copied into the tensor).
 * dtype must match the element type of data. */
SMILE_API ST_Tensor smile_tensor_from_bool  (const uint8_t  *data, const int64_t *shape, int ndim);
SMILE_API ST_Tensor smile_tensor_from_byte  (const int8_t   *data, const int64_t *shape, int ndim);
SMILE_API ST_Tensor smile_tensor_from_short (const int16_t  *data, const int64_t *shape, int ndim);
SMILE_API ST_Tensor smile_tensor_from_int   (const int32_t  *data, const int64_t *shape, int ndim);
SMILE_API ST_Tensor smile_tensor_from_long  (const int64_t  *data, const int64_t *shape, int ndim);
SMILE_API ST_Tensor smile_tensor_from_float (const float    *data, const int64_t *shape, int ndim);
SMILE_API ST_Tensor smile_tensor_from_double(const double   *data, const int64_t *shape, int ndim);

/* =========================================================================
 * Tensor — Metadata
 * ========================================================================= */

SMILE_API int     smile_tensor_is_null(ST_Tensor t);
SMILE_API int     smile_tensor_is_view(ST_Tensor t);
SMILE_API int     smile_tensor_dim(ST_Tensor t);
SMILE_API int64_t smile_tensor_size(ST_Tensor t, int64_t dim);

/** Copies the shape into shape[0..ndim-1].  Returns the number of dims. */
SMILE_API int smile_tensor_shape(ST_Tensor t, int64_t *shape, int max_dims);

SMILE_API ST_DType smile_tensor_dtype(ST_Tensor t);
SMILE_API int      smile_tensor_requires_grad(ST_Tensor t);
SMILE_API void     smile_tensor_set_requires_grad(ST_Tensor t, int requires_grad);
SMILE_API int      smile_tensor_is_training(ST_Tensor t);

/** Returns the compute device of the tensor as a new ST_Device (caller frees). */
SMILE_API ST_Device smile_tensor_device(ST_Tensor t);

/* =========================================================================
 * Tensor — Data Pointers
 * ========================================================================= */

SMILE_API uint8_t  *smile_tensor_data_ptr_bool  (ST_Tensor t);
SMILE_API int8_t   *smile_tensor_data_ptr_byte  (ST_Tensor t);
SMILE_API int16_t  *smile_tensor_data_ptr_short (ST_Tensor t);
SMILE_API int32_t  *smile_tensor_data_ptr_int   (ST_Tensor t);
SMILE_API int64_t  *smile_tensor_data_ptr_long  (ST_Tensor t);
SMILE_API float    *smile_tensor_data_ptr_float (ST_Tensor t);
SMILE_API double   *smile_tensor_data_ptr_double(ST_Tensor t);

/** Storage size in bytes ({@code tensor.nbytes()}). */
SMILE_API int64_t smile_tensor_nbytes(ST_Tensor t);
/**
 * Untyped pointer to the contiguous storage of {@code t}.
 * Suitable for bulk memcpy of little-endian safetensors payloads
 * (including Half / BFloat16) without going through a Java array.
 */
SMILE_API void *smile_tensor_data_ptr(ST_Tensor t);

/* =========================================================================
 * Tensor — Item (scalar extraction)
 * ========================================================================= */

SMILE_API uint8_t  smile_tensor_item_bool  (ST_Tensor t);
SMILE_API int8_t   smile_tensor_item_byte  (ST_Tensor t);
SMILE_API int16_t  smile_tensor_item_short (ST_Tensor t);
SMILE_API int32_t  smile_tensor_item_int   (ST_Tensor t);
SMILE_API int64_t  smile_tensor_item_long  (ST_Tensor t);
SMILE_API float    smile_tensor_item_float (ST_Tensor t);
SMILE_API double   smile_tensor_item_double(ST_Tensor t);

/* =========================================================================
 * Tensor — Type / Device casting
 * ========================================================================= */

SMILE_API ST_Tensor smile_tensor_to_dtype (ST_Tensor t, ST_DType dtype);
SMILE_API ST_Tensor smile_tensor_to_device(ST_Tensor t, ST_Device device, ST_DType dtype);

/* =========================================================================
 * Tensor — Shape manipulation
 * ========================================================================= */

SMILE_API ST_Tensor smile_tensor_reshape   (ST_Tensor t, const int64_t *shape, int ndim);
SMILE_API ST_Tensor smile_tensor_view      (ST_Tensor t, const int64_t *shape, int ndim);
SMILE_API ST_Tensor smile_tensor_flatten   (ST_Tensor t, int64_t start_dim, int64_t end_dim);
SMILE_API ST_Tensor smile_tensor_expand    (ST_Tensor t, const int64_t *size, int ndim);
SMILE_API ST_Tensor smile_tensor_unsqueeze (ST_Tensor t, int64_t dim);
SMILE_API ST_Tensor smile_tensor_permute   (ST_Tensor t, const int64_t *dims, int ndim);
SMILE_API ST_Tensor smile_tensor_transpose (ST_Tensor t, int64_t dim0, int64_t dim1);
SMILE_API ST_Tensor smile_tensor_contiguous(ST_Tensor t);
SMILE_API ST_Tensor smile_tensor_triu      (ST_Tensor t, int64_t diagonal);
SMILE_API void      smile_tensor_triu_     (ST_Tensor t, int64_t diagonal);
SMILE_API ST_Tensor smile_tensor_narrow    (ST_Tensor t, int64_t dim, int64_t start, int64_t length);
SMILE_API ST_Tensor smile_tensor_squeeze   (ST_Tensor t);
SMILE_API ST_Tensor smile_tensor_squeeze_dim(ST_Tensor t, int64_t dim);
SMILE_API ST_Tensor smile_tensor_tril      (ST_Tensor t, int64_t diagonal);
SMILE_API ST_Tensor smile_tensor_flip      (ST_Tensor t, const int64_t *dims, int ndim);

/* =========================================================================
 * Tensor — Autograd
 * ========================================================================= */

SMILE_API void      smile_tensor_backward(ST_Tensor t);
SMILE_API ST_Tensor smile_tensor_detach  (ST_Tensor t);
/** Returns the accumulated gradient tensor (caller owns), or NULL if undefined. */
SMILE_API ST_Tensor smile_tensor_grad    (ST_Tensor t);

/* =========================================================================
 * Tensor — Reductions
 * ========================================================================= */

SMILE_API ST_Tensor smile_tensor_sum (ST_Tensor t);
SMILE_API ST_Tensor smile_tensor_mean(ST_Tensor t);
SMILE_API ST_Tensor smile_tensor_min (ST_Tensor t);
SMILE_API ST_Tensor smile_tensor_max (ST_Tensor t);
SMILE_API ST_Tensor smile_tensor_all (ST_Tensor t);

/** sum over dims[0..ndim-1], keepdim, optional dtype (ST_DTYPE_UNDEFINED = no cast). */
SMILE_API ST_Tensor smile_tensor_sum_dims (ST_Tensor t, const int64_t *dims, int ndim, int keepdim, ST_DType dtype);
SMILE_API ST_Tensor smile_tensor_mean_dims(ST_Tensor t, const int64_t *dims, int ndim, int keepdim, ST_DType dtype);

/** argmax; dim < 0 means over entire tensor. */
SMILE_API ST_Tensor smile_tensor_argmax(ST_Tensor t, int64_t dim, int keepdim, int has_dim);

/** topk; returns (values, indices) into *values_out and *indices_out. */
SMILE_API int smile_tensor_topk(ST_Tensor t, int64_t k,
                                int64_t dim, int largest, int sorted,
                                ST_Tensor *values_out, ST_Tensor *indices_out);

/* =========================================================================
 * Tensor — Arithmetic (out-of-place)
 * ========================================================================= */

SMILE_API ST_Tensor smile_tensor_neg     (ST_Tensor t);
SMILE_API ST_Tensor smile_tensor_add_s   (ST_Tensor t, ST_Scalar s);
SMILE_API ST_Tensor smile_tensor_add_t   (ST_Tensor a, ST_Tensor b);
SMILE_API ST_Tensor smile_tensor_add_t_s (ST_Tensor a, ST_Tensor b, ST_Scalar alpha);
SMILE_API ST_Tensor smile_tensor_sub_s   (ST_Tensor t, ST_Scalar s);
SMILE_API ST_Tensor smile_tensor_sub_t   (ST_Tensor a, ST_Tensor b);
SMILE_API ST_Tensor smile_tensor_sub_t_s (ST_Tensor a, ST_Tensor b, ST_Scalar alpha);
SMILE_API ST_Tensor smile_tensor_mul_s   (ST_Tensor t, ST_Scalar s);
SMILE_API ST_Tensor smile_tensor_mul_t   (ST_Tensor a, ST_Tensor b);
SMILE_API ST_Tensor smile_tensor_div_s   (ST_Tensor t, ST_Scalar s);
SMILE_API ST_Tensor smile_tensor_div_t   (ST_Tensor a, ST_Tensor b);
SMILE_API ST_Tensor smile_tensor_pow_s   (ST_Tensor t, ST_Scalar exponent);

/* =========================================================================
 * Tensor — Arithmetic (in-place)
 * ========================================================================= */

SMILE_API void smile_tensor_neg_      (ST_Tensor t);
SMILE_API void smile_tensor_add_s_    (ST_Tensor t, ST_Scalar s);
SMILE_API void smile_tensor_add_t_    (ST_Tensor a, ST_Tensor b);
SMILE_API void smile_tensor_add_t_s_  (ST_Tensor a, ST_Tensor b, ST_Scalar alpha);
SMILE_API void smile_tensor_sub_s_    (ST_Tensor t, ST_Scalar s);
SMILE_API void smile_tensor_sub_t_    (ST_Tensor a, ST_Tensor b);
SMILE_API void smile_tensor_sub_t_s_  (ST_Tensor a, ST_Tensor b, ST_Scalar alpha);
SMILE_API void smile_tensor_mul_s_    (ST_Tensor t, ST_Scalar s);
SMILE_API void smile_tensor_mul_t_    (ST_Tensor a, ST_Tensor b);
SMILE_API void smile_tensor_div_s_    (ST_Tensor t, ST_Scalar s);
SMILE_API void smile_tensor_div_t_    (ST_Tensor a, ST_Tensor b);
SMILE_API void smile_tensor_pow_s_    (ST_Tensor t, ST_Scalar exponent);
SMILE_API void smile_tensor_fill_     (ST_Tensor t, ST_Scalar value);
SMILE_API void smile_tensor_bernoulli_(ST_Tensor t, double p);

/** Copies {@code src} into {@code dst} in-place (shapes must be broadcast-compatible). */
SMILE_API void smile_tensor_copy_(ST_Tensor dst, ST_Tensor src);

/* =========================================================================
 * Tensor — Element-wise math
 * ========================================================================= */

SMILE_API ST_Tensor smile_tensor_abs  (ST_Tensor t);
SMILE_API ST_Tensor smile_tensor_log  (ST_Tensor t);
SMILE_API ST_Tensor smile_tensor_exp  (ST_Tensor t);
SMILE_API ST_Tensor smile_tensor_rsqrt(ST_Tensor t);
SMILE_API ST_Tensor smile_tensor_cos  (ST_Tensor t);
SMILE_API ST_Tensor smile_tensor_sin  (ST_Tensor t);
SMILE_API ST_Tensor smile_tensor_acos (ST_Tensor t);
SMILE_API ST_Tensor smile_tensor_asin (ST_Tensor t);

/** clamp; pass NaN for has_min / has_max to omit a bound. */
SMILE_API ST_Tensor smile_tensor_clamp   (ST_Tensor t, int has_min, ST_Scalar min,
                                                        int has_max, ST_Scalar max);
SMILE_API void      smile_tensor_clamp_  (ST_Tensor t, int has_min, ST_Scalar min,
                                                        int has_max, ST_Scalar max);

/* in-place math */
SMILE_API void smile_tensor_abs_  (ST_Tensor t);
SMILE_API void smile_tensor_log_  (ST_Tensor t);
SMILE_API void smile_tensor_exp_  (ST_Tensor t);
SMILE_API void smile_tensor_rsqrt_(ST_Tensor t);
SMILE_API void smile_tensor_cos_  (ST_Tensor t);
SMILE_API void smile_tensor_sin_  (ST_Tensor t);
SMILE_API void smile_tensor_acos_ (ST_Tensor t);
SMILE_API void smile_tensor_asin_ (ST_Tensor t);
SMILE_API void smile_tensor_mul_scalar_(ST_Tensor t, double s);

/* =========================================================================
 * Tensor — Comparison
 * ========================================================================= */

SMILE_API ST_Tensor smile_tensor_eq_s (ST_Tensor t, ST_Scalar s);
SMILE_API ST_Tensor smile_tensor_eq_t (ST_Tensor a, ST_Tensor b);
SMILE_API ST_Tensor smile_tensor_ne_s (ST_Tensor t, ST_Scalar s);
SMILE_API ST_Tensor smile_tensor_ne_t (ST_Tensor a, ST_Tensor b);
SMILE_API ST_Tensor smile_tensor_lt_s (ST_Tensor t, ST_Scalar s);
SMILE_API ST_Tensor smile_tensor_lt_t (ST_Tensor a, ST_Tensor b);
SMILE_API ST_Tensor smile_tensor_le_s (ST_Tensor t, ST_Scalar s);
SMILE_API ST_Tensor smile_tensor_le_t (ST_Tensor a, ST_Tensor b);
SMILE_API ST_Tensor smile_tensor_gt_s (ST_Tensor t, ST_Scalar s);
SMILE_API ST_Tensor smile_tensor_gt_t (ST_Tensor a, ST_Tensor b);
SMILE_API ST_Tensor smile_tensor_ge_s (ST_Tensor t, ST_Scalar s);
SMILE_API ST_Tensor smile_tensor_ge_t (ST_Tensor a, ST_Tensor b);

/* =========================================================================
 * Tensor — Logical
 * ========================================================================= */

SMILE_API ST_Tensor smile_tensor_logical_not  (ST_Tensor t);
SMILE_API ST_Tensor smile_tensor_logical_and  (ST_Tensor a, ST_Tensor b);
SMILE_API ST_Tensor smile_tensor_logical_or   (ST_Tensor a, ST_Tensor b);
SMILE_API void      smile_tensor_logical_not_ (ST_Tensor t);
SMILE_API void      smile_tensor_logical_and_ (ST_Tensor a, ST_Tensor b);
SMILE_API void      smile_tensor_logical_or_  (ST_Tensor a, ST_Tensor b);

/* =========================================================================
 * Tensor — Linear algebra
 * ========================================================================= */

SMILE_API ST_Tensor smile_tensor_matmul(ST_Tensor a, ST_Tensor b);
SMILE_API ST_Tensor smile_tensor_outer (ST_Tensor a, ST_Tensor b);

/* scatter_reduce; reduce is one of "sum", "prod", "mean", "amax", "amin". */
SMILE_API ST_Tensor smile_tensor_scatter_reduce (ST_Tensor t, int64_t dim, ST_Tensor index,
                                                  ST_Tensor src, const char *reduce);
SMILE_API void      smile_tensor_scatter_reduce_(ST_Tensor t, int64_t dim, ST_Tensor index,
                                                  ST_Tensor src, const char *reduce);

/* =========================================================================
 * Tensor — New-tensor creators from existing tensor
 * ========================================================================= */

SMILE_API ST_Tensor smile_tensor_new_zeros(ST_Tensor t, const int64_t *shape, int ndim);
SMILE_API ST_Tensor smile_tensor_new_ones (ST_Tensor t, const int64_t *shape, int ndim);

/* =========================================================================
 * Tensor — Indexing helpers
 * ========================================================================= */

/** Creates a TensorIndex from an integer. */
SMILE_API ST_TensorIndex smile_tensor_index_from_int (int64_t value);
/** Creates a boolean-mask TensorIndex. */
SMILE_API ST_TensorIndex smile_tensor_index_from_bool(int value);
/** Creates a TensorIndex wrapping a tensor. */
SMILE_API ST_TensorIndex smile_tensor_index_from_tensor(ST_Tensor t);
/** Creates an Ellipsis TensorIndex. */
SMILE_API ST_TensorIndex smile_tensor_index_ellipsis(void);
/** Creates a Slice TensorIndex.  Pass INT64_MIN for "not set". */
SMILE_API ST_TensorIndex smile_tensor_index_slice(int64_t start, int64_t stop, int64_t step);
/** Creates a None (newaxis) TensorIndex that inserts a singleton dimension. */
SMILE_API ST_TensorIndex smile_tensor_index_none(void);
SMILE_API void smile_tensor_index_free(ST_TensorIndex idx);

/** Creates an empty TensorIndexVector. */
SMILE_API ST_TensorIndexVec smile_tensor_index_vec_create(void);
SMILE_API void               smile_tensor_index_vec_push(ST_TensorIndexVec v, ST_TensorIndex idx);
SMILE_API void               smile_tensor_index_vec_free(ST_TensorIndexVec v);

/** Advanced indexing: t[indices]. */
SMILE_API ST_Tensor smile_tensor_index(ST_Tensor t, ST_TensorIndexVec indices);

/** In-place scatter: t[indices] = src. */
SMILE_API void smile_tensor_index_put_(ST_Tensor t, ST_TensorIndexVec indices, ST_Tensor src);
SMILE_API void smile_tensor_index_put_scalar_(ST_Tensor t, ST_TensorIndexVec indices, ST_Scalar s);

/** Creates a TensorVector. */
SMILE_API ST_TensorVec smile_tensor_vec_create(void);
SMILE_API void          smile_tensor_vec_push(ST_TensorVec v, ST_Tensor t);
SMILE_API void          smile_tensor_vec_free(ST_TensorVec v);

/* =========================================================================
 * Tensor — Global torch functions
 * ========================================================================= */

SMILE_API ST_Tensor smile_torch_view_as_complex(ST_Tensor t);
SMILE_API ST_Tensor smile_torch_view_as_real   (ST_Tensor t);
SMILE_API ST_Tensor smile_torch_polar          (ST_Tensor abs, ST_Tensor angle);
SMILE_API ST_Tensor smile_torch_hstack         (ST_TensorVec tensors);
SMILE_API ST_Tensor smile_torch_vstack         (ST_TensorVec tensors);
SMILE_API ST_Tensor smile_torch_cat            (ST_TensorVec tensors, int64_t dim);
SMILE_API ST_Tensor smile_torch_stack          (ST_TensorVec tensors, int64_t dim);
SMILE_API ST_Tensor smile_torch_cumsum         (ST_Tensor t, int64_t dim);
/** Numerically stable cumulative log-sum-exp along dim (autograd-safe). */
SMILE_API ST_Tensor smile_torch_logcumsumexp   (ST_Tensor t, int64_t dim);
/** Constant n-D padding (PyTorch pad tuple order: last-dim left/right first). */
SMILE_API ST_Tensor smile_torch_constant_pad_nd(ST_Tensor t,
                                                const int64_t *pad,
                                                int pad_len,
                                                double value);
/**
 * Solves A X = B (left=1) or X A = B (left=0) for triangular A.
 * Delegates to at::linalg_solve_triangular (cuBLAS/LAPACK trsm, autograd-safe).
 */
SMILE_API ST_Tensor smile_torch_solve_triangular(ST_Tensor A,
                                                 ST_Tensor B,
                                                 int upper,
                                                 int left,
                                                 int unitriangular);
SMILE_API ST_Tensor smile_torch_multinomial    (ST_Tensor t, int64_t num_samples);
SMILE_API ST_Tensor smile_torch_gather         (ST_Tensor t, int64_t dim, ST_Tensor index);
SMILE_API ST_Tensor smile_torch_isin           (ST_Tensor elements, ST_Tensor test_elements);
SMILE_API ST_Tensor smile_torch_dropout        (ST_Tensor t, double p, int training);
SMILE_API void      smile_torch_print          (ST_Tensor t);

/** sort; returns (sorted_values, indices). Caller owns both. */
SMILE_API int smile_torch_sort(ST_Tensor t, int64_t dim, int descending,
                               ST_Tensor *sorted_out, ST_Tensor *indices_out);

/** where(condition, input, other) — both Tensor variants. */
SMILE_API ST_Tensor smile_torch_where_tt(ST_Tensor cond, ST_Tensor input, ST_Tensor other);
SMILE_API ST_Tensor smile_torch_where_ts(ST_Tensor cond, ST_Tensor input, ST_Scalar other);

/* =========================================================================
 * Attention — scaled_dot_product_attention
 * ========================================================================= */

/**
 * Computes scaled dot-product attention: softmax(Q @ K^T / scale) @ V.
 *
 * @param query   query tensor  [B, nhead, L, E]
 * @param key     key tensor    [B, nhead, S, E]
 * @param value   value tensor  [B, nhead, S, Ev]
 * @param attn_mask optional attention mask [L, S] or [B, nhead, L, S]; pass NULL for none
 * @param dropout_p dropout probability (0.0 = no dropout)
 * @param is_causal if 1, applies causal masking; attn_mask is ignored if this is set
 * @param has_scale 1 if scale is provided, 0 to use default (1/sqrt(E))
 * @param scale     scaling factor; only used if has_scale is 1
 * @return attention output tensor [B, nhead, L, Ev]
 */
SMILE_API ST_Tensor smile_torch_scaled_dot_product_attention(
    ST_Tensor query,
    ST_Tensor key,
    ST_Tensor value,
    ST_Tensor attn_mask,
    double dropout_p,
    int is_causal,
    int has_scale,
    double scale);

/**
 * Scaled dot-product attention with optional Grouped-Query Attention (enable_gqa).
 * Preserves binary compatibility with existing smile_torch_scaled_dot_product_attention.
 */
SMILE_API ST_Tensor smile_torch_scaled_dot_product_attention_gqa(
    ST_Tensor query,
    ST_Tensor key,
    ST_Tensor value,
    ST_Tensor attn_mask,
    double dropout_p,
    int is_causal,
    int has_scale,
    double scale,
    int enable_gqa);

/* =========================================================================
 * Activation functions (global)
 * ========================================================================= */

SMILE_API ST_Tensor smile_torch_relu        (ST_Tensor x);
SMILE_API void      smile_torch_relu_       (ST_Tensor x);
SMILE_API ST_Tensor smile_torch_gelu        (ST_Tensor x);
SMILE_API void      smile_torch_gelu_       (ST_Tensor x);
SMILE_API ST_Tensor smile_torch_glu         (ST_Tensor x);
SMILE_API ST_Tensor smile_torch_silu        (ST_Tensor x);
SMILE_API void      smile_torch_silu_       (ST_Tensor x);
SMILE_API ST_Tensor smile_torch_softplus    (ST_Tensor x);
SMILE_API ST_Tensor smile_torch_sigmoid     (ST_Tensor x);
SMILE_API void      smile_torch_sigmoid_    (ST_Tensor x);
SMILE_API ST_Tensor smile_torch_tanh        (ST_Tensor x);
SMILE_API void      smile_torch_tanh_       (ST_Tensor x);
SMILE_API ST_Tensor smile_torch_leaky_relu  (ST_Tensor x, double negative_slope);
SMILE_API void      smile_torch_leaky_relu_ (ST_Tensor x, double negative_slope);
SMILE_API ST_Tensor smile_torch_elu         (ST_Tensor x, double alpha);
SMILE_API void      smile_torch_elu_        (ST_Tensor x, double alpha, double scale,
                                              double input_scale);
SMILE_API ST_Tensor smile_torch_softmax     (ST_Tensor x, int64_t dim);
SMILE_API ST_Tensor smile_torch_log_softmax (ST_Tensor x, int64_t dim);
SMILE_API ST_Tensor smile_torch_log_sigmoid (ST_Tensor x);
SMILE_API ST_Tensor smile_torch_mish        (ST_Tensor x);
SMILE_API void      smile_torch_mish_       (ST_Tensor x);
SMILE_API ST_Tensor smile_torch_hardswish   (ST_Tensor x);
SMILE_API void      smile_torch_hardswish_  (ST_Tensor x);
SMILE_API ST_Tensor smile_torch_hardshrink  (ST_Tensor x, double lambda);
SMILE_API ST_Tensor smile_torch_softshrink  (ST_Tensor x, double lambda);
SMILE_API ST_Tensor smile_torch_tanhshrink  (ST_Tensor x);

/* =========================================================================
 * Loss functions (global)
 * ========================================================================= */

SMILE_API ST_Tensor smile_torch_l1_loss        (ST_Tensor input, ST_Tensor target);
SMILE_API ST_Tensor smile_torch_mse_loss       (ST_Tensor input, ST_Tensor target);
SMILE_API ST_Tensor smile_torch_nll_loss       (ST_Tensor input, ST_Tensor target);
SMILE_API ST_Tensor smile_torch_cross_entropy  (ST_Tensor input, ST_Tensor target,
                                                 int64_t ignore_index, ST_Reduction reduction);
SMILE_API ST_Tensor smile_torch_hinge_embedding_loss       (ST_Tensor input, ST_Tensor target);
SMILE_API ST_Tensor smile_torch_binary_cross_entropy       (ST_Tensor input, ST_Tensor target);
SMILE_API ST_Tensor smile_torch_binary_cross_entropy_logits(ST_Tensor input, ST_Tensor target);
SMILE_API ST_Tensor smile_torch_smooth_l1_loss (ST_Tensor input, ST_Tensor target);
SMILE_API ST_Tensor smile_torch_huber_loss     (ST_Tensor input, ST_Tensor target, double delta);
SMILE_API ST_Tensor smile_torch_kl_div         (ST_Tensor input, ST_Tensor target);
SMILE_API ST_Tensor smile_torch_margin_ranking_loss(ST_Tensor input1, ST_Tensor input2,
                                                     ST_Tensor target);
SMILE_API ST_Tensor smile_torch_triplet_margin_loss(ST_Tensor anchor,
                                                     ST_Tensor positive, ST_Tensor negative);

/* =========================================================================
 * NoGradGuard (disables autograd in a scope)
 * ========================================================================= */

SMILE_API ST_NoGradGuard smile_no_grad_guard_create(void);
SMILE_API void            smile_no_grad_guard_free  (ST_NoGradGuard g);

/* =========================================================================
 * Module (base class)
 * ========================================================================= */

/** Creates a generic (custom) Module with an optional name (may be NULL). */
SMILE_API ST_Module smile_module_create(const char *name);
SMILE_API void      smile_module_free  (ST_Module m);

SMILE_API const char *smile_module_name(ST_Module m);

/** Registers a child module under name (non-owning view of child is returned). */
SMILE_API void smile_module_register_module   (ST_Module m, const char *name, ST_Module child);
/** Removes a previously registered child; drops the parent's shared_ptr (frees GPU if last ref). */
SMILE_API void smile_module_unregister_module (ST_Module m, const char *name);
SMILE_API void smile_module_register_parameter(ST_Module m, const char *name, ST_Tensor t);
SMILE_API void smile_module_register_buffer   (ST_Module m, const char *name, ST_Tensor t);

/** Returns a TensorVec of all learnable parameters (caller owns the vector). */
SMILE_API ST_TensorVec smile_module_parameters(ST_Module m);

/**
 * Looks up a single learnable parameter of {@code m} by name
 * (e.g. "weight_ih_l0" or "gru.weight_ih_l0").
 * Returns an alias tensor sharing underlying storage (caller owns the
 * ST_Tensor handle and must free it), or NULL if no parameter matches.
 */
SMILE_API ST_Tensor smile_module_parameter(ST_Module m, const char *name);

/** Named tensors of a module in registration order, recursively: parameters, then (if include_buffers) buffers. */
SMILE_API ST_NamedTensors smile_module_named_tensors(ST_Module m, int include_buffers);
SMILE_API int64_t         smile_named_tensors_size(ST_NamedTensors v);
/** The name at index i; valid until smile_named_tensors_free. */
SMILE_API const char     *smile_named_tensors_name(ST_NamedTensors v, int64_t i);
/** A new handle (sharing storage) of the tensor at index i; the caller frees it. */
SMILE_API ST_Tensor       smile_named_tensors_tensor(ST_NamedTensors v, int64_t i);
SMILE_API void            smile_named_tensors_free(ST_NamedTensors v);
/** The parameters of m, optionally with those of its submodules; release with smile_named_tensors_free. */
SMILE_API ST_NamedTensors smile_module_named_parameters(ST_Module m, int recurse);
/** The buffers of m, optionally with those of its submodules; release with smile_named_tensors_free. */
SMILE_API ST_NamedTensors smile_module_named_buffers(ST_Module m, int recurse);
/** Drops (set_to_none != 0) or zeros the gradient of a leaf tensor. */
SMILE_API void smile_tensor_zero_grad(ST_Tensor t, int set_to_none);

/**
 * Copies tensors into the module's parameters AND buffers by name (dtype and device are converted by copy_).
 * With strict, a missing or unexpected key is an error; the message lists the offending keys. Returns 0, or -1 on error.
 */
SMILE_API int smile_module_load_weights(ST_Module m, const char **names, ST_Tensor *tensors, int64_t n, int strict);

SMILE_API void smile_module_train(ST_Module m, int mode);
SMILE_API void smile_module_eval (ST_Module m);

/**
 * Sets {@code requires_grad} on every parameter of {@code m} (recursive).
 * Use {@code 0} for inference to avoid autograd graphs / SavedVariable leaks.
 */
SMILE_API void smile_module_set_requires_grad(ST_Module m, int requires_grad);
SMILE_API int  smile_module_is_training(ST_Module m);

SMILE_API void smile_module_to_device(ST_Module m, ST_Device device, int non_blocking);
SMILE_API void smile_module_to_dtype (ST_Module m, ST_Device device, ST_DType dtype,
                                      int non_blocking);

SMILE_API void smile_module_save(ST_Module m, ST_OutputArchive archive);
SMILE_API void smile_module_load(ST_Module m, ST_InputArchive  archive);

/**
 * Loads a flat state dict into m by matching named_parameters() keys.
 *
 * @param names   array of fully-qualified parameter names
 *                (e.g. "layers.0.attention.wq.weight")
 * @param tensors array of tensors parallel to names
 * @param n       number of entries
 * @param strict  when non-zero, every module parameter must be present in the
 *                state dict and every state-dict key must match a module parameter
 * @return 0 on success, -1 on failure (see smile_last_error)
 */
SMILE_API int smile_module_load_state_dict(ST_Module m,
                                           const char **names,
                                           ST_Tensor *tensors,
                                           int64_t n,
                                           int strict);

/* =========================================================================
 * ModuleList
 * ========================================================================= */

SMILE_API ST_ModuleList smile_module_list_create(void);
SMILE_API void          smile_module_list_free  (ST_ModuleList ml);
SMILE_API void          smile_module_list_push_back(ST_ModuleList ml, ST_Module m);
SMILE_API int64_t       smile_module_list_size  (ST_ModuleList ml);
SMILE_API ST_Module     smile_module_list_get   (ST_ModuleList ml, int64_t index);
/** Returns a borrowed ST_Module view of the list (for registration). */
SMILE_API ST_Module     smile_module_list_as_module(ST_ModuleList ml);

/* =========================================================================
 * Archive (checkpointing)
 * ========================================================================= */

SMILE_API ST_InputArchive  smile_input_archive_create (void);
SMILE_API void              smile_input_archive_free   (ST_InputArchive a);
SMILE_API int               smile_input_archive_load_from(ST_InputArchive a,
                                                           const char *path,
                                                           ST_Device device);  /* device may be NULL */

SMILE_API ST_OutputArchive smile_output_archive_create(void);
SMILE_API void              smile_output_archive_free  (ST_OutputArchive a);
SMILE_API int               smile_output_archive_save_to(ST_OutputArchive a, const char *path);

/* =========================================================================
 * Layer modules
 * ========================================================================= */

/* ---- Linear ---- */

SMILE_API ST_Linear smile_linear_create(int64_t in_features, int64_t out_features, int bias);
/**
 * Like {@code smile_linear_create} but skips Kaiming init (empty weights only).
 * {@code device_type}/{@code device_index} select where empty storage is allocated
 * ({@code ST_DEVICE_CPU}/{@code ST_DEVICE_CUDA}/…).
 */
SMILE_API ST_Linear smile_linear_create_uninitialized(int64_t in_features, int64_t out_features,
                                                      int bias, int device_type, int8_t device_index);
SMILE_API void      smile_linear_free  (ST_Linear l);
SMILE_API ST_Tensor smile_linear_forward(ST_Linear l, ST_Tensor input);
/** The layer's weight tensor [out, in] (an alias: shares storage with the module's parameter). */
SMILE_API ST_Tensor smile_linear_weight(ST_Linear l);
/** Returns a borrowed (non-owning) ST_Module view. */
SMILE_API ST_Module smile_linear_as_module(ST_Linear l);

/* ---- Conv1d ---- */

SMILE_API ST_Conv1d smile_conv1d_create(int64_t in_channels,
                                        int64_t out_channels,
                                        int64_t kernel_size,
                                        int64_t stride,
                                        int64_t padding,
                                        int64_t dilation,
                                        int64_t groups,
                                        int bias,
                                        ST_PaddingMode pad_mode);
SMILE_API void      smile_conv1d_free   (ST_Conv1d c);
SMILE_API ST_Tensor smile_conv1d_forward(ST_Conv1d c, ST_Tensor input);
SMILE_API ST_Module smile_conv1d_as_module(ST_Conv1d c);

/* ---- Conv2d ---- */

/**
 * @param kernel  two-element array [kH, kW]
 * @param stride  two-element array [sH, sW]  (NULL → {1,1})
 * @param padding two-element array [pH, pW]  (NULL → {0,0})
 * @param dilation two-element array [dH, dW] (NULL → {1,1})
 * @param groups   number of blocked connections
 * @param bias     1 to include bias, 0 to omit
 * @param pad_mode ST_PaddingMode value
 */
SMILE_API ST_Conv2d smile_conv2d_create(int64_t in_channels, int64_t out_channels,
                                        const int64_t *kernel,
                                        const int64_t *stride,
                                        const int64_t *padding,
                                        const int64_t *dilation,
                                        int64_t groups, int bias,
                                        ST_PaddingMode pad_mode);
SMILE_API void      smile_conv2d_free   (ST_Conv2d c);
SMILE_API ST_Tensor smile_conv2d_forward(ST_Conv2d c, ST_Tensor input);
SMILE_API ST_Module smile_conv2d_as_module(ST_Conv2d c);

/* ---- BatchNorm1d ---- */

SMILE_API ST_BatchNorm1d smile_batchnorm1d_create(int64_t num_features,
                                                   double eps, double momentum,
                                                   int affine);
SMILE_API void            smile_batchnorm1d_free   (ST_BatchNorm1d b);
SMILE_API ST_Tensor       smile_batchnorm1d_forward(ST_BatchNorm1d b, ST_Tensor input);
SMILE_API ST_Module       smile_batchnorm1d_as_module(ST_BatchNorm1d b);

/* ---- BatchNorm2d ---- */

SMILE_API ST_BatchNorm2d smile_batchnorm2d_create(int64_t num_features,
                                                   double eps, double momentum,
                                                   int affine);
SMILE_API void            smile_batchnorm2d_free   (ST_BatchNorm2d b);
SMILE_API ST_Tensor       smile_batchnorm2d_forward(ST_BatchNorm2d b, ST_Tensor input);
SMILE_API ST_Module       smile_batchnorm2d_as_module(ST_BatchNorm2d b);

/* ---- Dropout ---- */

SMILE_API ST_Dropout smile_dropout_create (double p, int inplace);
SMILE_API void       smile_dropout_free   (ST_Dropout d);
SMILE_API ST_Tensor  smile_dropout_forward(ST_Dropout d, ST_Tensor input);
SMILE_API int        smile_dropout_is_training(ST_Dropout d);
SMILE_API ST_Module  smile_dropout_as_module(ST_Dropout d);

/* ---- Embedding ---- */

SMILE_API ST_Embedding smile_embedding_create (int64_t num_embeddings, int64_t embedding_dim);
/**
 * Like {@code smile_embedding_create} but skips normal init (empty weights only).
 * {@code device_type}/{@code device_index} select where empty storage is allocated.
 */
SMILE_API ST_Embedding smile_embedding_create_uninitialized(int64_t num_embeddings, int64_t embedding_dim,
                                                            int device_type, int8_t device_index);
SMILE_API void          smile_embedding_free   (ST_Embedding e);
SMILE_API ST_Tensor     smile_embedding_forward(ST_Embedding e, ST_Tensor input);
SMILE_API ST_Module     smile_embedding_as_module(ST_Embedding e);

/* ---- GroupNorm ---- */

SMILE_API ST_GroupNorm smile_groupnorm_create (int64_t num_groups, int64_t num_channels,
                                                double eps, int affine);
SMILE_API void          smile_groupnorm_free   (ST_GroupNorm g);
SMILE_API ST_Tensor     smile_groupnorm_forward(ST_GroupNorm g, ST_Tensor input);
SMILE_API ST_Module     smile_groupnorm_as_module(ST_GroupNorm g);

/* ---- LayerNorm ---- */

SMILE_API ST_LayerNorm smile_layernorm_create(const int64_t *normalized_shape,
                                              int ndim,
                                              double eps,
                                              int elementwise_affine);
SMILE_API void         smile_layernorm_free   (ST_LayerNorm ln);
SMILE_API ST_Tensor    smile_layernorm_forward(ST_LayerNorm ln, ST_Tensor input);
SMILE_API ST_Module    smile_layernorm_as_module(ST_LayerNorm ln);

/* ---- MaxPool2d ---- */

/**
 * @param kernel   two-element array [kH, kW]
 * @param stride   two-element array [sH, sW]  (NULL → same as kernel)
 * @param padding  two-element array [pH, pW]  (NULL → {0,0})
 */
SMILE_API ST_MaxPool2d smile_maxpool2d_create (const int64_t *kernel,
                                                const int64_t *stride,
                                                const int64_t *padding);
SMILE_API void          smile_maxpool2d_free   (ST_MaxPool2d p);
SMILE_API ST_Tensor     smile_maxpool2d_forward(ST_MaxPool2d p, ST_Tensor input);
SMILE_API ST_Module     smile_maxpool2d_as_module(ST_MaxPool2d p);

/* ---- AvgPool2d ---- */

SMILE_API ST_AvgPool2d smile_avgpool2d_create (const int64_t *kernel,
                                                const int64_t *stride,
                                                const int64_t *padding);
SMILE_API void          smile_avgpool2d_free   (ST_AvgPool2d p);
SMILE_API ST_Tensor     smile_avgpool2d_forward(ST_AvgPool2d p, ST_Tensor input);
SMILE_API ST_Module     smile_avgpool2d_as_module(ST_AvgPool2d p);

/* ---- AdaptiveAvgPool2d ---- */

/**
 * @param output_size  two-element array [oH, oW]; use -1 for "none" in either dimension.
 */
SMILE_API ST_AdaptiveAvgPool2d smile_adaptive_avgpool2d_create (const int64_t *output_size);
SMILE_API void                  smile_adaptive_avgpool2d_free   (ST_AdaptiveAvgPool2d p);
SMILE_API ST_Tensor             smile_adaptive_avgpool2d_forward(ST_AdaptiveAvgPool2d p,
                                                                  ST_Tensor input);
SMILE_API ST_Module             smile_adaptive_avgpool2d_as_module(ST_AdaptiveAvgPool2d p);

/* ---- GRU ---- */

/**
 * Creates a multi-layer Gated Recurrent Unit (GRU) module matching
 * {@code torch.nn.GRU}.
 *
 * @param input_size    number of expected features in input x (> 0)
 * @param hidden_size   number of features in hidden state h (> 0)
 * @param num_layers    number of stacked recurrent layers (> 0)
 * @param bias          1 to use bias weights b_ih and b_hh, 0 to omit
 * @param batch_first   1 for (N, L, H_in) layout, 0 for (L, N, H_in)
 * @param dropout       inter-layer dropout probability in [0.0, 1.0]
 * @param bidirectional 1 for bidirectional GRU, 0 for unidirectional
 * @return opaque GRU handle, or NULL on error (see smile_last_error)
 */
SMILE_API ST_GRU smile_gru_create(int64_t input_size,
                                  int64_t hidden_size,
                                  int64_t num_layers,
                                  int bias,
                                  int batch_first,
                                  double dropout,
                                  int bidirectional);

SMILE_API void smile_gru_free(ST_GRU g);

/**
 * Forward pass through the GRU.
 *
 * Supports both batched 3D inputs ((L, N, H_in) or (N, L, H_in)) and
 * unbatched 2D inputs ((L, H_in), ignoring batch_first).
 *
 * @param g          GRU handle
 * @param input      input sequence tensor (2D or 3D)
 * @param hx         optional initial hidden state (NULL for zeros)
 * @param output_out receives the sequence output tensor (required, caller owns)
 * @param hn_out     optional; if non-NULL, receives final hidden state h_n
 *                   (caller owns). Pass NULL to discard h_n without allocating.
 * @return 0 on success, -1 on error (see smile_last_error)
 */
SMILE_API int smile_gru_forward(ST_GRU g,
                                ST_Tensor input,
                                ST_Tensor hx,
                                ST_Tensor *output_out,
                                ST_Tensor *hn_out);

/**
 * Compacts parameter tensors into a contiguous buffer for cuDNN fast-path
 * execution on GPU. Safe to call on CPU as well.
 */
SMILE_API void smile_gru_flatten_parameters(ST_GRU g);

/** Returns a borrowed ST_Module view of the GRU module. */
SMILE_API ST_Module smile_gru_as_module(ST_GRU g);

/* ---- LSTM ---- */

/**
 * Creates a multi-layer Long Short-Term Memory (LSTM) module matching
 * {@code torch.nn.LSTM}.
 *
 * @param input_size    number of expected features in input x (> 0)
 * @param hidden_size   number of features in cell state c (> 0)
 * @param num_layers    number of stacked recurrent layers (> 0)
 * @param bias          1 to use bias weights b_ih and b_hh, 0 to omit
 * @param batch_first   1 for (N, L, H_in) layout, 0 for (L, N, H_in)
 * @param dropout       inter-layer dropout probability in [0.0, 1.0]
 * @param bidirectional 1 for bidirectional LSTM, 0 for unidirectional
 * @param proj_size     projection size (0 for none; if > 0 must satisfy 0 < proj_size < hidden_size)
 * @return opaque LSTM handle, or NULL on error (see smile_last_error)
 */
SMILE_API ST_LSTM smile_lstm_create(int64_t input_size,
                                    int64_t hidden_size,
                                    int64_t num_layers,
                                    int bias,
                                    int batch_first,
                                    double dropout,
                                    int bidirectional,
                                    int64_t proj_size);

SMILE_API void smile_lstm_free(ST_LSTM l);

/**
 * Forward pass through LSTM (2D unbatched or 3D batched).
 * h0 and c0 must either BOTH be NULL (defaults to zeros) or BOTH be non-NULL.
 * hn_out / cn_out are optional: pass NULL to discard without allocating handles.
 */
SMILE_API int smile_lstm_forward(ST_LSTM l,
                                 ST_Tensor input,
                                 ST_Tensor h0,
                                 ST_Tensor c0,
                                 ST_Tensor *output_out,
                                 ST_Tensor *hn_out,
                                 ST_Tensor *cn_out);

/** Packed forward (reuses ST_PackedSequence). */
SMILE_API int smile_lstm_forward_packed(ST_LSTM l,
                                        ST_PackedSequence input,
                                        ST_Tensor h0,
                                        ST_Tensor c0,
                                        ST_PackedSequence *output_out,
                                        ST_Tensor *hn_out,
                                        ST_Tensor *cn_out);

SMILE_API void      smile_lstm_flatten_parameters(ST_LSTM l);
SMILE_API ST_Module smile_lstm_as_module(ST_LSTM l);

/* ---- PackedSequence & RNN utilities ---- */

SMILE_API void      smile_packed_sequence_free(ST_PackedSequence ps);
SMILE_API ST_Tensor smile_packed_sequence_data(ST_PackedSequence ps);
SMILE_API ST_Tensor smile_packed_sequence_batch_sizes(ST_PackedSequence ps);
SMILE_API ST_Tensor smile_packed_sequence_sorted_indices(ST_PackedSequence ps);   /* NULL if undefined */
SMILE_API ST_Tensor smile_packed_sequence_unsorted_indices(ST_PackedSequence ps); /* NULL if undefined */
SMILE_API ST_PackedSequence smile_packed_sequence_to(ST_PackedSequence ps,
                                                     ST_Device device,
                                                     ST_DType dtype);

SMILE_API ST_PackedSequence smile_rnn_pack_padded_sequence(ST_Tensor input,
                                                           ST_Tensor lengths,
                                                           int batch_first,
                                                           int enforce_sorted);

SMILE_API int smile_rnn_pad_packed_sequence(ST_PackedSequence sequence,
                                            int batch_first,
                                            double padding_value,
                                            int64_t total_length, /* <= 0 means omitted */
                                            ST_Tensor *output_out,
                                            ST_Tensor *lengths_out);

SMILE_API ST_PackedSequence smile_rnn_pack_sequence(ST_TensorVec sequences,
                                                    int enforce_sorted);

SMILE_API ST_Tensor smile_rnn_pad_sequence(ST_TensorVec sequences,
                                           int batch_first,
                                           double padding_value,
                                           const char *padding_side); /* "right" or "left" */

SMILE_API int smile_gru_forward_packed(ST_GRU g,
                                       ST_PackedSequence input,
                                       ST_Tensor hx,
                                       ST_PackedSequence *output_out,
                                       ST_Tensor *hn_out);

/* =========================================================================
 * Optimizers
 *
 * All optimizer constructors accept the parameter tensor vector returned by
 * smile_module_parameters().  They do NOT take ownership of the vector — the
 * caller should free it after creating the optimizer.
 * ========================================================================= */

/* The optimizer functions below are deprecated: smile.deep optimizers are implemented in Java. They remain for one
 * release, and as the reference of the parity tests. */

/** SGD optimizer.
 *  @param nesterov 1 to enable Nesterov momentum, 0 to disable. */
SMILE_API ST_Optimizer smile_sgd_create(ST_TensorVec params,
                                        double lr, double momentum,
                                        double weight_decay, double dampening,
                                        int nesterov);

/** Adam optimizer.
 *  @param beta1 first moment coefficient  (default 0.9)
 *  @param beta2 second moment coefficient (default 0.999)
 *  @param amsgrad 1 to use AMSGrad variant */
SMILE_API ST_Optimizer smile_adam_create(ST_TensorVec params,
                                         double lr, double beta1, double beta2,
                                         double eps, double weight_decay,
                                         int amsgrad);

/** AdamW optimizer. */
SMILE_API ST_Optimizer smile_adamw_create(ST_TensorVec params,
                                           double lr, double beta1, double beta2,
                                           double eps, double weight_decay,
                                           int amsgrad);

/** RMSprop optimizer. */
SMILE_API ST_Optimizer smile_rmsprop_create(ST_TensorVec params,
                                             double lr, double alpha, double eps,
                                             double weight_decay, double momentum,
                                             int centered);

SMILE_API void smile_optimizer_free      (ST_Optimizer opt);
SMILE_API void smile_optimizer_zero_grad (ST_Optimizer opt);
SMILE_API void smile_optimizer_step      (ST_Optimizer opt);

/** Updates the learning rate of every param group. */
SMILE_API void smile_optimizer_set_lr(ST_Optimizer opt, double lr);

/* =========================================================================
 * Version / build info
 * ========================================================================= */

/** Writes the libtorch version string into buf. */
SMILE_API int smile_torch_version(char *buf, int buf_len);

/** Sets the default dtype used by tensor factories that don't specify one. */
SMILE_API void smile_set_default_dtype(ST_DType dtype);

/** Seeds the global RNG for reproducible sampling. */
SMILE_API void smile_manual_seed(int64_t seed);

/* Random generators (at::Generator). device_type follows ST_DeviceType; a negative index means the current device.
 * A generator handle must be released with smile_generator_free, which leaves a default generator itself intact. */
typedef struct ST_Generator_ *ST_Generator;

/** A new, independent generator seeded with {@code seed}; NULL on error. */
SMILE_API ST_Generator smile_generator_create(int device_type, int index, int64_t seed);
/** A handle to the default (global) generator of a device; NULL on error. */
SMILE_API ST_Generator smile_generator_default(int device_type, int index);
SMILE_API void smile_generator_free(ST_Generator g);
/** Reseeds the generator. Returns 0 on success. */
SMILE_API int smile_generator_manual_seed(ST_Generator g, int64_t seed);
/** The seed the generator was last seeded with. */
SMILE_API int64_t smile_generator_initial_seed(ST_Generator g);
/** The generator state as a 1-D uint8 CPU tensor; NULL on error. */
SMILE_API ST_Tensor smile_generator_get_state(ST_Generator g);
/** Restores a state returned by smile_generator_get_state on the same device type. Returns 0 on success. */
SMILE_API int smile_generator_set_state(ST_Generator g, const uint8_t *state, int64_t n);

/** torch.use_deterministic_algorithms, plus cuDNN deterministic mode. */
SMILE_API void smile_set_deterministic(int on, int warn_only);
SMILE_API int smile_is_deterministic(void);

/* =========================================================================
 * Tensor parallelism (single-process multi-GPU collectives)
 * ========================================================================= */

/**
 * Opaque NCCL communicator for a local TP (or future PP) device group.
 * Null when NCCL is unavailable; peer-copy collectives remain usable.
 */
typedef struct ST_NcclComm_ *ST_NcclComm;

/**
 * Creates an NCCL communicator for {@code n} local CUDA devices
 * ({@code ncclCommInitAll}). Returns null on failure / when built without NCCL.
 *
 * @param n              number of ranks (== device count).
 * @param device_indices CUDA device indices length {@code n}.
 */
SMILE_API ST_NcclComm smile_nccl_comm_create(int n, const int *device_indices);

/**
 * Writes a fresh 128-byte NCCL unique id to {@code out}; the process that creates a multi-process communicator shares it
 * (out of band) with every other process. Returns 0, or -1 with the error set.
 */
SMILE_API int smile_nccl_unique_id(unsigned char *out);

/**
 * Creates this process's part of a communicator that spans {@code world_size} ranks: local ranks
 * {@code rank_offset .. rank_offset + n_local - 1} on {@code device_indices}. Every process of the world must call it
 * with the same unique id and world size at the same time. The {@code rank} arguments of the collectives below are
 * LOCAL indices (0 .. n_local - 1); {@code root} of a broadcast is a world rank.
 */
SMILE_API ST_NcclComm smile_nccl_comm_create_ranks(int n_local, const int *device_indices, int world_size,
                                                   int rank_offset, const unsigned char *unique_id);

/** Destroys a communicator created by {@link #smile_nccl_comm_create}. */
SMILE_API void smile_nccl_comm_free(ST_NcclComm comm);

/**
 * Aborts a communicator ({@code ncclCommAbort}): collectives that wait for a rank that will never call them are
 * released, and later collectives fail. Call from a thread that is not one of the waiting ranks. Waits at most 10
 * seconds: the abort of a rank that never joined the collective may not return. The handle still has to be freed with
 * {@link #smile_nccl_comm_free}. Returns 0, or -1 with the error set.
 */
SMILE_API int smile_nccl_comm_abort(ST_NcclComm comm);

/**
 * In-place sum all-reduce of {@code local} on {@code rank} using NCCL.
 * Every rank must call concurrently with its own tensor (same shape/dtype).
 *
 * @return 0 on success, non-zero on failure.
 */
SMILE_API int smile_nccl_all_reduce_sum(ST_NcclComm comm, int rank, ST_Tensor local);

/**
 * Broadcasts {@code local} from {@code root} to every rank. Each rank passes
 * its own tensor buffer (same shape); root's data is copied to the others.
 */
SMILE_API int smile_nccl_broadcast(ST_NcclComm comm, int rank, int root, ST_Tensor local);

/**
 * In-place sum all-reduce across {@code n} tensors that already live on
 * distinct CUDA devices (same shape and dtype). When {@code n <= 1} this is a
 * no-op. Peer-copy fallback when NCCL is not used by the caller.
 *
 * @param tensors array of {@code n} tensor handles.
 * @param n       number of ranks / tensors.
 * @return 0 on success, non-zero on failure (see {@link #smile_last_error}).
 */
SMILE_API int smile_tp_all_reduce_sum(ST_Tensor *tensors, int n);

/**
 * Copies {@code tensors[root]} onto every other tensor (same shape/dtype,
 * each on its own device). No-op when {@code n <= 1}.
 */
SMILE_API int smile_tp_broadcast(ST_Tensor *tensors, int n, int root);

/* =========================================================================
 * Gated DeltaNet fused recurrent rule
 * ========================================================================= */

/**
 * Fused recurrent gated delta rule. Mutates {@code state} in place (float
 * {@code [B,H,Dk,Dv]}). Returns output {@code [B,S,H,Dv]} in {@code query}'s dtype.
 *
 * Layouts: query/key/value {@code [B,S,H,D]}, g/beta {@code [B,S,H]}.
 *
 * @param qk_l2norm non-zero to L2-normalize Q/K along the last dim.
 * @return newly allocated output tensor, or null on error.
 */
SMILE_API ST_Tensor smile_recurrent_gated_delta_rule(
        ST_Tensor query, ST_Tensor key, ST_Tensor value,
        ST_Tensor g, ST_Tensor beta, ST_Tensor state,
        int qk_l2norm);

/**
 * Same as {@link smile_recurrent_gated_delta_rule} but also writes the state
 * after step {@code t} into {@code ckpts[t]} (float, contiguous, at least as
 * large as {@code state}) for {@code t < n_ckpt}. One launch for a whole MTP
 * verify window. CUDA fused kernel only (returns null with an error otherwise);
 * {@code n_ckpt <= 8} and {@code n_ckpt <= S}.
 */
SMILE_API ST_Tensor smile_recurrent_gated_delta_rule_ckpt(
        ST_Tensor query, ST_Tensor key, ST_Tensor value,
        ST_Tensor g, ST_Tensor beta, ST_Tensor state,
        int qk_l2norm, ST_Tensor *ckpts, int n_ckpt);

/**
 * MTP verify window in two launches: fused depthwise causal conv1d + SiLU + QKV
 * split + head repeat over {@code hidden} {@code [B,S,C]} (rolls {@code conv_state}
 * in place, writes the conv state after each position to {@code conv_ckpts[t]}),
 * then the fused recurrent gated delta rule (updates {@code rec_state} in place,
 * writes the state after each position to {@code rec_ckpts[t]}). {@code g}/{@code beta}
 * are {@code [B,S,Hv]}. Returns the core output {@code [B,S,Hv,Dv]} in
 * {@code hidden}'s dtype, or null (error set) if unsupported — in which case no
 * state was modified. CUDA only; {@code 1 <= n_ckpt <= S <= 8} (checkpoints are written for the
 * first {@code n_ckpt} positions; the last position's state is the final {@code rec_state}).
 */
SMILE_API ST_Tensor smile_gated_delta_verify_window(
        ST_Tensor hidden, ST_Tensor conv_state, ST_Tensor conv_weight,
        ST_Tensor g, ST_Tensor beta, ST_Tensor rec_state,
        int num_k_heads, int num_v_heads, int head_k_dim, int head_v_dim,
        int qk_l2norm,
        ST_Tensor *conv_ckpts, ST_Tensor *rec_ckpts, int n_ckpt);

/**
 * As smile_gated_delta_verify_window, with the gates folded into the recurrent kernel: takes the raw bf16 {@code a}/{@code b}
 * projections {@code [B,S,Hv]} plus float {@code a_log_f}/{@code dt_bias_f} {@code [Hv]} instead of precomputed g/beta, and
 * skips the host-side layout conversions. Requires bf16, head_k_dim 128, head_v_dim % 32 == 0; returns NULL (nothing
 * modified) otherwise. Returns the core {@code [B,S,Hv,head_v_dim]}.
 */
SMILE_API ST_Tensor smile_gated_delta_verify_window_fused(
        ST_Tensor hidden, ST_Tensor conv_state, ST_Tensor conv_weight,
        ST_Tensor a, ST_Tensor b, ST_Tensor a_log_f, ST_Tensor dt_bias_f, ST_Tensor rec_state,
        int num_k_heads, int num_v_heads, int head_k_dim, int head_v_dim,
        int qk_l2norm,
        ST_Tensor *conv_ckpts, ST_Tensor *rec_ckpts, int n_ckpt);

/**
 * Fused decay gate {@code g = -exp(A_log) * softplus(a + dt_bias)}.
 * Returns float {@code [B,S,H]} (or broadcast-compatible shape of {@code a}).
 */
SMILE_API ST_Tensor smile_gated_delta_compute_g(
        ST_Tensor a, ST_Tensor a_log, ST_Tensor dt_bias);

/**
 * Fused {@code beta = sigmoid(b)} and {@code g = -exp(A_log)*softplus(a+dt_bias)}.
 * Returns {@code g} (float); writes newly allocated {@code beta} (float) to
 * {@code out_beta} (caller owns both).
 */
SMILE_API ST_Tensor smile_gated_delta_compute_gates(
        ST_Tensor a, ST_Tensor b, ST_Tensor a_log, ST_Tensor dt_bias,
        ST_Tensor *out_beta);

/**
 * Repeat heads along dim 2: {@code [B,S,H,D] → [B,S,H*rep,D]} (one kernel).
 */
SMILE_API ST_Tensor smile_repeat_kv_heads(ST_Tensor x, int rep);

/**
 * Qwen RMSNorm: {@code rms_norm(x) * (1 + weight)} in {@code x}'s dtype.
 * Prefers fused {@code at::rms_norm} when available.
 */
SMILE_API ST_Tensor smile_rms_norm(ST_Tensor x, ST_Tensor weight, double eps);

/**
 * Bicubic resize with antialiasing, matching torchvision's {@code resize(antialias=True)}: x is
 * [N, C, H, W] (uint8 inputs are computed in float and rounded back), the result is [N, C, out_h, out_w].
 */
SMILE_API ST_Tensor smile_resize_bicubic_aa(ST_Tensor x, int out_h, int out_w);

/**
 * Gated RMSNorm: {@code weight * rms_norm(x) * silu(gate)} in {@code x}'s dtype.
 * {@code x} and {@code gate} are {@code [..., D]}; {@code weight} is {@code [D]}.
 */
SMILE_API ST_Tensor smile_rms_norm_gated(
        ST_Tensor x, ST_Tensor gate, ST_Tensor weight, double eps);

/**
 * {@code x * sigmoid(gate)} elementwise (same dtype as {@code x}).
 */
SMILE_API ST_Tensor smile_mul_sigmoid(ST_Tensor x, ST_Tensor gate);

/**
 * Depthwise causal conv1d update (decode-oriented). Mutates {@code conv_state}
 * in place. {@code hidden} {@code [B,C,L]}, {@code conv_state} {@code [B,C,K-1]},
 * {@code weight} {@code [C,K]} (or {@code [1,C,K]}). Returns SiLU output
 * {@code [B,C,L]} in {@code hidden}'s dtype.
 */
SMILE_API ST_Tensor smile_causal_conv1d_update(
        ST_Tensor hidden, ST_Tensor conv_state, ST_Tensor weight);

/**
 * Decode {@code S==1}: depthwise causal conv1d + QKV channel split + K/V head
 * repeat in one path. {@code hidden} {@code [B,C,1]}, state {@code [B,C,K-1]},
 * weight {@code [C,K]}. Returns query {@code [B,1,num_v_heads,head_k_dim]};
 * writes key (same shape) and value {@code [B,1,num_v_heads,head_v_dim]}.
 */
SMILE_API ST_Tensor smile_causal_conv1d_update_split_qkv(
        ST_Tensor hidden, ST_Tensor conv_state, ST_Tensor weight,
        int num_k_heads, int num_v_heads, int head_k_dim, int head_v_dim,
        ST_Tensor *out_k, ST_Tensor *out_v);

/**
 * Whole Gated DeltaNet decode core for {@code S==1} in two launches (conv update + QKV split, then the recurrent rule
 * with the gates folded in). {@code hidden} bf16 {@code [B,C(,1)]} (the QKV projection), {@code conv_state} bf16
 * {@code [B,C,K-1]} (updated in place), {@code conv_weight_f} float {@code [C,K]}, {@code a}/{@code b} bf16 {@code [B,Hv]},
 * {@code a_log_f}/{@code dt_bias_f} float {@code [Hv]}, {@code rec_state} float {@code [B,Hv,128,Dv]} (updated in place).
 * Returns the bf16 core {@code [B*Hv, head_v_dim]}, or NULL when the layout/dtype/shape is unsupported (nothing modified).
 */
SMILE_API ST_Tensor smile_gated_delta_decode_fused(
        ST_Tensor hidden, ST_Tensor conv_state, ST_Tensor conv_weight_f,
        ST_Tensor a, ST_Tensor b, ST_Tensor a_log_f, ST_Tensor dt_bias_f, ST_Tensor rec_state,
        int num_k_heads, int num_v_heads, int head_k_dim, int head_v_dim);

/**
 * HF {@code apply_rotary_pos_emb} / {@code rotate_half} on query and key.
 * {@code xq}/{@code xk} are {@code [B,S,H,D]}; {@code cos}/{@code sin} are
 * {@code [S,R]}, {@code [B,S,R]}, or {@code [R]} (R = rotary_dim). Returns
 * rotated query; writes rotated key to {@code out_k} (caller owns both).
 */
SMILE_API ST_Tensor smile_apply_rotary_pos_emb(
        ST_Tensor xq, ST_Tensor xk, ST_Tensor cos, ST_Tensor sin,
        int rotary_dim, ST_Tensor *out_k);

/* =========================================================================
 * FlashInfer / paged attention backend
 * ========================================================================= */

/** Opaque workspace for FlashInfer-style paged attention. */
typedef struct ST_CudaGraph_ *ST_CudaGraph;

/** Creates an empty CUDA graph session (CUDA builds only). */
SMILE_API ST_CudaGraph smile_cuda_graph_create(void);

/** Destroys a graph session. */
SMILE_API void smile_cuda_graph_destroy(ST_CudaGraph graph);

/**
 * Begins graph capture on {@code device_index}'s dedicated stream.
 * All GPU work until {@link smile_cuda_graph_capture_end} must run on the
 * calling thread with the same device current.
 *
 * @return 0 on success, -1 on error.
 */
SMILE_API int smile_cuda_graph_capture_begin(ST_CudaGraph graph, int device_index);

/** Ends capture (graph is instantiated automatically when keep_graph=false). */
SMILE_API int smile_cuda_graph_capture_end(ST_CudaGraph graph);

/** Replays a captured graph (inputs must be updated in place first). */
SMILE_API int smile_cuda_graph_replay(ST_CudaGraph graph);
SMILE_API int smile_cuda_graph_replay_async(ST_CudaGraph graph);
SMILE_API int smile_cuda_graph_wait(ST_CudaGraph graph);

/** @return 1 when capture has completed and the graph is replayable. */
SMILE_API int smile_cuda_graph_is_ready(ST_CudaGraph graph);

typedef struct ST_FlashInferWorkspace_ *ST_FlashInferWorkspace;

/** Non-zero when paged attention was compiled into this library (CUDA). */
SMILE_API int smile_flashinfer_is_available(void);

/**
 * Creates a per-device workspace.
 * @param device_index CUDA device ordinal.
 * @param workspace_bytes scratch hint (0 = default).
 */
SMILE_API ST_FlashInferWorkspace smile_flashinfer_workspace_create(
        int device_index, int64_t workspace_bytes);

SMILE_API void smile_flashinfer_workspace_free(ST_FlashInferWorkspace ws);

/** @return CUDA device index stored in the workspace, or -1. */
SMILE_API int smile_flashinfer_workspace_device_index(ST_FlashInferWorkspace ws);

/** Invalidates cached decode plans and prefill gather slots for the next step. */
SMILE_API void smile_flashinfer_workspace_invalidate_runtime_cache(ST_FlashInferWorkspace ws);

/** Clears only prefill gather caches; retains decode-plan cache when still valid. */
SMILE_API void smile_flashinfer_workspace_invalidate_prefill_runtime_cache(ST_FlashInferWorkspace ws);

/**
 * Paged attention over KvCachePool storage.
 *
 * @param query            {@code [B, Hq, S, D]}
 * @param k_cache          {@code [numSlots, Hkv, D]} (one layer slice)
 * @param v_cache          {@code [numSlots, Hkv, D]}
 * @param paged_kv_indptr  int32 {@code [B+1]}
 * @param paged_kv_indices int32 {@code [num_pages]}
 * @param paged_kv_last_page_len int32 {@code [B]}
 * @param page_size        tokens per page
 * @param num_kv_heads     Hkv
 * @param head_dim         D
 * @param cache_len        total sequence length (for CSR validation)
 * @param scale            attention scale (&le;0 → 1/sqrt(D))
 * @param k_scale          FP8 KV key dequant scale (1.0 when KV is bf16/fp16)
 * @param v_scale          FP8 KV value dequant scale (1.0 when KV is bf16/fp16)
 * @param is_causal        used only when {@code attn_mask} is null
 * @param attn_mask        optional additive mask (same as torch_native); nullable
 * @param workspace        from {@link smile_flashinfer_workspace_create}
 * @return output {@code [B, Hq, S, D]}, or null on error
 */
SMILE_API ST_Tensor smile_flashinfer_paged_attention(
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
        ST_FlashInferWorkspace workspace);

/** Clears only the cached verify-graph plan (SMILE_VERIFY_CUDA_GRAPH); independent
 * of {@link smile_flashinfer_workspace_invalidate_runtime_cache}. */
SMILE_API void smile_flashinfer_workspace_invalidate_verify_runtime_cache(ST_FlashInferWorkspace ws);

/**
 * Stage 1 (SMILE_VERIFY_CUDA_GRAPH): graph-capturable multi-token (S&gt;1) causal
 * paged attention for MTP window verify. Always causal (no attn_mask param —
 * FlashInfer's causal masking here is compile-time, unlike the additive-mask
 * SDPA path {@link smile_flashinfer_paged_attention} uses). Isolated sibling:
 * every other caller keeps using {@link smile_flashinfer_paged_attention}
 * unchanged.
 *
 * @param query            {@code [B, Hq, S, D]}
 * @param k_cache          {@code [numSlots, Hkv, D]} (one layer slice)
 * @param v_cache          {@code [numSlots, Hkv, D]}
 * @param qo_indptr        int32 {@code [B+1]}, values {@code {0,S,2S,...}}
 * @param kv_indptr        int32 {@code [B+1]}
 * @param kv_indices       int32 {@code [num_pages]}
 * @param kv_last_page_len int32 {@code [B]}
 * @param page_size        tokens per page
 * @param num_kv_heads     Hkv
 * @param head_dim         D
 * @param qo_len           S (must equal query's 3rd dim)
 * @param scale            attention scale (&le;0 &rarr; 1/sqrt(D))
 * @param k_scale          FP8 KV key dequant scale (1.0 when KV is bf16/fp16)
 * @param v_scale          FP8 KV value dequant scale (1.0 when KV is bf16/fp16)
 * @param is_causal        diagnostic-only toggle (MaskMode::kCausal vs kNone);
 *                         production callers always pass 1
 * @param workspace        from {@link smile_flashinfer_workspace_create}
 * @return output {@code [B, Hq, S, D]}, or null on error
 */
SMILE_API ST_Tensor smile_flashinfer_paged_attention_verify(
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
        ST_FlashInferWorkspace workspace);

/**
 * Same as {@link smile_flashinfer_paged_attention_verify} but plans into a scratch workspace
 * and plan cache that is disjoint from the one a captured verify CUDA graph reads. Use for
 * every verify-attention call that is not part of (or warming up) a graph bucket.
 */
SMILE_API ST_Tensor smile_flashinfer_paged_attention_verify_eager(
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
        ST_FlashInferWorkspace workspace);

/**
 * Ragged contiguous self-attention (vision tower / varlen prefill).
 *
 * @param query   {@code [N, H, D]} NHD layout
 * @param key     {@code [N, H, D]}
 * @param value   {@code [N, H, D]}
 * @param indptr  int32 {@code [B+1]} cumulative segment lengths
 * @param num_kv_heads H (MHA: equals query heads)
 * @param head_dim D
 * @param scale   attention scale ({@code <=0} → {@code 1/sqrt(D)})
 * @param is_causal causal mask when no explicit {@code attn_mask}
 * @param attn_mask optional additive mask; nullable
 * @return output {@code [N, H, D]}, or null on error
 */
SMILE_API ST_Tensor smile_flashinfer_ragged_attention(
        ST_Tensor query,
        ST_Tensor key,
        ST_Tensor value,
        ST_Tensor indptr,
        int num_kv_heads,
        int head_dim,
        double scale,
        int is_causal,
        ST_Tensor attn_mask);


/* ── Generic ATen dispatcher bridge ───────────────────────────────────────────
 * Calls any registered ATen operator by schema name ("aten::cat", overload "" or "dim", ...) with boxed
 * arguments. Arguments are pushed in schema order; trailing arguments that are not pushed take the schema's
 * default. Tensor results (and tensor lists, flattened) are returned as new handles the caller frees. */
typedef struct ST_AtenArgs_ *ST_AtenArgs;
SMILE_API ST_AtenArgs smile_aten_args_create(void);
SMILE_API void smile_aten_args_free(ST_AtenArgs args);
/** Pushes a tensor; a null handle pushes None. */
SMILE_API void smile_aten_args_push_tensor(ST_AtenArgs args, ST_Tensor t);
SMILE_API void smile_aten_args_push_none(ST_AtenArgs args);
SMILE_API void smile_aten_args_push_int(ST_AtenArgs args, int64_t v);
SMILE_API void smile_aten_args_push_double(ST_AtenArgs args, double v);
SMILE_API void smile_aten_args_push_bool(ST_AtenArgs args, int v);
SMILE_API void smile_aten_args_push_string(ST_AtenArgs args, const char *s);
/** Pushes an int[] argument. */
SMILE_API void smile_aten_args_push_ints(ST_AtenArgs args, const int64_t *v, int64_t n);
/** Pushes a Tensor[] argument. */
SMILE_API void smile_aten_args_push_tensors(ST_AtenArgs args, const ST_Tensor *v, int64_t n);
/** Pushes a Tensor?[] argument (null handles become None), as taken by aten::index. */
SMILE_API void smile_aten_args_push_opt_tensors(ST_AtenArgs args, const ST_Tensor *v, int64_t n);
/** Appends a torch.Generator argument. */
SMILE_API void smile_aten_args_push_generator(ST_AtenArgs a, ST_Generator g);

/**
 * Runs the operator. Returns the number of tensor outputs written to {@code outputs} (at most {@code max_outputs}),
 * or -1 on error (see smile_last_error).
 */
SMILE_API int smile_aten_call(const char *name, const char *overload, ST_AtenArgs args,
                              ST_Tensor *outputs, int max_outputs);

/** Flags for smile_aten_call_ex. */
#define ST_ATEN_GRAD 1  /* do not disable autograd: the ambient grad mode applies and differentiable ops record a graph */
/**
 * Like smile_aten_call, with flags. Without ST_ATEN_GRAD it is identical to smile_aten_call (runs under NoGradGuard).
 * With ST_ATEN_GRAD the call honors the thread's grad mode (a caller's NoGradGuard still disables recording), so the
 * outputs are differentiable when any tensor argument requires grad.
 */
SMILE_API int smile_aten_call_ex(const char *name, const char *overload, ST_AtenArgs args,
                                 ST_Tensor *outputs, int max_outputs, int flags);

/* =========================================================================
 * Autocast (mixed precision). The state is thread-local: exit on the thread that entered.
 * ========================================================================= */
typedef struct ST_Autocast_ *ST_Autocast;
/** Enables autocast of a device type with a dtype, and returns what restores the previous state, or NULL on error. */
SMILE_API ST_Autocast smile_autocast_enter(int device_type, int dtype, int cache_enabled);
/** Restores the state before enter, clearing the cast cache when leaving the outermost region, and frees the handle. */
SMILE_API void smile_autocast_exit(ST_Autocast autocast);
/** Returns the dtype of autocast on this thread, or -1 if it is off. */
SMILE_API int smile_autocast_dtype(int device_type);

/* =========================================================================
 * Custom autograd functions with callbacks. The callbacks must not throw, and backward
 * and release may run on the threads of the autograd engine or of whoever frees the graph.
 * ========================================================================= */
/** The state of one forward or backward callback, valid until it returns. */
typedef struct ST_FunctionFrame_ *ST_FunctionFrame;
/**
 * Runs forward (tensors are the inputs) or backward (tensors are the gradients of the outputs,
 * NULL where undefined). The callee owns the tensor handles. Returns 0, or nonzero after
 * smile_function_frame_fail.
 */
typedef int (*st_function_call)(int64_t id, ST_Tensor *tensors, int64_t n, ST_FunctionFrame frame);
/** The graph node of a call is gone. */
typedef void (*st_function_release)(int64_t id);

/**
 * Applies a custom function to the inputs. Writes up to max_outputs results to outputs and
 * returns their number, or -1 on error.
 */
SMILE_API int smile_autograd_function_apply(int64_t id, st_function_call forward, st_function_call backward,
                                            st_function_release release, ST_Tensor *inputs, int64_t n,
                                            ST_Tensor *outputs, int max_outputs);
/** Sets the outputs of forward, or the gradients of the inputs in backward (NULL for none). */
SMILE_API void smile_function_frame_outputs(ST_FunctionFrame frame, ST_Tensor *tensors, int64_t n);
/** In forward: keeps tensors for backward. */
SMILE_API void smile_function_frame_save(ST_FunctionFrame frame, ST_Tensor *tensors, int64_t n);
/** In forward: marks outputs as not differentiable. */
SMILE_API void smile_function_frame_mark_non_differentiable(ST_FunctionFrame frame, ST_Tensor *tensors, int64_t n);
/** In backward: writes the saved tensors and returns their number, or -1 if they can't be had. */
SMILE_API int smile_function_frame_saved(ST_FunctionFrame frame, ST_Tensor *tensors, int max_tensors);
/** Returns whether the gradient of an input is needed. */
SMILE_API int smile_function_frame_needs_input_grad(ST_FunctionFrame frame, int64_t i);
/** Records why the callback fails. */
SMILE_API void smile_function_frame_fail(ST_FunctionFrame frame, const char *message);
/** Turns autograd recording on or off on this thread and returns the previous setting. */
SMILE_API int smile_grad_mode_set(int enabled);

/* =========================================================================
 * Device streams and events.
 * ========================================================================= */
typedef struct ST_Stream_ *ST_Stream;
typedef struct ST_Event_ *ST_Event;
/** A stream of the device's pool. */
SMILE_API ST_Stream smile_stream_new(int device_type, int8_t index);
/** The stream that this thread submits to. */
SMILE_API ST_Stream smile_stream_current(int device_type, int8_t index);
/** Makes a stream current on this thread and returns the previous one of its device. */
SMILE_API ST_Stream smile_stream_exchange(ST_Stream stream);
SMILE_API void smile_stream_synchronize(ST_Stream stream);
/** Returns 1 if all work of the stream is done, 0 if not, -1 on error. */
SMILE_API int smile_stream_query(ST_Stream stream);
SMILE_API void smile_stream_free(ST_Stream stream);
SMILE_API ST_Event smile_event_new(int device_type, int timing);
/** Marks the current end of the work of a stream. */
SMILE_API void smile_event_record(ST_Event event, ST_Stream stream);
/** Makes the later work of a stream wait for the event. */
SMILE_API void smile_event_block(ST_Event event, ST_Stream stream);
SMILE_API void smile_event_synchronize(ST_Event event);
SMILE_API int smile_event_query(ST_Event event);
SMILE_API double smile_event_elapsed_ms(ST_Event start, ST_Event end);
SMILE_API void smile_event_free(ST_Event event);
/** Keeps the memory of a tensor until the work of another stream that used it is done. */
SMILE_API void smile_tensor_record_stream(ST_Tensor tensor, ST_Stream stream);

/**
 * torch.autograd.grad: writes the gradient of each input to results, NULL for an unused one.
 * grad_outputs, or an element of it, may be NULL for a scalar output. Returns 0, or -1 on error.
 */
SMILE_API int smile_autograd_grad(ST_Tensor *outputs, int64_t n_outputs, ST_Tensor *inputs, int64_t n_inputs,
                                  ST_Tensor *grad_outputs, int retain_graph, int create_graph, int allow_unused,
                                  ST_Tensor *results);
/** backward with a gradient (NULL for a scalar), retain_graph and create_graph. */
SMILE_API void smile_tensor_backward_ex(ST_Tensor t, ST_Tensor gradient, int retain_graph, int create_graph);
/** Keeps the gradient of a non-leaf tensor. */
SMILE_API void smile_tensor_retain_grad(ST_Tensor t);
/**
 * Registers a hook on the gradient of a tensor. The callback receives the gradient and may set
 * one replacement with smile_function_frame_outputs. Returns the position of the hook, or -1.
 */
SMILE_API int64_t smile_tensor_register_hook(ST_Tensor t, int64_t id, st_function_call hook,
                                             st_function_release release);
SMILE_API void smile_tensor_remove_hook(ST_Tensor t, int64_t position);
/** Sets anomaly detection, for all threads. Returns the previous enabled (1) | check_nan (2). */
SMILE_API int smile_autograd_set_anomaly(int enabled, int check_nan);
/** In backward: whether backward() is running rather than autograd.grad(). */
SMILE_API int smile_autograd_is_checkpoint_valid(void);

#ifdef __cplusplus
} /* extern "C" */
#endif


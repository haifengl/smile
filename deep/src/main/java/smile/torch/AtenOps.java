/*
 * Copyright (c) 2010-2026 Haifeng Li. All rights reserved.
 *
 * Smile is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * Smile is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with Smile.  If not, see <https://www.gnu.org/licenses/>.
 */
package smile.torch;

/**
 * ATen schema names ("aten::name" or "aten::name.overload") used by the typed operator API (ADR-001, ADR-002).
 * Every constant is resolved against the loaded LibTorch by {@code AtenSchemaTest}. New typed operators add their
 * schema name here instead of writing it inline.
 *
 * @author Haifeng Li
 */
public final class AtenOps {
    // elementwise
    public static final String SQRT = "aten::sqrt";
    public static final String ERF = "aten::erf";
    public static final String PIN_MEMORY = "aten::pin_memory";
    public static final String TO_OTHER = "aten::to.other";
    public static final String CONSTANT_PAD_ND = "aten::constant_pad_nd";
    public static final String LOG1P = "aten::log1p";
    public static final String SINH = "aten::sinh";
    public static final String ATAN2 = "aten::atan2";
    // reductions and scans
    public static final String STD_DIM = "aten::std.dim";
    public static final String LOGSUMEXP = "aten::logsumexp";
    public static final String CUMPROD = "aten::cumprod";
    public static final String LINALG_VECTOR_NORM = "aten::linalg_vector_norm";
    // indexing and shape
    public static final String INDEX_SELECT = "aten::index_select";
    public static final String MASKED_FILL_SCALAR = "aten::masked_fill.Scalar";
    public static final String ROLL = "aten::roll";
    public static final String REFLECTION_PAD2D = "aten::reflection_pad2d";
    public static final String VIEW_AS_REAL = "aten::view_as_real";
    public static final String VIEW_DTYPE = "aten::view.dtype";
    // matrix products
    public static final String BMM = "aten::bmm";
    public static final String EINSUM = "aten::einsum";
    // vision
    public static final String UPSAMPLE_BILINEAR2D = "aten::upsample_bilinear2d";
    public static final String UPSAMPLE_NEAREST2D = "aten::upsample_nearest2d";
    public static final String CONV_TRANSPOSE2D_INPUT = "aten::conv_transpose2d.input";
    // linear algebra and FFT
    public static final String LINALG_SVDVALS = "aten::linalg_svdvals";
    public static final String LINALG_INV = "aten::linalg_inv";
    public static final String FFT_RFFT = "aten::fft_rfft";
    // losses
    public static final String CROSS_ENTROPY_LOSS = "aten::cross_entropy_loss";
    public static final String CTC_LOSS_INTLIST = "aten::ctc_loss.IntList";
    public static final String LOG_SOFTMAX_INT = "aten::log_softmax.int";

    // random sampling (in place, with an optional generator)
    public static final String UNIFORM_ = "aten::uniform_";
    public static final String NORMAL_ = "aten::normal_";
    public static final String RANDOM_FROM_ = "aten::random_.from";
    public static final String BERNOULLI_FLOAT_ = "aten::bernoulli_.float";
    public static final String MULTINOMIAL = "aten::multinomial";

    // optimizers
    public static final String CLONE = "aten::clone";
    public static final String ZEROS_LIKE = "aten::zeros_like";
    public static final String FOREACH_ADD = "aten::_foreach_add.List";
    public static final String FOREACH_ADD_ = "aten::_foreach_add_.List";
    public static final String FOREACH_ADD_SCALAR_ = "aten::_foreach_add_.Scalar";
    public static final String FOREACH_MUL_ = "aten::_foreach_mul_.Scalar";
    public static final String FOREACH_DIV_ = "aten::_foreach_div_.Scalar";
    public static final String FOREACH_LERP_ = "aten::_foreach_lerp_.Scalar";
    public static final String FOREACH_ADDCMUL = "aten::_foreach_addcmul.Scalar";
    public static final String FOREACH_ADDCMUL_ = "aten::_foreach_addcmul_.Scalar";
    public static final String FOREACH_ADDCDIV_ = "aten::_foreach_addcdiv_.Scalar";
    public static final String FOREACH_SQRT = "aten::_foreach_sqrt";
    public static final String FOREACH_MAXIMUM_ = "aten::_foreach_maximum_.List";
    public static final String DOT = "aten::dot";
    public static final String ADD_ = "aten::add_.Tensor";
    public static final String SUB_TENSOR = "aten::sub.Tensor";
    public static final String MUL_SCALAR = "aten::mul.Scalar";
    public static final String NEG = "aten::neg";
    public static final String ABS = "aten::abs";
    public static final String AMAX = "aten::amax";
    public static final String SUM = "aten::sum";
    public static final String COPY_ = "aten::copy_";
    public static final String RESHAPE = "aten::reshape";
    public static final String NARROW = "aten::narrow";
    public static final String FOREACH_ADD_SCALAR = "aten::_foreach_add.Scalar";
    public static final String FOREACH_MUL = "aten::_foreach_mul.Scalar";
    public static final String FOREACH_MUL_LIST_ = "aten::_foreach_mul_.List";
    public static final String FOREACH_DIV_LIST_ = "aten::_foreach_div_.List";
    public static final String FOREACH_ABS = "aten::_foreach_abs";
    public static final String FOREACH_SIGN = "aten::_foreach_sign";
    public static final String FOREACH_NORM = "aten::_foreach_norm.Scalar";
    public static final String FOREACH_MUL_TENSOR_ = "aten::_foreach_mul_.Tensor";
    public static final String FOREACH_CLAMP_MIN_ = "aten::_foreach_clamp_min_.Scalar";
    public static final String FOREACH_CLAMP_MAX_ = "aten::_foreach_clamp_max_.Scalar";
    public static final String STACK = "aten::stack";
    public static final String RECIPROCAL = "aten::reciprocal";
    public static final String CLAMP_MAX = "aten::clamp_max";

    private AtenOps() {
    }

    // Typed operators of smile.deep.tensor.Tensor.
    public static final String SQUARE = "aten::square";
    public static final String FLOOR = "aten::floor";
    public static final String CEIL = "aten::ceil";
    public static final String ROUND = "aten::round";
    public static final String TRUNC = "aten::trunc";
    public static final String SIGN = "aten::sign";
    public static final String ERFC = "aten::erfc";
    public static final String EXPM1 = "aten::expm1";
    public static final String LOG2 = "aten::log2";
    public static final String LOG10 = "aten::log10";
    public static final String ATAN = "aten::atan";
    public static final String COSH = "aten::cosh";
    public static final String ASINH = "aten::asinh";
    public static final String ACOSH = "aten::acosh";
    public static final String ATANH = "aten::atanh";
    public static final String ISNAN = "aten::isnan";
    public static final String ISINF = "aten::isinf";
    public static final String ISFINITE = "aten::isfinite";
    public static final String NAN_TO_NUM = "aten::nan_to_num";
    public static final String LERP_SCALAR = "aten::lerp.Scalar";
    public static final String LERP_TENSOR = "aten::lerp.Tensor";
    public static final String CLAMP_MIN = "aten::clamp_min";
    public static final String MAXIMUM = "aten::maximum";
    public static final String MINIMUM = "aten::minimum";
    public static final String FMOD_TENSOR = "aten::fmod.Tensor";
    public static final String FMOD_SCALAR = "aten::fmod.Scalar";
    public static final String REMAINDER_TENSOR = "aten::remainder.Tensor";
    public static final String REMAINDER_SCALAR = "aten::remainder.Scalar";
    public static final String ADDCMUL = "aten::addcmul";
    public static final String ADDCDIV = "aten::addcdiv";
    public static final String STD = "aten::std";
    public static final String VAR = "aten::var";
    public static final String VAR_DIM = "aten::var.dim";
    public static final String PROD = "aten::prod";
    public static final String PROD_DIM_INT = "aten::prod.dim_int";
    public static final String ARGMIN = "aten::argmin";
    public static final String MEDIAN = "aten::median";
    public static final String MEDIAN_DIM = "aten::median.dim";
    public static final String KTHVALUE = "aten::kthvalue";
    public static final String MODE = "aten::mode";
    public static final String BINCOUNT = "aten::bincount";
    public static final String _UNIQUE2 = "aten::_unique2";
    public static final String SORT = "aten::sort";
    public static final String ARGSORT = "aten::argsort";
    public static final String ANY_DIM = "aten::any.dim";
    public static final String ALL_DIM = "aten::all.dim";
    public static final String ANY = "aten::any";
    public static final String AMINMAX = "aten::aminmax";
    public static final String NANSUM = "aten::nansum";
    public static final String NANMEAN = "aten::nanmean";
    public static final String MASKED_SELECT = "aten::masked_select";
    public static final String MASKED_SCATTER = "aten::masked_scatter";
    public static final String TAKE = "aten::take";
    public static final String REPEAT = "aten::repeat";
    public static final String REPEAT_INTERLEAVE_SELF_INT = "aten::repeat_interleave.self_int";
    public static final String TILE = "aten::tile";
    public static final String UNFOLD = "aten::unfold";
    public static final String DIAGONAL = "aten::diagonal";
    public static final String DIAG = "aten::diag";
    public static final String MOVEDIM_INT = "aten::movedim.int";
    public static final String SWAPAXES = "aten::swapaxes";
    public static final String SELECT_INT = "aten::select.int";
    public static final String MESHGRID_INDEXING = "aten::meshgrid.indexing";
    public static final String BROADCAST_TO = "aten::broadcast_to";
    public static final String INDEX_ADD = "aten::index_add";
    public static final String INDEX_COPY = "aten::index_copy";
    public static final String SCATTER_SRC = "aten::scatter.src";
    public static final String SCATTER_VALUE = "aten::scatter.value";
    public static final String SCATTER_ADD = "aten::scatter_add";
    public static final String NONZERO = "aten::nonzero";
    public static final String SEARCHSORTED_TENSOR = "aten::searchsorted.Tensor";
    public static final String BUCKETIZE_TENSOR = "aten::bucketize.Tensor";
    public static final String HISTC = "aten::histc";
    public static final String MM = "aten::mm";
    public static final String BADDBMM = "aten::baddbmm";
    public static final String ADDMM = "aten::addmm";
    public static final String MV = "aten::mv";
    public static final String TENSORDOT = "aten::tensordot";
    public static final String KRON = "aten::kron";
    public static final String LINALG_CROSS = "aten::linalg_cross";
    public static final String CDIST = "aten::cdist";
    public static final String TRACE = "aten::trace";

    // Operators of smile.deep.Functional, smile.deep.tensor.Linalg and Fft.
    public static final String UPSAMPLE_NEAREST1D = "aten::upsample_nearest1d";
    public static final String UPSAMPLE_NEAREST3D = "aten::upsample_nearest3d";
    public static final String UPSAMPLE_NEAREST_EXACT2D = "aten::_upsample_nearest_exact2d";
    public static final String UPSAMPLE_LINEAR1D = "aten::upsample_linear1d";
    public static final String UPSAMPLE_BICUBIC2D = "aten::upsample_bicubic2d";
    public static final String UPSAMPLE_TRILINEAR3D = "aten::upsample_trilinear3d";
    public static final String ADAPTIVE_AVG_POOL1D = "aten::adaptive_avg_pool1d";
    public static final String ADAPTIVE_AVG_POOL2D = "aten::adaptive_avg_pool2d";
    public static final String ADAPTIVE_AVG_POOL3D = "aten::adaptive_avg_pool3d";
    public static final String PAD = "aten::pad";
    public static final String ONE_HOT = "aten::one_hot";
    public static final String COSINE_SIMILARITY = "aten::cosine_similarity";
    public static final String PAIRWISE_DISTANCE = "aten::pairwise_distance";
    public static final String LINEAR = "aten::linear";
    public static final String BILINEAR = "aten::bilinear";
    public static final String CONV1D = "aten::conv1d";
    public static final String CONV_TRANSPOSE1D = "aten::conv_transpose1d";
    public static final String CONV2D = "aten::conv2d";
    public static final String CONV3D = "aten::conv3d";
    public static final String CONV_TRANSPOSE3D_INPUT = "aten::conv_transpose3d.input";
    public static final String MAX_POOL1D = "aten::max_pool1d";
    public static final String AVG_POOL1D = "aten::avg_pool1d";
    public static final String ADAPTIVE_MAX_POOL1D = "aten::adaptive_max_pool1d";
    public static final String MAX_POOL2D = "aten::max_pool2d";
    public static final String AVG_POOL2D = "aten::avg_pool2d";
    public static final String ADAPTIVE_MAX_POOL2D = "aten::adaptive_max_pool2d";
    public static final String MAX_POOL3D = "aten::max_pool3d";
    public static final String AVG_POOL3D = "aten::avg_pool3d";
    public static final String ADAPTIVE_MAX_POOL3D = "aten::adaptive_max_pool3d";
    public static final String GRID_SAMPLER = "aten::grid_sampler";
    public static final String AFFINE_GRID_GENERATOR = "aten::affine_grid_generator";
    public static final String IM2COL = "aten::im2col";
    public static final String COL2IM = "aten::col2im";
    public static final String PIXEL_SHUFFLE = "aten::pixel_shuffle";
    public static final String PIXEL_UNSHUFFLE = "aten::pixel_unshuffle";
    public static final String BATCH_NORM = "aten::batch_norm";
    public static final String INSTANCE_NORM = "aten::instance_norm";
    public static final String LAYER_NORM = "aten::layer_norm";
    public static final String GROUP_NORM = "aten::group_norm";
    public static final String FEATURE_DROPOUT = "aten::feature_dropout";
    public static final String ALPHA_DROPOUT = "aten::alpha_dropout";
    public static final String EMBEDDING_BAG = "aten::embedding_bag";
    public static final String BINARY_CROSS_ENTROPY = "aten::binary_cross_entropy";
    public static final String BINARY_CROSS_ENTROPY_WITH_LOGITS = "aten::binary_cross_entropy_with_logits";
    public static final String MSE_LOSS = "aten::mse_loss";
    public static final String L1_LOSS = "aten::l1_loss";
    public static final String SMOOTH_L1_LOSS = "aten::smooth_l1_loss";
    public static final String HUBER_LOSS = "aten::huber_loss";
    public static final String NLL_LOSS = "aten::nll_loss";
    public static final String KL_DIV = "aten::kl_div";
    public static final String HINGE_EMBEDDING_LOSS = "aten::hinge_embedding_loss";
    public static final String MARGIN_RANKING_LOSS = "aten::margin_ranking_loss";
    public static final String TRIPLET_MARGIN_LOSS = "aten::triplet_margin_loss";
    public static final String COSINE_EMBEDDING_LOSS = "aten::cosine_embedding_loss";
    public static final String SOFT_MARGIN_LOSS = "aten::soft_margin_loss";
    public static final String POISSON_NLL_LOSS = "aten::poisson_nll_loss";
    public static final String MULTI_MARGIN_LOSS = "aten::multi_margin_loss";
    public static final String LINALG_SVD = "aten::linalg_svd";
    public static final String LINALG_QR = "aten::linalg_qr";
    public static final String LINALG_CHOLESKY = "aten::linalg_cholesky";
    public static final String LINALG_EIGH = "aten::linalg_eigh";
    public static final String LINALG_EIG = "aten::linalg_eig";
    public static final String LINALG_PINV_ATOL_RTOL_FLOAT = "aten::linalg_pinv.atol_rtol_float";
    public static final String LINALG_DET = "aten::linalg_det";
    public static final String LINALG_SLOGDET = "aten::linalg_slogdet";
    public static final String LINALG_LSTSQ = "aten::linalg_lstsq";
    public static final String LINALG_SOLVE = "aten::linalg_solve";
    public static final String LINALG_MATRIX_NORM_STR_ORD = "aten::linalg_matrix_norm.str_ord";
    public static final String LINALG_MATRIX_NORM = "aten::linalg_matrix_norm";
    public static final String LINALG_MATRIX_POWER = "aten::linalg_matrix_power";
    public static final String LINALG_MATRIX_EXP = "aten::linalg_matrix_exp";
    public static final String LINALG_LU_FACTOR = "aten::linalg_lu_factor";
    public static final String FFT_FFT = "aten::fft_fft";
    public static final String FFT_IFFT = "aten::fft_ifft";
    public static final String FFT_IRFFT = "aten::fft_irfft";
    public static final String FFT_FFT2 = "aten::fft_fft2";
    public static final String FFT_IFFT2 = "aten::fft_ifft2";
    public static final String FFT_FFTN = "aten::fft_fftn";
    public static final String FFT_FFTFREQ = "aten::fft_fftfreq";
    public static final String FFT_FFTSHIFT = "aten::fft_fftshift";
    public static final String RESOLVE_CONJ = "aten::resolve_conj";

    // Operators of the layers.
    public static final String UNFLATTEN_INT = "aten::unflatten.int";
    public static final String PRELU = "aten::prelu";
    public static final String RNN_TANH_INPUT = "aten::rnn_tanh.input";
    public static final String RNN_RELU_INPUT = "aten::rnn_relu.input";
    public static final String RNN_TANH_CELL = "aten::rnn_tanh_cell";
    public static final String GRU_CELL = "aten::gru_cell";
    public static final String LSTM_CELL = "aten::lstm_cell";
    public static final String SOFTPLUS = "aten::softplus";
    public static final String THRESHOLD = "aten::threshold";
    public static final String CELU = "aten::celu";
    public static final String SELU = "aten::selu";
    public static final String HARDTANH = "aten::hardtanh";
    public static final String RRELU = "aten::rrelu";
    public static final String RNN_TANH_DATA = "aten::rnn_tanh.data";
    public static final String RNN_RELU_DATA = "aten::rnn_relu.data";
    public static final String PAD_PACKED_SEQUENCE = "aten::_pad_packed_sequence";
    public static final String AMP_UNSCALE_ = "aten::_amp_foreach_non_finite_check_and_unscale_";
}

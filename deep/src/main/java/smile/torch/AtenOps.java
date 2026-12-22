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
}

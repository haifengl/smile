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
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with SMILE. If not, see <https://www.gnu.org/licenses/>.
 */
package smile.deep.tensor;

import smile.torch.Aten;
import smile.torch.AtenOps;
import smile.util.Tuple2;

/**
 * Linear algebra, as {@code torch.linalg}. The functions record autograd graphs.
 *
 * @author Haifeng Li
 */
public interface Linalg {
    /**
     * A singular value decomposition.
     *
     * @param u the left singular vectors.
     * @param s the singular values.
     * @param vh the right singular vectors, transposed.
     */
    record SVD(Tensor u, Tensor s, Tensor vh) { }

    /**
     * Singular value decomposition {@code a = u diag(s) vh}.
     *
     * @param a a matrix or a batch of matrices.
     * @param fullMatrices whether U and Vh are square.
     * @return the decomposition.
     */
    static SVD svd(Tensor a, boolean fullMatrices) {
        Tensor[] out = Aten.callGrad(AtenOps.LINALG_SVD, a, fullMatrices);
        return new SVD(out[0], out[1], out[2]);
    }

    /**
     * Returns the singular values in decreasing order.
     *
     * @param a a matrix or a batch of matrices.
     * @return the result.
     */
    static Tensor svdvals(Tensor a) {
        return Aten.oneGrad(AtenOps.LINALG_SVDVALS, a);
    }

    /**
     * QR decomposition {@code a = q r}.
     *
     * @param a a matrix or a batch of matrices.
     * @return q and r.
     */
    static Tuple2<Tensor, Tensor> qr(Tensor a) {
        Tensor[] out = Aten.callGrad(AtenOps.LINALG_QR, a, "reduced");
        return new Tuple2<>(out[0], out[1]);
    }

    /**
     * Returns the lower triangular Cholesky factor of a symmetric positive definite matrix.
     *
     * @param a a matrix or a batch of matrices.
     * @return the result.
     */
    static Tensor cholesky(Tensor a) {
        return Aten.oneGrad(AtenOps.LINALG_CHOLESKY, a);
    }

    /**
     * Eigenvalues and eigenvectors of a symmetric matrix, using its lower triangle.
     *
     * @param a a matrix or a batch of matrices.
     * @return the eigenvalues in increasing order and the eigenvectors.
     */
    static Tuple2<Tensor, Tensor> eigh(Tensor a) {
        Tensor[] out = Aten.callGrad(AtenOps.LINALG_EIGH, a);
        return new Tuple2<>(out[0], out[1]);
    }

    /**
     * Eigenvalues and eigenvectors of a square matrix, which are complex.
     *
     * @param a a matrix or a batch of matrices.
     * @return the eigenvalues and the eigenvectors.
     */
    static Tuple2<Tensor, Tensor> eig(Tensor a) {
        Tensor[] out = Aten.callGrad(AtenOps.LINALG_EIG, a);
        return new Tuple2<>(out[0], out[1]);
    }

    /**
     * Returns the inverse.
     *
     * @param a a matrix or a batch of matrices.
     * @return the result.
     */
    static Tensor inv(Tensor a) {
        return Aten.oneGrad(AtenOps.LINALG_INV, a);
    }

    /**
     * Returns the Moore-Penrose pseudoinverse.
     *
     * @param a a matrix or a batch of matrices.
     * @return the result.
     */
    static Tensor pinv(Tensor a) {
        return Aten.oneGrad(AtenOps.LINALG_PINV_ATOL_RTOL_FLOAT, a);
    }

    /**
     * Returns the determinant.
     *
     * @param a a matrix or a batch of matrices.
     * @return the result.
     */
    static Tensor det(Tensor a) {
        return Aten.oneGrad(AtenOps.LINALG_DET, a);
    }

    /**
     * Returns the sign and the logarithm of the absolute value of the determinant.
     *
     * @param a a matrix or a batch of matrices.
     * @return the sign and log|det|.
     */
    static Tuple2<Tensor, Tensor> slogdet(Tensor a) {
        Tensor[] out = Aten.callGrad(AtenOps.LINALG_SLOGDET, a);
        return new Tuple2<>(out[0], out[1]);
    }

    /**
     * Returns the least squares solution of {@code a x = b}.
     *
     * @param a a matrix or a batch of matrices.
     * @param b the right hand sides.
     * @return the result.
     */
    static Tensor lstsq(Tensor a, Tensor b) {
        Tensor[] out = Aten.callGrad(AtenOps.LINALG_LSTSQ, a, b);
        for (int i = 1; i < out.length; i++) out[i].close();
        return out[0];
    }

    /**
     * Solves the square system {@code a x = b}.
     *
     * @param a a matrix or a batch of matrices.
     * @param b the right hand sides.
     * @return the result.
     */
    static Tensor solve(Tensor a, Tensor b) {
        return Aten.oneGrad(AtenOps.LINALG_SOLVE, a, b);
    }

    /**
     * Returns the Frobenius norm of each matrix.
     *
     * @param a a matrix or a batch of matrices.
     * @return the result.
     */
    static Tensor matrixNorm(Tensor a) {
        return Aten.oneGrad(AtenOps.LINALG_MATRIX_NORM_STR_ORD, a, "fro");
    }

    /**
     * Returns a matrix norm of order 1, -1, 2, -2, inf or -inf.
     *
     * @param a a matrix or a batch of matrices.
     * @param ord the order.
     * @return the result.
     */
    static Tensor matrixNorm(Tensor a, double ord) {
        return Aten.oneGrad(AtenOps.LINALG_MATRIX_NORM, a, ord);
    }

    /**
     * Returns the p-norm of the vectors along a dimension.
     *
     * @param x the tensor.
     * @param p the order.
     * @param dim the dimension.
     * @param keepDim whether to keep it.
     * @return the result.
     */
    static Tensor vectorNorm(Tensor x, double p, int dim, boolean keepDim) {
        return x.norm(p, dim, keepDim);
    }

    /**
     * Raises a square matrix to an integer power.
     *
     * @param a a matrix or a batch of matrices.
     * @param n the exponent.
     * @return the result.
     */
    static Tensor matrixPower(Tensor a, int n) {
        return Aten.oneGrad(AtenOps.LINALG_MATRIX_POWER, a, n);
    }

    /**
     * Returns the matrix exponential.
     *
     * @param a a matrix or a batch of matrices.
     * @return the result.
     */
    static Tensor matrixExp(Tensor a) {
        return Aten.oneGrad(AtenOps.LINALG_MATRIX_EXP, a);
    }

    /**
     * LU decomposition with partial pivoting, packed.
     *
     * @param a a matrix or a batch of matrices.
     * @return the packed factors and the pivots.
     */
    static Tuple2<Tensor, Tensor> luFactor(Tensor a) {
        Tensor[] out = Aten.callGrad(AtenOps.LINALG_LU_FACTOR, a);
        return new Tuple2<>(out[0], out[1]);
    }
}

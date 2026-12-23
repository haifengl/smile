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

/**
 * Fourier transforms, as {@code torch.fft}. The functions record autograd graphs.
 *
 * @author Haifeng Li
 */
public interface Fft {
    /**
     * Discrete Fourier transform.
     *
     * @param x the signal.
     * @param n the length to truncate or zero pad to.
     * @param dim the dimension.
     * @return the result.
     */
    static Tensor fft(Tensor x, long n, int dim) {
        return Aten.oneGrad(AtenOps.FFT_FFT, x, n, dim);
    }

    /**
     * Discrete Fourier transform. Along the last dimension.
     *
     * @param x the signal.
     * @return the result.
     */
    static Tensor fft(Tensor x) {
        return Aten.oneGrad(AtenOps.FFT_FFT, x);
    }

    /**
     * Inverse Fourier transform.
     *
     * @param x the signal.
     * @param n the length to truncate or zero pad to.
     * @param dim the dimension.
     * @return the result.
     */
    static Tensor ifft(Tensor x, long n, int dim) {
        return Aten.oneGrad(AtenOps.FFT_IFFT, x, n, dim);
    }

    /**
     * Inverse Fourier transform. Along the last dimension.
     *
     * @param x the signal.
     * @return the result.
     */
    static Tensor ifft(Tensor x) {
        return Aten.oneGrad(AtenOps.FFT_IFFT, x);
    }

    /**
     * Transform of a real signal: the non-negative frequencies.
     *
     * @param x the signal.
     * @param n the length to truncate or zero pad to.
     * @param dim the dimension.
     * @return the result.
     */
    static Tensor rfft(Tensor x, long n, int dim) {
        return Aten.oneGrad(AtenOps.FFT_RFFT, x, n, dim);
    }

    /**
     * Transform of a real signal: the non-negative frequencies. Along the last dimension.
     *
     * @param x the signal.
     * @return the result.
     */
    static Tensor rfft(Tensor x) {
        return Aten.oneGrad(AtenOps.FFT_RFFT, x);
    }

    /**
     * Inverse of rfft, a real signal.
     *
     * @param x the signal.
     * @param n the length to truncate or zero pad to.
     * @param dim the dimension.
     * @return the result.
     */
    static Tensor irfft(Tensor x, long n, int dim) {
        return Aten.oneGrad(AtenOps.FFT_IRFFT, x, n, dim);
    }

    /**
     * Inverse of rfft, a real signal. Along the last dimension.
     *
     * @param x the signal.
     * @return the result.
     */
    static Tensor irfft(Tensor x) {
        return Aten.oneGrad(AtenOps.FFT_IRFFT, x);
    }

    /**
     * Two dimensional transform of the last two dimensions.
     *
     * @param x the signal.
     * @return the result.
     */
    static Tensor fft2(Tensor x) {
        return Aten.oneGrad(AtenOps.FFT_FFT2, x);
    }

    /**
     * Inverse two dimensional transform of the last two dimensions.
     *
     * @param x the signal.
     * @return the result.
     */
    static Tensor ifft2(Tensor x) {
        return Aten.oneGrad(AtenOps.FFT_IFFT2, x);
    }

    /**
     * Transform over all dimensions.
     *
     * @param x the signal.
     * @return the result.
     */
    static Tensor fftn(Tensor x) {
        return Aten.oneGrad(AtenOps.FFT_FFTN, x);
    }

    /**
     * Returns the sample frequencies of {@code fft}.
     *
     * @param n the length.
     * @param spacing the spacing of the samples.
     * @return the result.
     */
    static Tensor fftfreq(long n, double spacing) {
        return Aten.oneGrad(AtenOps.FFT_FFTFREQ, n, spacing);
    }

    /**
     * Moves the zero frequency to the center.
     *
     * @param x a spectrum.
     * @return the result.
     */
    static Tensor fftshift(Tensor x) {
        return Aten.oneGrad(AtenOps.FFT_FFTSHIFT, x);
    }
}

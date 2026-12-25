/*
 * Copyright (c) 2010-2026 Haifeng Li. All rights reserved.
 *
 * SMILE is free software: you can redistribute it and/or modify it
 * under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * SMILE is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with SMILE. If not, see <https://www.gnu.org/licenses/>.
 */
package smile.asr.audio;

import smile.deep.tensor.Device;
import smile.deep.tensor.Tensor;
import smile.util.AutoScope;

/**
 * The log-mel spectrogram of one 30 second window of 16 kHz audio, as Whisper
 * computes it: a Hann-windowed STFT of 400 samples with a hop of 160, a Slaney
 * mel filter bank up to 8 kHz, {@code log10}, a floor of 8 below the maximum of
 * the window, and the scaling {@code (x + 4) / 4}.
 * <p>
 * The STFT is a matrix product of the frames with a fixed DFT basis.
 *
 * @author Haifeng Li
 */
public class LogMelSpectrogram implements AutoCloseable {
    /** The sampling rate of the input. */
    public static final int SAMPLE_RATE = 16000;
    /** The number of samples in a window. */
    public static final int WINDOW_SAMPLES = 30 * SAMPLE_RATE;
    private static final int N_FFT = 400;
    private static final int HOP = 160;
    private static final int BINS = N_FFT / 2 + 1;
    /** The number of frames of a window. */
    public static final int FRAMES = WINDOW_SAMPLES / HOP;

    private final Device device;
    private final int melBins;
    private final Tensor hann;
    private final Tensor cos;
    private final Tensor sin;
    private final Tensor filters;

    /**
     * Constructor.
     *
     * @param melBins the number of mel bins, 80 or 128 for Whisper.
     * @param device the device to compute on.
     */
    public LogMelSpectrogram(int melBins, Device device) {
        this.melBins = melBins;
        this.device = device;

        float[] window = new float[N_FFT];
        for (int n = 0; n < N_FFT; n++) {
            window[n] = (float) (0.5 - 0.5 * Math.cos(2 * Math.PI * n / N_FFT));
        }
        float[] cosines = new float[N_FFT * BINS];
        float[] sines = new float[N_FFT * BINS];
        for (int n = 0; n < N_FFT; n++) {
            for (int k = 0; k < BINS; k++) {
                double angle = 2 * Math.PI * (k * n % N_FFT) / N_FFT;
                cosines[n * BINS + k] = (float) Math.cos(angle);
                sines[n * BINS + k] = (float) Math.sin(angle);
            }
        }

        hann = keep(Tensor.of(window, N_FFT));
        cos = keep(Tensor.of(cosines, N_FFT, BINS));
        sin = keep(Tensor.of(sines, N_FFT, BINS));
        filters = keep(Tensor.of(melFilters(melBins), BINS, melBins));
    }

    /** Moves a constant to the device and takes it out of any scope of the caller. */
    private Tensor keep(Tensor tensor) {
        Tensor moved = tensor.to(device);
        if (moved != tensor) {
            tensor.close();
        }
        moved.detachFromScopes();
        return moved;
    }

    /**
     * Computes the features of the window that starts at {@code offset}. Audio
     * that is shorter than the window is padded with silence.
     *
     * @param pcm mono samples at 16 kHz.
     * @param offset the first sample of the window.
     * @return the features of shape {@code [melBins, 3000]}. The caller owns it.
     */
    public Tensor apply(float[] pcm, int offset) {
        if (offset < 0 || offset > pcm.length) {
            throw new IllegalArgumentException("Invalid window offset: " + offset);
        }
        // Frames are centered on their sample, so both ends are extended by reflection.
        int pad = N_FFT / 2;
        float[] samples = new float[WINDOW_SAMPLES + 2 * pad];
        System.arraycopy(pcm, offset, samples, pad, Math.min(WINDOW_SAMPLES, pcm.length - offset));
        for (int i = 1; i <= pad; i++) {
            samples[pad - i] = samples[pad + i];
            samples[pad + WINDOW_SAMPLES - 1 + i] = samples[pad + WINDOW_SAMPLES - 1 - i];
        }

        AutoScope scope = new AutoScope();
        Tensor.push(scope);
        try {
            Tensor frames = Tensor.of(samples, samples.length).to(device)
                    .unfold(0, N_FFT, HOP)
                    .narrow(0, 0, FRAMES)
                    .mul(hann);
            Tensor power = frames.matmul(cos).square().add(frames.matmul(sin).square());
            Tensor log = power.matmul(filters).clamp(1e-10, Float.MAX_VALUE).log10();
            // Flattened first: Tensor.max() reduces the first dimension only.
            double floor = log.reshape((long) FRAMES * melBins).max().to(Device.CPU()).floatArray()[0] - 8.0;
            Tensor features = log.clamp(floor, Float.MAX_VALUE).add(4.0).div(4.0)
                    .transpose(0, 1).contiguous();
            features.promoteToParent();
            return features;
        } finally {
            Tensor.pop();
        }
    }

    /**
     * Returns the number of mel bins.
     *
     * @return the number of mel bins.
     */
    public int melBins() {
        return melBins;
    }

    /** The Slaney-normalized mel filter bank, row-major {@code [BINS, melBins]}. */
    static float[] melFilters(int melBins) {
        double[] edges = new double[melBins + 2];
        double max = hzToMel(SAMPLE_RATE / 2.0);
        for (int i = 0; i < edges.length; i++) {
            edges[i] = melToHz(max * i / (melBins + 1));
        }
        float[] weights = new float[BINS * melBins];
        for (int k = 0; k < BINS; k++) {
            double frequency = k * (double) SAMPLE_RATE / N_FFT;
            for (int i = 0; i < melBins; i++) {
                double rising = (frequency - edges[i]) / (edges[i + 1] - edges[i]);
                double falling = (edges[i + 2] - frequency) / (edges[i + 2] - edges[i + 1]);
                double weight = Math.max(0, Math.min(rising, falling));
                weights[k * melBins + i] = (float) (weight * 2 / (edges[i + 2] - edges[i]));
            }
        }
        return weights;
    }

    private static double hzToMel(double hz) {
        return hz < 1000 ? 3 * hz / 200 : 15 + Math.log(hz / 1000) * 27 / Math.log(6.4);
    }

    private static double melToHz(double mel) {
        return mel < 15 ? 200 * mel / 3 : 1000 * Math.exp((mel - 15) * Math.log(6.4) / 27);
    }

    @Override
    public void close() {
        hann.close();
        cos.close();
        sin.close();
        filters.close();
    }
}

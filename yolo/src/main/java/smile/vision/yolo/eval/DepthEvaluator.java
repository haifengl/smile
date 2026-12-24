/*
 * Copyright (c) 2010-2026 Haifeng Li. All rights reserved.
 *
 * SMILE YOLO is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 *
 * SMILE YOLO is distributed in the hope that it will be useful, but
 * WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the GNU
 * Affero General Public License for more details.
 *
 * You should have received a copy of the GNU Affero General Public
 * License along with SMILE YOLO. If not, see
 * <https://www.gnu.org/licenses/>.
 */
package smile.vision.yolo.eval;

import java.util.Arrays;
import smile.vision.yolo.result.DepthResult;

/**
 * The usual errors of depth estimation, averaged over images. The ground truth
 * is the depth of every pixel; pixels without a positive value are skipped.
 */
public final class DepthEvaluator implements YoloEvaluator<DepthResult, float[], DepthEvaluator.Metrics> {
    /**
     * The metrics.
     * @param absRel the mean of |p - t| / t.
     * @param sqRel the mean of (p - t)^2 / t.
     * @param rmse the root mean squared error.
     * @param rmseLog the root mean squared error of the logarithms.
     * @param delta1 the fraction of pixels with max(p/t, t/p) below 1.25.
     * @param delta2 the fraction below 1.25^2.
     * @param delta3 the fraction below 1.25^3.
     */
    public record Metrics(double absRel, double sqRel, double rmse, double rmseLog,
                          double delta1, double delta2, double delta3) {
    }

    private final boolean medianScaling;
    private final double[] sums = new double[7];
    private int images;

    /**
     * Constructor.
     * @param medianScaling whether to scale each prediction to the median of the
     *                      ground truth first, for models of relative depth.
     */
    public DepthEvaluator(boolean medianScaling) {
        this.medianScaling = medianScaling;
    }

    @Override
    public void add(DepthResult prediction, float[] truth) {
        float[] p = prediction.depthMap();
        if (p.length != truth.length) throw new IllegalArgumentException("The maps differ in size");
        double scale = 1;
        if (medianScaling) {
            double[] a = new double[p.length], b = new double[p.length];
            int n = 0;
            for (int i = 0; i < p.length; i++) {
                if (truth[i] > 0) {
                    a[n] = p[i];
                    b[n++] = truth[i];
                }
            }
            if (n > 0) scale = median(b, n) / median(a, n);
        }
        double[] image = new double[7];
        int n = 0;
        for (int i = 0; i < p.length; i++) {
            double t = truth[i];
            if (!(t > 0)) continue;
            double v = Math.max(p[i] * scale, 1e-6);
            double d = v - t, log = Math.log(v) - Math.log(t), ratio = Math.max(v / t, t / v);
            image[0] += Math.abs(d) / t;
            image[1] += d * d / t;
            image[2] += d * d;
            image[3] += log * log;
            if (ratio < 1.25) image[4]++;
            if (ratio < 1.5625) image[5]++;
            if (ratio < 1.953125) image[6]++;
            n++;
        }
        if (n == 0) return;
        for (int i = 0; i < 7; i++) image[i] /= n;
        image[2] = Math.sqrt(image[2]);
        image[3] = Math.sqrt(image[3]);
        for (int i = 0; i < 7; i++) sums[i] += image[i];
        images++;
    }

    private static double median(double[] values, int n) {
        Arrays.sort(values, 0, n);
        return (values[(n - 1) / 2] + values[n / 2]) / 2;
    }

    @Override
    public Metrics compute() {
        int n = Math.max(1, images);
        return new Metrics(sums[0] / n, sums[1] / n, sums[2] / n, sums[3] / n, sums[4] / n, sums[5] / n, sums[6] / n);
    }

    @Override
    public void reset() {
        Arrays.fill(sums, 0);
        images = 0;
    }
}

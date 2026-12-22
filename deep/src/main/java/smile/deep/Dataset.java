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
package smile.deep;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.stream.LongStream;
import smile.data.DataFrame;
import smile.data.formula.Formula;
import smile.deep.data.BatchDataset;
import smile.deep.data.DataLoader;
import smile.deep.tensor.Tensor;
import smile.math.MathEx;

/**
 * A dataset consists of data and an associated target (label)
 * and can be iterated in mini-batches.
 *
 * @author Haifeng Li
 */
public interface Dataset extends BatchDataset<SampleBatch> {
    /**
     * Returns the dataset view of a data loader.
     *
     * @param loader the data loader.
     * @return the dataset.
     */
    static Dataset of(DataLoader<?, SampleBatch> loader) {
        return new DatasetImpl(loader);
    }

    /**
     * Creates a dataset of tensors, whose first dimension indexes the samples.
     * The samples are shuffled anew in each epoch; {@code MathEx.setSeed}
     * before this call makes the order reproducible. The dataset takes the
     * ownership of the tensors and implements {@code Resumable}.
     *
     * @param data the data.
     * @param target the target.
     * @param batch the mini-batch size.
     * @return the dataset.
     */
    static Dataset of(Tensor data, Tensor target, int batch) {
        return of(data, target, batch, true);
    }

    /**
     * Creates a dataset of tensors, whose first dimension indexes the samples.
     * The dataset takes the ownership of the tensors.
     *
     * @param data the data.
     * @param target the target.
     * @param batch the mini-batch size.
     * @param shuffle whether to shuffle the samples anew in each epoch, or to
     *                keep their order, e.g. for evaluation.
     * @return the dataset.
     */
    static Dataset of(Tensor data, Tensor target, int batch, boolean shuffle) {
        var source = new TensorSource(data, target);
        var builder = DataLoader.builder(source, source::collate).batchSize(batch);
        if (shuffle) builder.shuffle(MathEx.randomLong());
        return of(builder.build());
    }

    /**
     * Creates a dataset of numeric arrays.
     * @param data the data.
     * @param target the target.
     * @param batch the mini-batch size.
     * @return the dataset.
     */
    static Dataset of(float[][] data, int[] target, int batch) {
        check(data.length, target.length, batch);
        return of(matrix(data), Tensor.of(LongStream.range(0, target.length).map(i -> target[(int) i]).toArray(), target.length), batch);
    }

    /**
     * Creates a dataset of numeric arrays.
     * @param data the data.
     * @param target the target.
     * @param batch the mini-batch size.
     * @return the dataset.
     */
    static Dataset of(float[][] data, float[] target, int batch) {
        check(data.length, target.length, batch);
        return of(matrix(data), Tensor.of(target, target.length), batch);
    }

    /**
     * Creates a dataset of numeric arrays.
     * @param data the data.
     * @param target the target.
     * @param batch the mini-batch size.
     * @return the dataset.
     */
    static Dataset of(double[][] data, int[] target, int batch) {
        check(data.length, target.length, batch);
        return of(matrix(data), Tensor.of(LongStream.range(0, target.length).map(i -> target[(int) i]).toArray(), target.length), batch);
    }

    /**
     * Creates a dataset of numeric arrays.
     * @param data the data.
     * @param target the target.
     * @param batch the mini-batch size.
     * @return the dataset.
     */
    static Dataset of(double[][] data, double[] target, int batch) {
        check(data.length, target.length, batch);
        return of(matrix(data), Tensor.of(target, target.length), batch);
    }

    /**
     * Returns a dataset.
     * @param formula a symbolic description of the model to be fitted.
     * @param df the data frame of the explanatory and response variables.
     * @param batch the mini-batch size.
     * @return the dataset.
     */
    static Dataset of(Formula formula, DataFrame df, int batch) {
        final double[][] x = formula.x(df).toArray();
        final var y = formula.y(df);
        if (y.field().dtype().isIntegral()) {
            return of(x, y.toIntArray(), batch);
        } else {
            return of(x, y.toDoubleArray(), batch);
        }
    }

    /**
     * MNIST contains 70,000 images of handwritten digits: 60,000 for
     * training and 10,000 for testing. The images are grayscale,
     * 28x28 pixels, and centered.
     *
     * <p>The images and labels are read directly from the standard
     * uncompressed IDX files (e.g. {@code train-images-idx3-ubyte}) found in
     * {@code path}. Pixel values are scaled to {@code [0, 1]} and the data
     * tensor has shape {@code [N, 1, 28, 28]}.
     *
     * @param path the data folder path.
     * @param trainMode load training or test data.
     * @param batch the mini-batch size.
     * @return the MNIST dataset.
     */
    static Dataset mnist(String path, boolean trainMode, int batch) {
        String prefix = trainMode ? "train" : "t10k";
        try {
            float[] images = readImages(Path.of(path, prefix + "-images-idx3-ubyte"));
            long[] labels = readLabels(Path.of(path, prefix + "-labels-idx1-ubyte"));
            int n = labels.length;
            Tensor data = Tensor.of(images, n, 1, 28, 28);
            Tensor target = Tensor.of(labels, n);
            return of(data, target, batch);
        } catch (IOException ex) {
            throw new UncheckedIOException("Failed to load MNIST data from " + path, ex);
        }
    }

    /** Validates the arguments before any tensor is allocated. */
    private static void check(int samples, int targets, int batch) {
        if (samples == 0) throw new IllegalArgumentException("data must not be empty");
        if (samples != targets) throw new IllegalArgumentException("data has " + samples + " samples but target has " + targets);
        if (batch <= 0) throw new IllegalArgumentException("batch size must be positive: " + batch);
    }

    /** Returns the float tensor of a matrix. */
    private static Tensor matrix(float[][] data) {
        int n = data.length;
        int p = data[0].length;
        float[] x = new float[n * p];
        for (int i = 0; i < n; i++) {
            System.arraycopy(data[i], 0, x, i * p, p);
        }
        return Tensor.of(x, n, p);
    }

    /** Returns the float tensor of a matrix. */
    private static Tensor matrix(double[][] data) {
        int n = data.length;
        int p = data[0].length;
        float[] x = new float[n * p];
        for (int i = 0; i < n; i++) {
            for (int j = 0; j < p; j++) {
                x[i * p + j] = (float) data[i][j];
            }
        }
        return Tensor.of(x, n, p);
    }

    /** Reads an IDX3 image file into a flat float array scaled to [0, 1]. */
    private static float[] readImages(Path file) throws IOException {
        try (var in = new DataInputStream(new BufferedInputStream(Files.newInputStream(file)))) {
            in.readInt();                 // magic number (0x00000803)
            int count = in.readInt();
            int rows = in.readInt();
            int cols = in.readInt();
            byte[] bytes = in.readNBytes(count * rows * cols);
            float[] images = new float[bytes.length];
            for (int i = 0; i < bytes.length; i++) {
                images[i] = (bytes[i] & 0xFF) / 255.0f;
            }
            return images;
        }
    }

    /** Reads an IDX1 label file into a long array. */
    private static long[] readLabels(Path file) throws IOException {
        try (var in = new DataInputStream(new BufferedInputStream(Files.newInputStream(file)))) {
            in.readInt();                 // magic number (0x00000801)
            int count = in.readInt();
            byte[] bytes = in.readNBytes(count);
            long[] labels = new long[count];
            for (int i = 0; i < count; i++) {
                labels[i] = bytes[i] & 0xFF;
            }
            return labels;
        }
    }
}

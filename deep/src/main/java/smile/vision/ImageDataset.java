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
package smile.vision;

import java.awt.image.BufferedImage;
import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Objects;
import java.util.function.ToIntFunction;
import javax.imageio.ImageIO;
import smile.deep.Dataset;
import smile.deep.SampleBatch;
import smile.deep.data.DataLoader;
import smile.deep.data.DataLoaderState;
import smile.deep.data.Resumable;
import smile.deep.data.SampleSource;
import smile.deep.tensor.Tensor;
import smile.math.MathEx;
import smile.vision.transform.Transform;

/**
 * Each of these directories should contain one subdirectory for each class
 * in the dataset. The subdirectories are named after the corresponding
 * class and contain all the images for that class. Ensure that each image
 * file is named uniquely and stored in a common format such as JPEG or PNG.
 *
 * <p>Images are read and transformed by background threads, and shuffled anew
 * in each epoch; {@code MathEx.setSeed} before the construction makes the order
 * reproducible. Training can resume mid-epoch with {@link #state}.
 *
 * @author Haifeng Li
 */
public class ImageDataset implements Dataset, Resumable {
    record ImageFile(File file, String label) { }
    /** A decoded image and its class. */
    private record Example(BufferedImage image, long target) { }

    private final List<ImageFile> samples;
    private final int batch;
    private final Transform transform;
    private final ToIntFunction<String> targetTransform;
    private final int numWorkers;
    private final DataLoader<Example, SampleBatch> loader;

    /**
     * Constructor.
     * @param root the root directory of image dataset.
     * @param batch the mini-batch size.
     * @param transform the transformation from image to tensor.
     * @param targetTransform the transform from image label to class index.
     * @throws IOException if the root directory doesn't exist or doesn't have images.
     */
    public ImageDataset(String root, int batch, Transform transform, ToIntFunction<String> targetTransform) throws IOException {
        this(root, batch, transform, targetTransform, 1);
    }

    /**
     * Constructor.
     * @param root the root directory of image dataset.
     * @param batch the mini-batch size.
     * @param transform the transformation from image to tensor.
     * @param targetTransform the transform from image label to class index.
     * @param numWorkers the number of threads that load batches, or 0 to load on
     *                   the calling thread. With more than one, the transforms
     *                   must be thread-safe.
     * @throws IOException if the root directory doesn't exist or doesn't have images.
     */
    public ImageDataset(String root, int batch, Transform transform, ToIntFunction<String> targetTransform,
                        int numWorkers) throws IOException {
        this(scan(root), batch, transform, targetTransform, numWorkers);
    }

    /**
     * Constructor.
     * @param images the list of image files. The folder name of an image file
     *               will be used as the class label.
     * @param batch the mini-batch size.
     * @param transform the transformation from image to tensor.
     * @param targetTransform the transform from image label to class index.
     */
    public ImageDataset(ArrayList<Path> images, int batch, Transform transform, ToIntFunction<String> targetTransform) {
        this(images.stream()
                .map(image -> new ImageFile(image.toFile(), image.getParent().getFileName().toString()))
                .toList(), batch, transform, targetTransform, 1);
    }

    private ImageDataset(List<ImageFile> samples, int batch, Transform transform,
                         ToIntFunction<String> targetTransform, int numWorkers) {
        this.samples = samples;
        this.batch = batch;
        this.transform = transform;
        this.targetTransform = targetTransform;
        this.numWorkers = numWorkers;
        SampleSource<Example> source = new SampleSource<>() {
            @Override
            public long size() {
                return samples.size();
            }

            @Override
            public Example get(long index) {
                return read(samples.get(Math.toIntExact(index)));
            }
        };
        this.loader = DataLoader.builder(source, this::collate)
                .batchSize(batch)
                .shuffle(MathEx.randomLong())
                .numWorkers(numWorkers)
                .pinMemory(true)
                .build();
    }

    /** Returns the image files under the class directories, in a stable order. */
    private static List<ImageFile> scan(String root) throws IOException {
        File dir = new File(root);
        if (!dir.exists()) {
            throw new IOException("Dataset root directory doesn't exist: " + root);
        }

        List<ImageFile> samples = new ArrayList<>();
        // Sorted, as a resumed epoch must see the files under the same indices.
        for (var child : sorted(dir)) {
            if (child.isDirectory()) {
                String label = child.getName();
                for (var image : sorted(child)) {
                    String name = image.getName().toLowerCase();
                    if (image.isFile() && (name.endsWith(".jpg") || name.endsWith(".jpeg") || name.endsWith(".png"))) {
                        samples.add(new ImageFile(image, label));
                    }
                }
            }
        }

        if (samples.isEmpty()) {
            throw new IOException("No JPEG or PNG images found in " + root);
        }
        return samples;
    }

    private static File[] sorted(File directory) {
        File[] files = Objects.requireNonNull(directory.listFiles());
        java.util.Arrays.sort(files);
        return files;
    }

    /**
     * Returns a random sample of the dataset with the given size.
     * The sample shares the same image files and transforms with
     * the original dataset. The sample is useful for quick testing
     * or debugging on a smaller subset of the data.
     * @param size the sample size.
     * @return a random sample of the dataset with the given size.
     */
    public ImageDataset sample(int size) {
        if (size >= samples.size()) {
            throw new IllegalArgumentException("Sample size is greater than data size: " + size + " > " + samples.size());
        }

        var index = MathEx.permutate(samples.size());
        List<ImageFile> subset = new ArrayList<>(size);
        for (int i = 0; i < size; i++) {
            subset.add(samples.get(index[i]));
        }
        return new ImageDataset(subset, batch, transform, targetTransform, numWorkers);
    }

    private Example read(ImageFile sample) {
        try {
            BufferedImage image = ImageIO.read(sample.file);
            if (image == null) {
                throw new IOException("Unsupported or unreadable image: " + sample.file);
            }
            return new Example(image, targetTransform.applyAsInt(sample.label));
        } catch (IOException ex) {
            throw new UncheckedIOException("Failed to read " + sample.file, ex);
        }
    }

    private SampleBatch collate(List<Example> examples) {
        int n = examples.size();
        long[] target = new long[n];
        BufferedImage[] images = new BufferedImage[n];
        for (int i = 0; i < n; i++) {
            images[i] = examples.get(i).image;
            target[i] = examples.get(i).target;
        }
        Tensor data = transform.forward(images);
        try {
            return new SampleBatch(data, Tensor.of(target, n));
        } catch (RuntimeException ex) {
            data.close();
            throw ex;
        }
    }

    @Override
    public void close() {
        loader.close();
    }

    @Override
    public long size() {
        return samples.size();
    }

    @Override
    public Iterator<SampleBatch> iterator() {
        return loader.iterator();
    }

    @Override
    public DataLoaderState state() {
        return loader.state();
    }

    @Override
    public void restore(DataLoaderState state) {
        loader.restore(state);
    }
}

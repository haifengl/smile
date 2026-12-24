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
package smile.vision.yolo;

import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import javax.imageio.ImageIO;
import smile.vision.yolo.backend.RawOutputs;
import smile.vision.yolo.backend.YoloBackend;
import smile.vision.yolo.postprocess.TaskPostprocessor;
import smile.vision.yolo.preprocess.PreprocessedBatch;
import smile.vision.yolo.preprocess.YoloPreprocessor;
import smile.vision.yolo.result.InferenceTiming;
import smile.vision.yolo.result.YoloResult;

/**
 * A loaded YOLO model.
 * @param <R> the result type.
 */
public abstract sealed class YoloModel<R extends YoloResult> implements AutoCloseable
        permits YoloDetector, YoloSegmenter, YoloClassifier, YoloPoseEstimator,
                YoloObbDetector, YoloSemanticSegmenter, YoloDepthEstimator {
    private final YoloBackend backend;
    private final YoloConfig config;
    private final TaskPostprocessor<R> postprocessor;

    YoloModel(YoloTask task, YoloBackend backend, YoloConfig config, TaskPostprocessor<R> postprocessor) {
        if (backend.metadata().task() != task) {
            throw new IllegalArgumentException("Not a " + task + " model: " + backend.metadata().task());
        }
        this.backend = backend;
        this.config = config;
        this.postprocessor = postprocessor;
    }

    /**
     * Returns the task.
     * @return the task.
     */
    public YoloTask task() {
        return backend.metadata().task();
    }

    /**
     * Returns the description of the model.
     * @return the metadata.
     */
    public YoloMetadata metadata() {
        return backend.metadata();
    }

    /**
     * Returns the options.
     * @return the options.
     */
    public YoloConfig config() {
        return config;
    }

    /**
     * Returns the runtime.
     * @return the type.
     */
    public BackendType backendType() {
        return backend.type();
    }

    /**
     * Runs the model on an image.
     * @param image the image.
     * @return the result.
     */
    public R predict(BufferedImage image) {
        return predict(List.of(image)).getFirst();
    }

    /**
     * Runs the model on an image file.
     * @param path the file.
     * @return the result.
     * @throws IOException if the image cannot be read.
     */
    public R predict(Path path) throws IOException {
        try (var in = Files.newInputStream(path)) {
            BufferedImage image = ImageIO.read(in);
            if (image == null) throw new IOException("Unsupported image format: " + path);
            return predict(image);
        }
    }

    /**
     * Runs the model on a batch of images.
     * @param images the images.
     * @return one result per image.
     */
    public List<R> predict(List<BufferedImage> images) {
        if (images.isEmpty()) return List.of();
        var metadata = backend.metadata();
        long start = System.nanoTime();
        int height = metadata.inputHeight(), width = metadata.inputWidth();
        PreprocessedBatch batch = switch (metadata.task()) {
            case CLASSIFY -> YoloPreprocessor.centerCrop(images, height, width);
            case DEPTH -> YoloPreprocessor.stretch(images, height, width);
            default -> YoloPreprocessor.letterbox(images, height, width);
        };
        long preprocessed = System.nanoTime();
        RawOutputs outputs = backend.infer(batch);
        long inferred = System.nanoTime();
        var results = new ArrayList<R>(images.size());
        for (int i = 0; i < images.size(); i++) {
            var timing = new InferenceTiming(preprocessed - start, inferred - preprocessed, System.nanoTime() - inferred);
            results.add(postprocessor.decode(outputs, i, batch.transforms().get(i), timing));
        }
        return results;
    }

    @Override
    public void close() {
        backend.close();
    }
}

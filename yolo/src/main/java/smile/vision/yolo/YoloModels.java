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

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.function.BiFunction;
import smile.vision.yolo.backend.OnnxYoloBackend;
import smile.vision.yolo.backend.TorchYoloBackend;
import smile.vision.yolo.backend.YoloBackend;
import smile.vision.yolo.result.YoloResult;

/** Loads YOLO models from local files. */
public final class YoloModels {
    private YoloModels() {
    }

    /**
     * Loads a model of task DETECT.
     * @param path the model file.
     * @return the model.
     */
    public static YoloDetector detect(Path path) {
        return detect(path, YoloConfig.defaults());
    }

    /**
     * Loads a model of task DETECT.
     * @param path the model file.
     * @param config the options.
     * @return the model.
     */
    public static YoloDetector detect(Path path, YoloConfig config) {
        return open(path, config, YoloTask.DETECT, YoloDetector::new);
    }

    /**
     * Loads a model of task SEGMENT.
     * @param path the model file.
     * @return the model.
     */
    public static YoloSegmenter segment(Path path) {
        return segment(path, YoloConfig.defaults());
    }

    /**
     * Loads a model of task SEGMENT.
     * @param path the model file.
     * @param config the options.
     * @return the model.
     */
    public static YoloSegmenter segment(Path path, YoloConfig config) {
        return open(path, config, YoloTask.SEGMENT, YoloSegmenter::new);
    }

    /**
     * Loads a model of task CLASSIFY.
     * @param path the model file.
     * @return the model.
     */
    public static YoloClassifier classify(Path path) {
        return classify(path, YoloConfig.defaults());
    }

    /**
     * Loads a model of task CLASSIFY.
     * @param path the model file.
     * @param config the options.
     * @return the model.
     */
    public static YoloClassifier classify(Path path, YoloConfig config) {
        return open(path, config, YoloTask.CLASSIFY, YoloClassifier::new);
    }

    /**
     * Loads a model of task POSE.
     * @param path the model file.
     * @return the model.
     */
    public static YoloPoseEstimator pose(Path path) {
        return pose(path, YoloConfig.defaults());
    }

    /**
     * Loads a model of task POSE.
     * @param path the model file.
     * @param config the options.
     * @return the model.
     */
    public static YoloPoseEstimator pose(Path path, YoloConfig config) {
        return open(path, config, YoloTask.POSE, YoloPoseEstimator::new);
    }

    /**
     * Loads a model of task OBB.
     * @param path the model file.
     * @return the model.
     */
    public static YoloObbDetector obb(Path path) {
        return obb(path, YoloConfig.defaults());
    }

    /**
     * Loads a model of task OBB.
     * @param path the model file.
     * @param config the options.
     * @return the model.
     */
    public static YoloObbDetector obb(Path path, YoloConfig config) {
        return open(path, config, YoloTask.OBB, YoloObbDetector::new);
    }

    /**
     * Loads a model of task SEMANTIC.
     * @param path the model file.
     * @return the model.
     */
    public static YoloSemanticSegmenter semantic(Path path) {
        return semantic(path, YoloConfig.defaults());
    }

    /**
     * Loads a model of task SEMANTIC.
     * @param path the model file.
     * @param config the options.
     * @return the model.
     */
    public static YoloSemanticSegmenter semantic(Path path, YoloConfig config) {
        return open(path, config, YoloTask.SEMANTIC, YoloSemanticSegmenter::new);
    }

    /**
     * Loads a model of task DEPTH.
     * @param path the model file.
     * @return the model.
     */
    public static YoloDepthEstimator depth(Path path) {
        return depth(path, YoloConfig.defaults());
    }

    /**
     * Loads a model of task DEPTH.
     * @param path the model file.
     * @param config the options.
     * @return the model.
     */
    public static YoloDepthEstimator depth(Path path, YoloConfig config) {
        return open(path, config, YoloTask.DEPTH, YoloDepthEstimator::new);
    }

    /**
     * Loads a model of the task that the file names.
     * @param path the model file.
     * @param config the options.
     * @return the model.
     */
    public static YoloModel<? extends YoloResult> load(Path path, YoloConfig config) {
        return open(path, config, null, (backend, c) -> switch (backend.metadata().task()) {
                case DETECT -> new YoloDetector(backend, config);
                case SEGMENT -> new YoloSegmenter(backend, config);
                case CLASSIFY -> new YoloClassifier(backend, config);
                case POSE -> new YoloPoseEstimator(backend, config);
                case OBB -> new YoloObbDetector(backend, config);
                case SEMANTIC -> new YoloSemanticSegmenter(backend, config);
                case DEPTH -> new YoloDepthEstimator(backend, config);
        });
    }

    private static <M> M open(Path path, YoloConfig config, YoloTask task, BiFunction<YoloBackend, YoloConfig, M> create) {
        if (!Files.isRegularFile(path)) {
            throw new IllegalArgumentException("No model file: " + path);
        }
        BackendType type = config.backend();
        if (type == BackendType.AUTO) {
            String name = path.getFileName().toString().toLowerCase(java.util.Locale.ROOT);
            if (name.endsWith(".onnx")) type = BackendType.ONNX;
            else if (name.endsWith(".safetensors")) type = BackendType.TORCH;
            else throw new IllegalArgumentException("Expected a .onnx or .safetensors file: " + path);
        }
        YoloBackend backend = type == BackendType.TORCH
                ? new TorchYoloBackend(path, config)
                : new OnnxYoloBackend(path, config);
        boolean created = false;
        try {
            M model = create.apply(backend, config);
            created = true;
            return model;
        } finally {
            if (!created) backend.close();
        }
    }
}

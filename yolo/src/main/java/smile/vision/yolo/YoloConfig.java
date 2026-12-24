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

import java.util.Objects;
import smile.deep.tensor.Device;
import smile.deep.tensor.ScalarType;
import smile.onnx.SessionOptions;

/**
 * Options of loading and running a YOLO model.
 *
 * @param backend the runtime.
 * @param task the task, or null to read it from the model.
 * @param inputSize the height and width of the network input, or null to read them from the model.
 * @param confidenceThreshold the lowest score of a reported object.
 * @param iouThreshold the overlap above which non-maximum suppression drops a box (only without end-to-end heads).
 * @param maskThreshold the probability above which a pixel belongs to an instance mask.
 * @param maxDetections the most objects reported per image.
 * @param topK the number of classes reported by a classifier.
 * @param onnxOptions the ONNX Runtime session options, or null for the defaults.
 * @param device the LibTorch device, or null for the preferred one.
 * @param dtype the LibTorch precision.
 */
public record YoloConfig(BackendType backend, YoloTask task, int[] inputSize,
                         float confidenceThreshold, float iouThreshold, float maskThreshold,
                         int maxDetections, int topK, SessionOptions onnxOptions, Device device, ScalarType dtype) {
    /** Validates the options. */
    public YoloConfig {
        Objects.requireNonNull(backend);
        Objects.requireNonNull(dtype);
        requireUnit(confidenceThreshold, "confidenceThreshold");
        requireUnit(iouThreshold, "iouThreshold");
        if (!(maskThreshold > 0 && maskThreshold < 1)) {
            throw new IllegalArgumentException("maskThreshold must be in (0, 1): " + maskThreshold);
        }
        if (maxDetections <= 0) throw new IllegalArgumentException("maxDetections must be positive: " + maxDetections);
        if (topK <= 0) throw new IllegalArgumentException("topK must be positive: " + topK);
        if (inputSize != null) {
            if (inputSize.length != 2 || inputSize[0] <= 0 || inputSize[1] <= 0) {
                throw new IllegalArgumentException("inputSize must be {height, width}");
            }
            inputSize = inputSize.clone();
        }
    }

    private static void requireUnit(float value, String name) {
        if (!(value >= 0 && value <= 1)) throw new IllegalArgumentException(name + " must be in [0, 1]: " + value);
    }

    /**
     * Returns a builder with the default options.
     * @return the builder.
     */
    public static Builder builder() {
        return new Builder();
    }

    /**
     * Returns the default options.
     * @return the options.
     */
    public static YoloConfig defaults() {
        return builder().build();
    }

    /** Builds a configuration. */
    public static final class Builder {
        private BackendType backend = BackendType.AUTO;
        private YoloTask task;
        private int[] inputSize;
        private float confidenceThreshold = 0.25f;
        private float iouThreshold = 0.45f;
        private float maskThreshold = 0.5f;
        private int maxDetections = 300;
        private int topK = 5;
        private SessionOptions onnxOptions;
        private Device device;
        private ScalarType dtype = ScalarType.Float;

        private Builder() {
        }

        /**
         * Sets the runtime.
         * @param value the runtime.
         * @return this builder.
         */
        public Builder backend(BackendType value) { backend = value; return this; }
        /**
         * Sets the task.
         * @param value the task.
         * @return this builder.
         */
        public Builder task(YoloTask value) { task = value; return this; }
        /**
         * Sets the network input size.
         * @param height the height.
         * @param width the width.
         * @return this builder.
         */
        public Builder inputSize(int height, int width) { inputSize = new int[] {height, width}; return this; }
        /**
         * Sets the lowest score.
         * @param value the threshold.
         * @return this builder.
         */
        public Builder confidenceThreshold(float value) { confidenceThreshold = value; return this; }
        /**
         * Sets the NMS overlap.
         * @param value the threshold.
         * @return this builder.
         */
        public Builder iouThreshold(float value) { iouThreshold = value; return this; }
        /**
         * Sets the mask probability.
         * @param value the threshold.
         * @return this builder.
         */
        public Builder maskThreshold(float value) { maskThreshold = value; return this; }
        /**
         * Sets the most objects per image.
         * @param value the number.
         * @return this builder.
         */
        public Builder maxDetections(int value) { maxDetections = value; return this; }
        /**
         * Sets the number of classes reported.
         * @param value the number.
         * @return this builder.
         */
        public Builder topK(int value) { topK = value; return this; }
        /**
         * Sets the ONNX Runtime options.
         * @param value the options.
         * @return this builder.
         */
        public Builder onnxOptions(SessionOptions value) { onnxOptions = value; return this; }

        /**
         * Sets the LibTorch device.
         * @param value the device.
         * @return this builder.
         */
        public Builder device(Device value) { device = value; return this; }
        /**
         * Sets the LibTorch precision.
         * @param value the type.
         * @return this builder.
         */
        public Builder dtype(ScalarType value) { dtype = value; return this; }

        /**
         * Builds the configuration.
         * @return the configuration.
         */
        public YoloConfig build() {
            return new YoloConfig(backend, task, inputSize, confidenceThreshold, iouThreshold,
                    maskThreshold, maxDetections, topK, onnxOptions, device, dtype);
        }
    }
}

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
package smile.vision.yolo.backend;

import smile.vision.yolo.BackendType;
import smile.vision.yolo.YoloMetadata;
import smile.vision.yolo.preprocess.PreprocessedBatch;

/** Runs a network. */
public interface YoloBackend extends AutoCloseable {
    /**
     * Returns the runtime.
     * @return the type.
     */
    BackendType type();
    /**
     * Returns the description of the model.
     * @return the metadata.
     */
    YoloMetadata metadata();
    /**
     * Runs the network.
     * @param batch the input.
     * @return the outputs, holding no native memory.
     */
    RawOutputs infer(PreprocessedBatch batch);
    @Override
    void close();
}

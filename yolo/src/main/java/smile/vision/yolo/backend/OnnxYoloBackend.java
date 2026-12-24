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

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import smile.onnx.InferenceSession;
import smile.onnx.OrtValue;
import smile.vision.yolo.BackendType;
import smile.vision.yolo.YoloConfig;
import smile.vision.yolo.YoloMetadata;
import smile.vision.yolo.preprocess.PreprocessedBatch;

/** Runs an ONNX model with ONNX Runtime. Concurrent calls are safe. */
public final class OnnxYoloBackend implements YoloBackend {
    private final InferenceSession session;
    private final YoloMetadata metadata;
    private final String inputName;
    /** The batch size the model requires, or -1 for any. */
    private final long batchSize;

    /**
     * Loads a model.
     * @param path the {@code .onnx} file.
     * @param config the options.
     */
    public OnnxYoloBackend(Path path, YoloConfig config) {
        session = config.onnxOptions() == null
                ? InferenceSession.create(path.toString())
                : InferenceSession.create(path.toString(), config.onnxOptions());
        boolean loaded = false;
        try {
            var input = session.inputInfos().getFirst();
            inputName = input.name();
            long[] shape = input.tensorInfo().shape();
            batchSize = shape[0];
            metadata = YoloMetadata.parse(session.metadata().customMetadata(), config, shape);
            loaded = true;
        } finally {
            if (!loaded) session.close();
        }
    }

    @Override
    public BackendType type() {
        return BackendType.ONNX;
    }

    @Override
    public YoloMetadata metadata() {
        return metadata;
    }

    @Override
    public RawOutputs infer(PreprocessedBatch batch) {
        int images = batch.size();
        if (batchSize <= 0 || batchSize == images) {
            return run(batch.data(), batch.shape());
        }
        if (batchSize != 1) {
            throw new IllegalArgumentException("The model takes batches of " + batchSize + " images, not " + images);
        }
        int size = batch.data().length / images;
        long[] shape = batch.shape().clone();
        shape[0] = 1;
        var parts = new ArrayList<RawOutputs>(images);
        for (int i = 0; i < images; i++) {
            parts.add(run(Arrays.copyOfRange(batch.data(), i * size, (i + 1) * size), shape));
        }
        var tensors = new ArrayList<RawTensor>();
        for (int t = 0; t < parts.getFirst().tensors().size(); t++) {
            RawTensor first = parts.getFirst().get(t);
            float[] data = new float[first.data().length * images];
            for (int i = 0; i < images; i++) {
                System.arraycopy(parts.get(i).get(t).data(), 0, data, i * first.data().length, first.data().length);
            }
            long[] joined = first.shape().clone();
            joined[0] = images;
            tensors.add(new RawTensor(first.name(), joined, data));
        }
        return new RawOutputs(tensors);
    }

    private RawOutputs run(float[] data, long[] shape) {
        List<String> names = session.outputNames();
        try (OrtValue input = OrtValue.fromFloatArray(data, shape)) {
            OrtValue[] outputs = session.run(Map.of(inputName, input));
            try {
                var tensors = new ArrayList<RawTensor>(outputs.length);
                for (int i = 0; i < outputs.length; i++) {
                    tensors.add(new RawTensor(names.get(i), outputs[i].tensorInfo().shape(), floats(outputs[i])));
                }
                return new RawOutputs(tensors);
            } finally {
                for (OrtValue output : outputs) output.close();
            }
        }
    }

    private static float[] floats(OrtValue value) {
        var type = value.tensorInfo().elementType();
        return switch (type) {
            case FLOAT -> value.toFloatArray();
            case UINT8 -> {
                byte[] bytes = value.toByteArray();
                float[] result = new float[bytes.length];
                for (int i = 0; i < bytes.length; i++) result[i] = bytes[i] & 0xff;
                yield result;
            }
            case INT32 -> {
                int[] ints = value.toIntArray();
                float[] result = new float[ints.length];
                for (int i = 0; i < ints.length; i++) result[i] = ints[i];
                yield result;
            }
            case INT64 -> {
                long[] longs = value.toLongArray();
                float[] result = new float[longs.length];
                for (int i = 0; i < longs.length; i++) result[i] = longs[i];
                yield result;
            }
            default -> throw new IllegalArgumentException("Unsupported output type: " + type);
        };
    }

    @Override
    public void close() {
        session.close();
    }
}

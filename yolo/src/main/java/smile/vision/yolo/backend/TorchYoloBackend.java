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

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import smile.deep.tensor.Device;
import smile.deep.tensor.SafeTensors;
import smile.deep.tensor.ScalarType;
import smile.deep.tensor.Tensor;
import smile.util.AutoScope;
import smile.vision.yolo.BackendType;
import smile.vision.yolo.YoloConfig;
import smile.vision.yolo.YoloMetadata;
import smile.vision.yolo.YoloTask;
import smile.vision.yolo.model.YoloNet;
import smile.vision.yolo.preprocess.PreprocessedBatch;

/**
 * Runs the network with LibTorch from {@code .safetensors} weights. The box
 * heads are decoded to the same layout that ONNX exports produce.
 */
public final class TorchYoloBackend implements YoloBackend {
    private final YoloMetadata metadata;
    private final YoloNet net;
    private final Device device;
    private final ScalarType dtype;

    /**
     * Loads a model.
     * @param path the {@code .safetensors} file.
     * @param config the options.
     */
    public TorchYoloBackend(Path path, YoloConfig config) {
        device = config.device() != null ? config.device() : Device.preferredDevice();
        dtype = config.dtype();
        try {
            SafeTensors file = SafeTensors.read(path.toString(), Device.CPU());
            try {
                metadata = YoloMetadata.parse(file.metadata(), config, null);
                var shapes = new HashMap<String, long[]>();
                file.tensors().forEach((name, tensor) -> shapes.put(name, tensor.shape()));
                net = new YoloNet(metadata.task(), shapes);
                // The file may also hold branches that only training uses.
                var weights = new LinkedHashMap<String, Tensor>();
                for (String name : net.weights().keySet()) {
                    Tensor tensor = file.tensors().get(name);
                    if (tensor != null) weights.put(name, tensor);
                    else if (!name.endsWith("num_batches_tracked")) {
                        throw new IllegalArgumentException("Missing weight: " + name);
                    }
                }
                net.loadWeights(weights, false);
            } finally {
                file.tensors().values().forEach(Tensor::close);
            }
        } catch (IOException ex) {
            throw new UncheckedIOException(ex);
        }
        net.to(device, dtype);
        net.eval();
        net.setRequiresGrad(false);
    }

    @Override
    public BackendType type() {
        return BackendType.TORCH;
    }

    @Override
    public YoloMetadata metadata() {
        return metadata;
    }

    /**
     * Returns the network.
     * @return the network.
     */
    public YoloNet net() {
        return net;
    }

    @Override
    public RawOutputs infer(PreprocessedBatch batch) {
        var outputs = new ArrayList<RawTensor>();
        try (var guard = Tensor.noGradGuard()) {
            Tensor.push(new AutoScope());
            try {
                Tensor input = Tensor.of(batch.data(), batch.shape()).to(device, dtype);
                Tensor[] predictions = net.predict(input);
                for (int i = 0; i < predictions.length; i++) {
                    Tensor host = predictions[i].to(Device.CPU(), ScalarType.Float).contiguous();
                    outputs.add(new RawTensor("output" + i, host.shape(), host.floatArray()));
                }
            } finally {
                Tensor.pop();
            }
        }
        int extra = switch (metadata.task()) {
            case DETECT -> 0;
            case OBB -> 1;
            case POSE -> metadata.numKeypoints() * metadata.keypointDims();
            case SEGMENT -> (int) outputs.get(1).shape()[1];
            case CLASSIFY, SEMANTIC, DEPTH -> -1;
        };
        if (extra >= 0) {
            outputs.set(0, BoxDecoder.decode(outputs.getFirst(), batch.shape(), metadata.task(),
                    metadata.keypointDims(), extra));
        }
        return new RawOutputs(List.copyOf(outputs));
    }

    @Override
    public void close() {
        // Native memory is released with the garbage collected network.
    }
}

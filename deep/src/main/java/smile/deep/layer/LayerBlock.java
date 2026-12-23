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
package smile.deep.layer;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.util.Map;
import smile.deep.tensor.Device;
import smile.deep.tensor.ScalarType;
import smile.deep.tensor.Tensor;
import smile.torch.Native;

import static smile.torch.Native.check;
import static smile.torch.smile_torch_h.*;

/**
 * A block is combinations of one or more layers. Blocks form the basis of
 * more complex network designs. LayerBlock allows treating the whole
 * container as a single layer, such that performing a transformation on
 * the LayerBlock applies to each of the layers it contains (which are each
 * a registered submodule of the block).
 *
 * @author Haifeng Li
 */
public abstract class LayerBlock implements Layer {
    /** The neural network module ({@code ST_Module}). */
    protected final MemorySegment module;
    /** The compute device. */
    protected Device device;
    /** The data type. */
    protected ScalarType dtype;
    private final Map<String, Layer> children = new java.util.LinkedHashMap<>();
    private final Hooks hooks = new Hooks();

    /**
     * Constructor.
     */
    public LayerBlock() {
        this(null);
    }

    /**
     * Constructor.
     * @param name the module name.
     */
    public LayerBlock(String name) {
        this.module = createModule(name);
        MemorySegment m = this.module;
        Native.CLEANER.register(this, () -> smile_module_free(m));
    }

    private static MemorySegment createModule(String name) {
        if (name == null) {
            return check(smile_module_create(MemorySegment.NULL));
        }
        try (Arena arena = Arena.ofConfined()) {
            return check(smile_module_create(arena.allocateFrom(name)));
        }
    }

    /**
     * Registers a learnable parameter. The tensor stays valid across {@code to(device)} and
     * loading weights, and isn't released by an {@link smile.util.AutoScope}.
     * @param name the parameter name.
     * @param value the initial value, a leaf tensor.
     * @return the parameter, which is {@code value}.
     */
    protected Tensor addParameter(String name, Tensor value) {
        value.setRequireGrad(true);
        try (Arena arena = Arena.ofConfined()) {
            smile_module_register_parameter(module, arena.allocateFrom(name), value.handle());
        }
        value.detachFromScopes();
        return value;
    }

    /**
     * Registers a buffer, which is saved with the weights but isn't learned.
     * @param name the buffer name.
     * @param value the initial value.
     * @return the buffer, which is {@code value}.
     */
    protected Tensor addBuffer(String name, Tensor value) {
        try (Arena arena = Arena.ofConfined()) {
            smile_module_register_buffer(module, arena.allocateFrom(name), value.handle());
        }
        value.detachFromScopes();
        return value;
    }

    @Override
    public MemorySegment module() {
        return module;
    }

    @Override
    public String toString() {
        return name();
    }

    /**
     * Adds a sub-layer.
     * @param name the name of sub-layer.
     * @param layer the sub-layer.
     * @return this object.
     */
    public LayerBlock add(String name, Layer layer) {
        add(name, layer.module());
        children.put(name, layer);
        return this;
    }

    @Override
    public Map<String, Layer> children() {
        Map<String, Layer> map = new java.util.LinkedHashMap<>(children);
        // A closed layer has released its native module (e.g. a dense layer replaced by a quantized op).
        map.values().removeIf(layer -> layer instanceof ModuleLayer m && m.isClosed());
        return java.util.Collections.unmodifiableMap(map);
    }

    @Override
    public Hooks hooks() {
        return hooks;
    }

    /**
     * Adds a sub-module.
     * @param name the name of sub-layer.
     * @param layer the native {@code ST_Module} handle of the sub-layer.
     * @return this object.
     */
    public LayerBlock add(String name, MemorySegment layer) {
        try (Arena arena = Arena.ofConfined()) {
            smile_module_register_module(module, arena.allocateFrom(name), layer);
        }
        return this;
    }

    /**
     * Returns true if the layer block is in training mode.
     * @return true if the layer block is in training mode.
     */
    @Override
    public boolean isTraining() {
        return smile_module_is_training(module) != 0;
    }

    /**
     * Sets the layer block in the training mode.
     */
    @Override
    public void train() {
        smile_module_train(module, 1);
    }

    /**
     * Sets the layer block in the evaluation/inference mode.
     */
    @Override
    public void eval() {
        smile_module_eval(module);
    }

    /**
     * Enables or disables {@code requires_grad} on every parameter (recursive).
     * Call with {@code false} after loading an inference checkpoint so TP worker
     * threads cannot accidentally build autograd graphs (NoGradGuard is
     * thread-local and must also wrap each worker).
     *
     * @param required {@code true} to record gradients on parameters.
     * @return this block.
     */
    public LayerBlock setRequiresGrad(boolean required) {
        Native.moduleSetRequiresGrad(module, required);
        return this;
    }

    /**
     * Returns the compute device of module.
     * @return the compute device of module.
     */
    public Device device() {
        return device;
    }

    /**
     * Returns the data type of module.
     * @return the data type of module.
     */
    public ScalarType dtype() {
        return dtype;
    }

    @Override
    public LayerBlock to(Device device) {
        MemorySegment d = device.toNative();
        try {
            smile_module_to_device(module, d, 1);
        } finally {
            smile_device_free(d);
        }
        this.device = device;
        return this;
    }

    @Override
    public LayerBlock to(Device device, ScalarType dtype) {
        MemorySegment d = device.toNative();
        try {
            smile_module_to_dtype(module, d, dtype.code(), 1);
        } finally {
            smile_device_free(d);
        }
        this.device = device;
        this.dtype = dtype;
        return this;
    }

    /**
     * Loads a checkpoint. A path ending in {@code .safetensors} is read as safetensors (the default format) and applied
     * strictly: a missing file, a missing key or an unexpected key is an error. A path ending in {@code .pt} or {@code .pth}
     * is the legacy LibTorch archive and is accepted only for existing files with a deprecation warning; prefer
     * {@code .safetensors}. Any other extension is rejected.
     *
     * @param path the checkpoint file path.
     * @throws java.io.UncheckedIOException if the file does not exist or cannot be read.
     * @throws IllegalArgumentException if the extension is not supported.
     */
    public void load(String path) {
        requireReadable(path);
        String lower = path.toLowerCase(java.util.Locale.ROOT);
        if (lower.endsWith(".safetensors")) {
            try {
                var st = smile.deep.tensor.SafeTensors.read(path, device);
                try {
                    loadWeights(st.tensors(), true);
                } finally {
                    st.tensors().values().forEach(Tensor::close);
                }
            } catch (java.io.IOException e) {
                throw new java.io.UncheckedIOException("Failed to read " + path, e);
            }
            if (device != null) device.emptyCache();
        } else if (lower.endsWith(".pt") || lower.endsWith(".pth")) {
            loadLegacy(path);
        } else {
            throw new IllegalArgumentException("Unsupported checkpoint format (use .safetensors): " + path);
        }
    }

    /**
     * Loads a legacy LibTorch {@code .pt} archive. LibTorch parses this pickle-style format natively; use it only for
     * files from a trusted source and convert them to safetensors.
     *
     * @param path the checkpoint file path.
     * @throws java.io.UncheckedIOException if the file does not exist or cannot be read.
     * @deprecated use {@link #load(String)} with a {@code .safetensors} file.
     */
    @Deprecated(since = "7.5", forRemoval = false)
    public void loadLegacy(String path) {
        requireReadable(path);
        org.slf4j.LoggerFactory.getLogger(LayerBlock.class)
                .warn("Loading legacy .pt checkpoint {}; prefer .safetensors", path);
        MemorySegment archive = check(smile_input_archive_create());
        MemorySegment d = device != null ? device.toNative() : MemorySegment.NULL;
        try (Arena arena = Arena.ofConfined()) {
            smile_input_archive_load_from(archive, arena.allocateFrom(path), d);
            smile_module_load(module, archive);
        } finally {
            smile_input_archive_free(archive);
            if (d.address() != 0) smile_device_free(d);
        }
        if (device != null) device.emptyCache();
    }

    private static void requireReadable(String path) {
        java.nio.file.Path p = java.nio.file.Path.of(path);
        if (!java.nio.file.Files.isRegularFile(p) || !java.nio.file.Files.isReadable(p)) {
            throw new java.io.UncheckedIOException(new java.nio.file.NoSuchFileException(path, null,
                    "checkpoint is missing or not a readable file"));
        }
    }

    /**
     * Loads parameters from a flat state dictionary whose keys match
     * {@code named_parameters()} names (e.g. {@code "layers.0.attention.wq.weight"}).
     *
     * @param stateDict map from fully-qualified parameter name to tensor.
     * @param strict when {@code true}, every module parameter must be present and
     *               every state-dict key must match a module parameter.
     */
    public void loadStateDict(Map<String, Tensor> stateDict, boolean strict) {
        Native.loadStateDict(module, stateDict, strict);
        if (device != null) device.emptyCache();
    }

    /**
     * Serializes the weights. A path ending in {@code .safetensors} writes safetensors (the default format) atomically
     * (temporary file, then rename). A {@code .pt} or {@code .pth} path writes the legacy LibTorch archive and is deprecated.
     *
     * @param path the checkpoint file path.
     * @throws java.io.UncheckedIOException if the file cannot be written.
     * @throws IllegalArgumentException if the extension is not supported.
     */
    public void save(String path) {
        String lower = path.toLowerCase(java.util.Locale.ROOT);
        if (lower.endsWith(".safetensors")) {
            var tensors = weights();
            try {
                var meta = new java.util.LinkedHashMap<String, String>();
                meta.put("format", "pt");
                meta.put("smile.module", name());
                java.nio.file.Path target = java.nio.file.Path.of(path).toAbsolutePath();
                java.nio.file.Path tmp = target.resolveSibling(target.getFileName() + ".tmp");
                new smile.deep.tensor.SafeTensors(tensors, meta).write(tmp.toString());
                java.nio.file.Files.move(tmp, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                        java.nio.file.StandardCopyOption.ATOMIC_MOVE);
            } catch (java.io.IOException e) {
                throw new java.io.UncheckedIOException("Failed to write " + path, e);
            } finally {
                tensors.values().forEach(Tensor::close);
            }
        } else if (lower.endsWith(".pt") || lower.endsWith(".pth")) {
            saveLegacy(path);
        } else {
            throw new IllegalArgumentException("Unsupported checkpoint format (use .safetensors): " + path);
        }
    }

    /**
     * Writes the legacy LibTorch {@code .pt} archive.
     *
     * @param path the checkpoint file path.
     * @deprecated use {@link #save(String)} with a {@code .safetensors} path.
     */
    @Deprecated(since = "7.5", forRemoval = false)
    public void saveLegacy(String path) {
        MemorySegment archive = check(smile_output_archive_create());
        try (Arena arena = Arena.ofConfined()) {
            smile_module_save(module, archive);
            smile_output_archive_save_to(archive, arena.allocateFrom(path));
        } finally {
            smile_output_archive_free(archive);
        }
    }

    /**
     * Creates a sequential layer block.
     * @param layers the neural network layers.
     * @return the sequential layer block.
     */
    static SequentialBlock sequential(Layer... layers) {
        return new SequentialBlock(layers);
    }
}

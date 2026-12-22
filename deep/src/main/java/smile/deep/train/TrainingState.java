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
package smile.deep.train;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import tools.jackson.databind.ObjectMapper;
import smile.deep.layer.Layer;
import smile.deep.tensor.Device;
import smile.deep.tensor.SafeTensors;
import smile.deep.tensor.Tensor;

/**
 * The files of a training checkpoint (ADR-014): a directory {@code step-<n>}
 * of safetensors files and {@code train_state.json}, and the file
 * {@code latest} that names the newest one.
 */
final class TrainingState {
    static final String JSON = "train_state.json";
    static final String MODEL = "model.safetensors";
    static final String OPTIMIZER = "optimizer.safetensors";
    static final String EMA = "ema.safetensors";
    static final String RNG = "rng.safetensors";
    private static final String LATEST = "latest";

    private TrainingState() { }

    /**
     * Writes a checkpoint under a temporary name and then renames it, so that
     * a crash doesn't leave a partial one behind.
     *
     * @param root the checkpoint directory.
     * @param step the step number.
     * @param files the tensors of each safetensors file. They are not closed.
     * @param state the content of train_state.json.
     * @param keepLast the number of checkpoints to keep, or 0 for all.
     */
    static Path write(Path root, long step, Map<String, Map<String, Tensor>> files, Map<String, Object> state, int keepLast) {
        try {
            Files.createDirectories(root);
            String name = "step-" + step;
            Path temp = root.resolve("." + name + ".tmp");
            delete(temp);
            Files.createDirectory(temp);
            for (var file : files.entrySet()) {
                write(file.getValue(), temp.resolve(file.getKey()));
            }
            Files.writeString(temp.resolve(JSON), new ObjectMapper().writeValueAsString(state));

            Path target = root.resolve(name);
            if (Files.exists(target.resolve(JSON))) delete(target);
            Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE);
            Path latest = root.resolve("." + LATEST + ".tmp");
            Files.writeString(latest, name);
            Files.move(latest, root.resolve(LATEST), StandardCopyOption.ATOMIC_MOVE);

            if (keepLast > 0) prune(root, target, keepLast);
            return target;
        } catch (IOException ex) {
            throw new UncheckedIOException("Failed to write a checkpoint in " + root, ex);
        }
    }

    /** Returns a checkpoint directory given itself or the directory that holds it. */
    static Path resolve(Path path) {
        if (Files.isRegularFile(path.resolve(JSON))) return path;
        try {
            Path latest = path.resolve(Files.readString(path.resolve(LATEST)).strip());
            if (Files.isRegularFile(latest.resolve(JSON))) return latest;
            throw new IllegalArgumentException("Not a checkpoint: " + latest);
        } catch (IOException ex) {
            throw new UncheckedIOException("No checkpoint in " + path, ex);
        }
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> read(Path checkpoint) {
        try {
            return new ObjectMapper().readValue(Files.readString(checkpoint.resolve(JSON)), Map.class);
        } catch (IOException ex) {
            throw new UncheckedIOException("Failed to read " + checkpoint, ex);
        }
    }

    /** Reads a safetensors file into CPU tensors, which the caller closes. */
    static Map<String, Tensor> readTensors(Path file) {
        try {
            return new LinkedHashMap<>(SafeTensors.read(file.toString(), Device.CPU()).tensors());
        } catch (IOException ex) {
            throw new UncheckedIOException("Failed to read " + file, ex);
        }
    }

    /** Replaces a file with the weights of a model. */
    static void writeWeights(Layer model, Path file) {
        Map<String, Tensor> weights = model.weights();
        try {
            Path temp = file.resolveSibling("." + file.getFileName() + ".tmp");
            write(weights, temp);
            Files.move(temp, file, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException ex) {
            throw new UncheckedIOException("Failed to write " + file, ex);
        } finally {
            weights.values().forEach(Tensor::close);
        }
    }

    private static void write(Map<String, Tensor> tensors, Path file) throws IOException {
        Map<String, Tensor> host = new HashMap<>();
        try {
            tensors.forEach((name, t) -> host.put(name, t.to(Device.CPU())));
            new SafeTensors(host, Map.of()).write(file.toString());
        } finally {
            host.values().forEach(Tensor::close);
        }
    }

    /** Deletes the oldest checkpoints. Only directories that hold a train_state.json are touched. */
    private static void prune(Path root, Path newest, int keepLast) throws IOException {
        List<Path> older;
        try (var entries = Files.list(root)) {
            older = entries
                    .filter(p -> p.getFileName().toString().matches("step-[0-9]+"))
                    .filter(p -> Files.isRegularFile(p.resolve(JSON)) && !p.equals(newest))
                    .sorted(Comparator.comparingLong((Path p) ->
                            Long.parseLong(p.getFileName().toString().substring(5))).reversed())
                    .toList();
        }
        for (int i = keepLast - 1; i < older.size(); i++) {
            delete(older.get(i));
        }
    }

    /** Deletes a checkpoint directory, which has no subdirectory. */
    private static void delete(Path directory) throws IOException {
        if (!Files.isDirectory(directory)) return;
        try (var files = Files.list(directory)) {
            for (Path file : files.toList()) {
                Files.delete(file);
            }
        }
        Files.delete(directory);
    }
}

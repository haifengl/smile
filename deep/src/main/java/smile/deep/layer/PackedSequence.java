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

import java.lang.foreign.MemorySegment;
import java.lang.ref.Cleaner;
import java.util.List;
import java.util.Objects;
import smile.deep.tensor.Device;
import smile.deep.tensor.ScalarType;
import smile.deep.tensor.Tensor;
import smile.torch.Native;
import smile.torch.smile_torch_h;

/**
 * Holds the packed data and per-timestep {@code batch_sizes} of a batch of
 * variable-length sequences, mirroring PyTorch's
 * {@code torch.nn.utils.rnn.PackedSequence}.
 *
 * <p>Recurrent layers such as {@link GRULayer} accept a {@code PackedSequence}
 * directly so padded positions are skipped cleanly during both forward and
 * backward passes (critical for bidirectional RNNs so reverse sweeps never
 * consume padding tokens).
 *
 * <p>Instances are constructed via {@link #packPadded} or {@link #pack} and
 * converted back to dense padded tensors via {@link #padPacked}. Callers
 * should close instances deterministically via try-with-resources; a
 * {@link Cleaner} safety net also releases the native handle on GC.
 *
 * @author Haifeng Li
 */
public final class PackedSequence implements AutoCloseable {

    /**
     * Result of unpacking a {@link PackedSequence} into a dense padded tensor
     * and its per-sequence length vector.
     *
     * @param output  dense padded tensor of shape {@code (L, N, *)} when
     *                {@code batchFirst=false} or {@code (N, L, *)} when
     *                {@code batchFirst=true}.
     * @param lengths 1D CPU int64 tensor of length {@code N} holding the
     *                original length of each sequence in the batch.
     */
    public record PaddedResult(Tensor output, Tensor lengths) implements AutoCloseable {
        /**
         * Promotes both tensors from the current {@link smile.util.AutoScope}
         * to its parent scope.
         *
         * @return this result record.
         */
        public PaddedResult promoteToParent() {
            if (output != null) {
                output.promoteToParent();
            }
            if (lengths != null) {
                lengths.promoteToParent();
            }
            return this;
        }

        @Override
        public void close() {
            RuntimeException err = null;
            try {
                if (output != null) {
                    output.close();
                }
            } catch (RuntimeException e) {
                err = e;
            }
            try {
                if (lengths != null) {
                    lengths.close();
                }
            } catch (RuntimeException e) {
                if (err != null) {
                    err.addSuppressed(e);
                } else {
                    err = e;
                }
            }
            if (err != null) {
                throw err;
            }
        }
    }

    /** Native {@code ST_PackedSequence} handle. */
    final MemorySegment handle;
    /** Releases the native handle once this wrapper becomes unreachable. */
    private final Cleaner.Cleanable cleanable;
    private volatile boolean closed;

    /**
     * Wraps a newly allocated native {@code ST_PackedSequence} handle.
     *
     * @param handle the native handle (ownership transfers to this instance).
     */
    PackedSequence(MemorySegment handle) {
        this.handle = Native.check(handle);
        this.cleanable = Native.CLEANER.register(this, new Native.FreePackedSequence(this.handle));
    }

    /**
     * Packs a dense tensor containing padded variable-length sequences.
     *
     * @param input         padded batch tensor of shape {@code (L, N, *)} when
     *                      {@code batchFirst=false} or {@code (N, L, *)} when
     *                      {@code batchFirst=true}.
     * @param lengths       1D tensor of sequence lengths (one positive length per batch element).
     * @param batchFirst    if {@code true}, {@code input} has batch dimension first.
     * @param enforceSorted if {@code true}, sequences must already be sorted in
     *                      decreasing order of length; if {@code false}, they
     *                      are sorted internally and restored on unpack.
     * @return a new {@code PackedSequence}.
     */
    public static PackedSequence packPadded(Tensor input, Tensor lengths,
                                            boolean batchFirst, boolean enforceSorted) {
        Objects.requireNonNull(input, "input");
        Objects.requireNonNull(lengths, "lengths");
        return new PackedSequence(
                Native.rnnPackPaddedSequence(input, lengths, batchFirst, enforceSorted));
    }

    /**
     * Packs a dense tensor containing padded variable-length sequences using
     * a Java {@code long[]} length array.
     *
     * @param input         padded batch tensor of shape {@code (L, N, *)} or {@code (N, L, *)}.
     * @param lengths       array of positive sequence lengths (one per batch element).
     * @param batchFirst    if {@code true}, {@code input} has batch dimension first.
     * @param enforceSorted if {@code true}, sequences must already be sorted in
     *                      decreasing order of length.
     * @return a new {@code PackedSequence}.
     */
    public static PackedSequence packPadded(Tensor input, long[] lengths,
                                            boolean batchFirst, boolean enforceSorted) {
        Objects.requireNonNull(input, "input");
        Objects.requireNonNull(lengths, "lengths");
        if (lengths.length == 0) {
            throw new IllegalArgumentException("lengths must not be empty");
        }
        try (Tensor lenTensor = Tensor.of(lengths)) {
            return packPadded(input, lenTensor, batchFirst, enforceSorted);
        }
    }

    /**
     * Packs a list of variable-length sequence tensors of shape {@code (L_i, *)}.
     *
     * @param sequences     non-empty list of sequence tensors with matching trailing shapes.
     * @param enforceSorted if {@code true}, sequences must already be sorted in
     *                      decreasing order of length.
     * @return a new {@code PackedSequence}.
     */
    public static PackedSequence pack(List<Tensor> sequences, boolean enforceSorted) {
        Objects.requireNonNull(sequences, "sequences");
        if (sequences.isEmpty()) {
            throw new IllegalArgumentException("sequences must not be empty");
        }
        return new PackedSequence(Native.rnnPackSequence(sequences, enforceSorted));
    }

    /**
     * Pads a list of variable-length tensors of shape {@code (L_i, *)} with
     * {@code 0.0} on the right side.
     *
     * @param sequences  non-empty list of sequence tensors.
     * @param batchFirst if {@code true}, output has shape {@code (N, L_max, *)};
     *                   otherwise {@code (L_max, N, *)}.
     * @return the padded dense tensor.
     */
    public static Tensor pad(List<Tensor> sequences, boolean batchFirst) {
        return pad(sequences, batchFirst, 0.0, "right");
    }

    /**
     * Pads a list of variable-length tensors of shape {@code (L_i, *)} to equal
     * length and stacks them into a single dense tensor.
     *
     * @param sequences    non-empty list of sequence tensors.
     * @param batchFirst   if {@code true}, output has shape {@code (N, L_max, *)};
     *                     otherwise {@code (L_max, N, *)}.
     * @param paddingValue value used to fill padded positions.
     * @param paddingSide  side on which to pad ({@code "right"} or {@code "left"}).
     * @return the padded dense tensor.
     */
    public static Tensor pad(List<Tensor> sequences, boolean batchFirst,
                             double paddingValue, String paddingSide) {
        Objects.requireNonNull(sequences, "sequences");
        if (sequences.isEmpty()) {
            throw new IllegalArgumentException("sequences must not be empty");
        }
        Objects.requireNonNull(paddingSide, "paddingSide");
        if (!"right".equals(paddingSide) && !"left".equals(paddingSide)) {
            throw new IllegalArgumentException(
                    "paddingSide must be \"right\" or \"left\", got \"" + paddingSide + "\"");
        }
        return Native.rnnPadSequence(sequences, batchFirst, paddingValue, paddingSide);
    }

    /**
     * Unpacks this packed sequence back into a dense padded tensor using
     * {@code paddingValue = 0.0} and the natural maximum sequence length.
     *
     * @param batchFirst if {@code true}, output has shape {@code (N, L_max, *)};
     *                   otherwise {@code (L_max, N, *)}.
     * @return an {@link AutoCloseable} {@link PaddedResult} containing the padded
     *         tensor and the 1D lengths tensor.
     */
    public PaddedResult padPacked(boolean batchFirst) {
        return padPacked(batchFirst, 0.0, 0);
    }

    /**
     * Unpacks this packed sequence back into a dense padded tensor.
     *
     * @param batchFirst   if {@code true}, output has shape {@code (N, L, *)};
     *                     otherwise {@code (L, N, *)}.
     * @param paddingValue value used to fill padded positions.
     * @param totalLength  minimum sequence length of the padded output, or {@code 0}
     *                     to use the longest sequence length in this batch.
     * @return an {@link AutoCloseable} {@link PaddedResult} containing the padded
     *         tensor and the 1D lengths tensor.
     */
    public PaddedResult padPacked(boolean batchFirst, double paddingValue, int totalLength) {
        ensureOpen();
        if (totalLength < 0) {
            throw new IllegalArgumentException(
                    "totalLength must be >= 0 (0 to omit), got " + totalLength);
        }
        Tensor[] pair = Native.rnnPadPackedSequence(handle, batchFirst, paddingValue, totalLength);
        return new PaddedResult(pair[0], pair[1]);
    }

    /**
     * Returns the packed data tensor of shape {@code (sum(lengths), *)}.
     *
     * @return the packed data tensor.
     */
    public Tensor data() {
        ensureOpen();
        return Native.packedSequenceData(handle);
    }

    /**
     * Returns the 1D CPU int64 tensor holding the active batch size at each
     * timestep.
     *
     * @return the {@code batch_sizes} tensor.
     */
    public Tensor batchSizes() {
        ensureOpen();
        return Native.packedSequenceBatchSizes(handle);
    }

    /**
     * Returns the optional permutation tensor mapping sorted positions back to
     * input batch indices, or {@code null} when constructed with
     * {@code enforceSorted = true}.
     *
     * @return the {@code sorted_indices} tensor, or {@code null}.
     */
    public Tensor sortedIndices() {
        ensureOpen();
        return Native.packedSequenceSortedIndices(handle);
    }

    /**
     * Returns the optional inverse permutation tensor used to restore original
     * batch ordering on unpack, or {@code null} when constructed with
     * {@code enforceSorted = true}.
     *
     * @return the {@code unsorted_indices} tensor, or {@code null}.
     */
    public Tensor unsortedIndices() {
        ensureOpen();
        return Native.packedSequenceUnsortedIndices(handle);
    }

    /**
     * Moves this packed sequence's data (and index tensors, if defined) to the
     * target device while keeping {@code batchSizes} on CPU.
     *
     * @param device the target compute device.
     * @return a new {@code PackedSequence} on {@code device}.
     */
    public PackedSequence to(Device device) {
        ensureOpen();
        Objects.requireNonNull(device, "device");
        MemorySegment d = device.toNative();
        try {
            return new PackedSequence(
                    Native.packedSequenceTo(handle, d, smile_torch_h.ST_DTYPE_UNDEFINED()));
        } finally {
            smile_torch_h.smile_device_free(d);
        }
    }

    /**
     * Moves and casts this packed sequence's data tensor to the target device
     * and scalar type while keeping {@code batchSizes} on CPU and index tensors
     * as int64 on {@code device}.
     *
     * @param device the target compute device.
     * @param dtype  the target scalar type.
     * @return a new {@code PackedSequence} on {@code device} with {@code dtype}.
     */
    public PackedSequence to(Device device, ScalarType dtype) {
        ensureOpen();
        Objects.requireNonNull(device, "device");
        Objects.requireNonNull(dtype, "dtype");
        MemorySegment d = device.toNative();
        try {
            return new PackedSequence(Native.packedSequenceTo(handle, d, dtype.code()));
        } finally {
            smile_torch_h.smile_device_free(d);
        }
    }

    /**
     * Returns the native {@code ST_PackedSequence} handle after verifying this
     * wrapper is still open.
     *
     * @return the native handle.
     */
    MemorySegment handle() {
        ensureOpen();
        return handle;
    }

    /**
     * Returns {@code true} if {@link #close()} has been called.
     *
     * @return {@code true} if closed.
     */
    boolean isClosed() {
        return closed;
    }

    private void ensureOpen() {
        if (closed) {
            throw new IllegalStateException("PackedSequence is closed");
        }
    }

    /**
     * Releases the native {@code ST_PackedSequence} handle immediately.
     * Safe to call more than once.
     */
    @Override
    public void close() {
        if (!closed) {
            closed = true;
            cleanable.clean();
        }
    }

    @Override
    public String toString() {
        return closed ? "PackedSequence(closed)" : "PackedSequence";
    }
}

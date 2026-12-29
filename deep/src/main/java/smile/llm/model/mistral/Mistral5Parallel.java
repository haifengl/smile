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
package smile.llm.model.mistral;

import smile.deep.tensor.Device;
import smile.deep.tensor.ScalarType;
import smile.deep.tensor.Tensor;
import smile.llm.model.deepseek.DeepSeekCheckpoint;
import smile.llm.parallel.TensorParallelGroup;

import static smile.llm.model.mistral.Mx.*;

/**
 * One rank's view of a model split over several GPUs (one thread per rank): tensor parallelism over the attention
 * heads and the dense matrices, expert parallelism over the routed experts. All per-head tensors of the checkpoint
 * are stored heads first, so a rank's share is a contiguous chunk of one dimension. With one rank every operation is
 * the plain single-device one.
 *
 * @param group the NCCL group, {@code null} with one rank.
 * @param rank  this thread's rank.
 * @param world the number of ranks.
 * @author Haifeng Li
 */
record Mistral5Parallel(TensorParallelGroup group, int rank, int world) {
    static final Mistral5Parallel SINGLE = new Mistral5Parallel(null, 0, 1);

    /** The size of this rank's share of {@code n}, which the ranks must divide evenly. */
    int share(long n) {
        if (n % world != 0) {
            throw new IllegalArgumentException(n + " is not divisible by " + world + " ranks");
        }
        return (int) (n / world);
    }

    /** Loads this rank's chunk of a tensor along {@code dim}, kept. */
    Tensor shard(DeepSeekCheckpoint ck, String name, int dim, Device device) {
        return scoped(() -> chunk(ck.get(name), dim, device));
    }

    /** This rank's chunk of a tensor along {@code dim}, on the device; the caller's scope owns it. */
    Tensor chunk(Tensor t, int dim, Device device) {
        if (world > 1) {
            long per = share(t.size(dim));
            t = o("aten::contiguous", narrow(t, dim, per * rank, per));
        }
        return device.isCUDA() ? t.to(device) : t;
    }

    /** {@code x w^T} where {@code w} is this rank's chunk of the input dimension: the full product, bfloat16. */
    Tensor columnLinear(Tensor x, Tensor w) {
        return world == 1 ? linear(x, w) : bf16(sum(partial(x, w)));
    }

    /** This rank's float32 share of a product over a sharded input dimension. */
    Tensor partial(Tensor x, Tensor w) {
        return o("aten::mm.dtype", bf16(x), o("aten::t", w), ScalarType.Float);
    }

    /** Sums a float32 tensor over the ranks, in place. */
    Tensor sum(Tensor t) {
        if (world > 1) {
            group.allReduceSumInPlace(rank, t);
        }
        return t;
    }
}

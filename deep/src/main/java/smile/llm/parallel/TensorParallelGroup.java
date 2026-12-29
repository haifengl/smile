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
package smile.llm.parallel;

import java.lang.foreign.MemorySegment;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.atomic.AtomicReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import smile.deep.tensor.Device;
import smile.deep.tensor.Tensor;
import smile.torch.Native;

/**
 * Single-process tensor-parallel group: one {@link ParallelState} and CUDA
 * device per TP rank, plus NCCL (or peer-copy fallback) collectives.
 *
 * <p>When NCCL is available, each rank calls {@link #allReduceSumInPlace} on its
 * own tensor without a host barrier gather. The communicator is retained for
 * future pipeline-parallel send/recv on the same process group.
 *
 * @author Haifeng Li
 */
public final class TensorParallelGroup implements AutoCloseable {
    private static final Logger logger = LoggerFactory.getLogger(TensorParallelGroup.class);

    private final ParallelConfig config;
    private final DeviceMesh mesh;
    private final ParallelState[] states;
    private final Device[] devices;
    /** NCCL communicator handle, or null when using peer-copy fallback. */
    private final MemorySegment ncclComm;
    /** Ranks of the whole communicator; larger than {@link ParallelConfig#tpSize()} when it spans processes. */
    private final int worldSize;
    /** World rank of this process's first local rank. */
    private final int rankOffset;
    private final Tensor[] allReduceSlots;
    private final CyclicBarrier allReduceBarrier;
    private final AtomicReference<RuntimeException> allReduceError = new AtomicReference<>();
    private boolean closed;
    /** One-shot peer-to-peer all-reduce group for small messages (0 = NCCL only). */
    private long customAllReduce;
    private int customAllReduceMaxBytes;

    /**
     * Creates a TP group for the given mesh configuration.
     *
     * @param config process-mesh configuration ({@code ppSize} must be 1 in phase 1).
     */
    public TensorParallelGroup(ParallelConfig config) {
        this.worldSize = config.tpSize();
        this.rankOffset = 0;
        this.config = config;
        this.mesh = new DeviceMesh(config);
        this.states = new ParallelState[config.tpSize()];
        this.devices = new Device[config.tpSize()];
        for (int r = 0; r < config.tpSize(); r++) {
            states[r] = new ParallelState(config, r);
            devices[r] = mesh.device(r);
        }
        this.allReduceSlots = new Tensor[config.tpSize()];
        this.allReduceBarrier = new CyclicBarrier(config.tpSize(), this::runAllReduce);

        MemorySegment comm = MemorySegment.NULL;
        if (config.tpSize() > 1 && devices[0].isCUDA()) {
            int[] idxs = new int[config.tpSize()];
            for (int r = 0; r < config.tpSize(); r++) {
                idxs[r] = devices[r].index();
            }
            comm = Native.ncclCommCreate(idxs);
            if (comm.address() != 0) {
                logger.info("NCCL communicator created for tpSize={} devices={}",
                        config.tpSize(), idxs);
            } else {
                logger.warn("NCCL unavailable — using peer-copy TP all-reduce (tpSize={})",
                        config.tpSize());
            }
        }
        this.ncclComm = (comm.address() == 0) ? null : comm;
    }

    /**
     * A group whose ranks span several processes (and nodes): this process owns the world ranks
     * {@code rankOffset .. rankOffset + localConfig.tpSize() - 1}, one per device of {@code localConfig}, and joins the
     * NCCL communicator identified by {@code uniqueId} (the same 128 bytes in every process, from
     * {@link Native#ncclUniqueId()}). Construction returns once every rank of the world has joined, so all processes must
     * construct their groups concurrently. {@link #allReduceSumInPlace} takes WORLD ranks.
     *
     * @param localConfig the devices of this process (one rank each).
     * @param worldSize   ranks of the whole communicator.
     * @param rankOffset  world rank of this process's first rank.
     * @param uniqueId    the shared NCCL unique id.
     */
    public TensorParallelGroup(ParallelConfig localConfig, int worldSize, int rankOffset, byte[] uniqueId) {
        if (worldSize < localConfig.tpSize() || rankOffset < 0 || rankOffset + localConfig.tpSize() > worldSize) {
            throw new IllegalArgumentException("ranks " + rankOffset + ".." + (rankOffset + localConfig.tpSize() - 1)
                    + " do not fit a world of " + worldSize);
        }
        this.worldSize = worldSize;
        this.rankOffset = rankOffset;
        this.config = localConfig;
        this.mesh = new DeviceMesh(localConfig);
        this.states = new ParallelState[localConfig.tpSize()];
        this.devices = new Device[localConfig.tpSize()];
        int[] idxs = new int[localConfig.tpSize()];
        for (int r = 0; r < localConfig.tpSize(); r++) {
            states[r] = new ParallelState(localConfig, r);
            devices[r] = mesh.device(r);
            idxs[r] = devices[r].index();
        }
        this.allReduceSlots = new Tensor[localConfig.tpSize()];
        this.allReduceBarrier = new CyclicBarrier(localConfig.tpSize(), this::runAllReduce);
        this.ncclComm = Native.ncclCommCreateRanks(idxs, worldSize, rankOffset, uniqueId);
        logger.info("NCCL communicator joined: world ranks {}..{} of {} on devices {}",
                rankOffset, rankOffset + idxs.length - 1, worldSize, java.util.Arrays.toString(idxs));
    }

    /**
     * Enables a one-shot peer-to-peer all-reduce for small float32 messages (about 12 us instead of 40 us for NCCL's ring
     * on 8 A100s); larger messages and other types keep using NCCL. Only for a group whose ranks are all in this process.
     * Every rank must then call {@link #allReduceSumInPlace} in the same order.
     *
     * @return {@code true} if enabled (peer access between all devices is needed).
     */
    public boolean enableCustomAllReduce() {
        if (customAllReduce != 0 || worldSize != states.length || rankOffset != 0 || ncclComm == null) {
            return customAllReduce != 0;
        }
        int[] idx = new int[devices.length];
        for (int i = 0; i < idx.length; i++) {
            idx[i] = devices[i].index();
        }
        customAllReduce = Native.arCreate(idx);
        customAllReduceMaxBytes = Integer.getInteger("smile.allreduce.custom.max.kb", 256) << 10;
        logger.info("custom peer-to-peer all-reduce for messages up to {} KB: {}", customAllReduceMaxBytes >> 10,
                customAllReduce != 0 ? "enabled" : "not available");
        return customAllReduce != 0;
    }

    /**
     * Returns the ranks of the whole communicator (equals {@link #tpSize()} unless it spans processes).
     *
     * @return ranks of the whole communicator (equals {@link #tpSize()} unless it spans processes).
     */
    public int worldSize() {
        return worldSize;
    }

    /**
     * Returns the world rank of this process's first local rank.
     *
     * @return world rank of this process's first local rank.
     */
    public int rankOffset() {
        return rankOffset;
    }

    /**
     * Returns the process-mesh configuration.
     * @return parallel config.
     */
    public ParallelConfig config() {
        return config;
    }

    /**
     * Returns the device mesh for this group.
     * @return device mesh.
     */
    public DeviceMesh mesh() {
        return mesh;
    }

    /**
     * Returns the tensor-parallel size.
     * @return TP size.
     */
    public int tpSize() {
        return config.tpSize();
    }

    /**
     * Returns whether NCCL backs collectives for this group.
     * @return {@code true} when an NCCL communicator was created.
     */
    public boolean hasNccl() {
        return ncclComm != null;
    }

    /**
     * Returns the parallel state for a TP rank.
     *
     * @param tpRank tensor-parallel rank.
     * @return per-rank state.
     */
    public ParallelState state(int tpRank) {
        return states[tpRank];
    }

    /**
     * Returns the CUDA device for a TP rank.
     *
     * @param tpRank tensor-parallel rank.
     * @return device for that rank.
     */
    public Device device(int tpRank) {
        return devices[tpRank];
    }

    /**
     * In-place sum all-reduce. Every TP rank's worker thread must call this
     * with its local tensor (same shape/dtype). No-op when {@code tpSize == 1}.
     *
     * @param tpRank calling rank.
     * @param local  local tensor to reduce in place.
     */
    public void allReduceSumInPlace(int tpRank, Tensor local) {
        if (worldSize <= 1) {
            return;
        }
        tpRank -= rankOffset;   // the collectives index this process's communicators locally
        if (customAllReduce != 0 && local.dtype() == smile.deep.tensor.ScalarType.Float && bytesOf(local) <= customAllReduceMaxBytes
                && Native.arAllReduce(customAllReduce, tpRank, local)) {
            return;
        }
        boolean profile = smile.llm.engine.DecodeForwardProfile.enabled();
        long t0 = profile ? System.nanoTime() : 0L;
        if (ncclComm != null) {
            Native.ncclAllReduceSum(ncclComm, tpRank, local);
            if (profile) {
                smile.llm.engine.DecodeForwardProfile.addNccl(System.nanoTime() - t0);
            }
            return;
        }
        allReduceSlots[tpRank] = local;
        try {
            allReduceBarrier.await();
        } catch (Exception e) {
            RuntimeException err = allReduceError.getAndSet(null);
            if (err != null) {
                throw err;
            }
            throw new RuntimeException("TP all-reduce barrier failed", e);
        } finally {
            allReduceSlots[tpRank] = null;
        }
        if (profile) {
            smile.llm.engine.DecodeForwardProfile.addNccl(System.nanoTime() - t0);
        }
        RuntimeException err = allReduceError.getAndSet(null);
        if (err != null) {
            throw err;
        }
    }

    private static long bytesOf(Tensor t) {
        long n = 4;
        for (long d : t.shape()) {
            n *= d;
        }
        return n;
    }

    private void runAllReduce() {
        try {
            Native.tpAllReduceSum(allReduceSlots);
        } catch (RuntimeException e) {
            allReduceError.set(e);
        }
    }

    /**
     * Broadcasts {@code locals[root]} to every other slot. Caller must supply
     * the full array (one tensor per rank) from a single coordinating thread,
     * or use per-rank buffers that are already filled.
     *
     * @param locals one tensor per TP rank.
     * @param root   source rank whose tensor is copied to the others.
     */
    public void broadcast(Tensor[] locals, int root) {
        if (config.tpSize() <= 1) {
            return;
        }
        if (ncclComm != null) {
            // Each rank must participate; this helper is single-threaded today,
            // so fall back to peer broadcast when called from one thread.
            Native.tpBroadcast(locals, root);
            return;
        }
        Native.tpBroadcast(locals, root);
    }

    /**
     * Releases ranks that wait in a collective for a rank that failed. Collectives fail from then on: the group is
     * only good for {@link #close()}.
     *
     * @return whether waiting ranks could be released.
     */
    public boolean abort() {
        if (closed) {
            return false;
        }
        allReduceBarrier.reset();
        return ncclComm != null && Native.ncclCommAbort(ncclComm);
    }

    @Override
    public void close() {
        if (closed) {
            return;
        }
        closed = true;
        if (customAllReduce != 0) {
            Native.arDestroy(customAllReduce);
            customAllReduce = 0;
        }
        if (ncclComm != null) {
            Native.ncclCommFree(ncclComm);
        }
    }

    /**
     * Returns whether {@link #close()} has been called.
     * @return {@code true} if closed.
     */
    public boolean isClosed() {
        return closed;
    }
}

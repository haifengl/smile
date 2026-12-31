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
package smile.llm.engine;

import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Test;
import smile.llm.ChatCompletion;
import smile.llm.FinishReason;
import smile.llm.GenerationListener;
import smile.llm.LanguageModel;
import smile.llm.Message;
import smile.llm.cache.KvCachePool;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit tests for {@link InferenceEngine} queue / abort / continuous-batching behavior.
 */
public class InferenceEngineTest {

    @Test
    public void testGivenSubmitWhenCompletedThenReturnsCompletion() throws Exception {
        try (var engine = new InferenceEngine(new StubExecutor(), 2)) {
            var handle = engine.submit(GenerationRequest.ofTokens(
                    new int[]{1, 2, 3}, 4, 0.0, 0.9, false, 0, null));
            ChatCompletion c = handle.future().get(5, TimeUnit.SECONDS);
            assertEquals("ok", c.content());
            assertEquals(FinishReason.stop, c.reason());
        }
    }

    @Test
    public void testGivenQueuedAbortWhenDrainedThenCancelled() throws Exception {
        StubExecutor stub = new StubExecutor();
        stub.blockFirst = true;
        try (var engine = new InferenceEngine(stub, 1)) {
            var first = engine.submit(GenerationRequest.ofTokens(
                    new int[]{1}, 2, 0.0, 0.9, false, 0, null));
            var second = engine.submit(GenerationRequest.ofTokens(
                    new int[]{2}, 2, 0.0, 0.9, false, 0, null));
            stub.awaitStarted(2, TimeUnit.SECONDS);
            second.abort();
            stub.release();
            first.future().get(5, TimeUnit.SECONDS);
            assertTrue(second.future().isCompletedExceptionally());
            try {
                second.future().get(1, TimeUnit.SECONDS);
                fail("expected cancellation");
            } catch (Exception e) {
                assertTrue(e.getCause() instanceof CancellationException
                        || e instanceof CancellationException);
            }
        }
    }

    @Test
    public void testGivenRunningAbortWhenCancelRequestedThenStopsCooperatively() throws Exception {
        StubExecutor stub = new StubExecutor();
        stub.loopUntilCancel = true;
        try (var engine = new InferenceEngine(stub, 1)) {
            var handle = engine.submit(GenerationRequest.ofTokens(
                    new int[]{1}, 100, 0.0, 0.9, false, 0, null));
            stub.awaitStarted(2, TimeUnit.SECONDS);
            handle.abort();
            try {
                handle.future().get(5, TimeUnit.SECONDS);
                fail("expected cancellation");
            } catch (Exception e) {
                Throwable c = e.getCause() != null ? e.getCause() : e;
                assertTrue(c instanceof CancellationException, "got " + c);
            }
            assertTrue(stub.steps.get() < 50,
                    "cooperative cancel should stop well before 50 steps, got " + stub.steps.get());
        }
    }

    @Test
    public void testGivenMaxInFlightWhenConfiguredThenExposed() {
        try (var engine = new InferenceEngine(new StubExecutor(), 4)) {
            assertEquals(4, engine.maxInFlight());
            assertEquals(0L, engine.admitCoalesceMs());
        }
    }

    @Test
    public void testGivenIdleAdmitCoalesceWhenStaggeredSubmitThenFirstBindAfterSecond()
            throws Exception {
        // Given – long idle coalesce so CI scheduling jitter cannot outrun the window
        // (a short Thread.sleep before the second submit used to overshoot 200ms under load).
        StepStub stub = new StepStub();
        stub.blockDecode = true;
        try (var engine = new InferenceEngine(stub, 2, 2, 64, 5_000, 2_000L)) {
            assertEquals(2_000L, engine.admitCoalesceMs());
            // When – first request alone must stay unbound while coalesce holds
            engine.submit(GenerationRequest.ofTokens(
                    new int[]{1, 2}, 3, 0.0, 0.9, false, 0, null));
            long holdDeadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(150);
            while (System.nanoTime() < holdDeadline) {
                assertEquals(0L, stub.firstBindNs.get(),
                        "first request bound before coalesce cohort formed");
                Thread.sleep(5);
            }
            long secondSubmitNs = System.nanoTime();
            engine.submit(GenerationRequest.ofTokens(
                    new int[]{3, 4}, 3, 0.0, 0.9, false, 0, null));
            stub.awaitDecode(5, TimeUnit.SECONDS);
            // Then – first bind waited for the second arrival (cohort form)
            assertTrue(stub.firstBindNs.get() > 0, "expected bind");
            assertTrue(stub.firstBindNs.get() >= secondSubmitNs,
                    "first bind should be after second submit under coalesce");
            assertTrue(stub.maxConcurrentBound.get() >= 2,
                    "expected both bound before decode, got " + stub.maxConcurrentBound.get());
            stub.releaseDecode();
        }
    }

    @Test
    public void testGivenStepApiWhenTwoRequestsThenBothComplete() throws Exception {
        // Given – hold the first decode step (and keep it non-stop) so scheduling jitter
        // between the two submits cannot let the first request finish before the second binds.
        StepStub stub = new StepStub();
        stub.blockDecode = true;
        stub.nonStopDecodeCalls = 1;
        try (var engine = new InferenceEngine(stub, 2, 2, 64, 5_000)) {
            // When
            var a = engine.submit(GenerationRequest.ofTokens(
                    new int[]{1, 2}, 3, 0.0, 0.9, false, 0, null));
            var b = engine.submit(GenerationRequest.ofTokens(
                    new int[]{3, 4}, 3, 0.0, 0.9, false, 0, null));
            stub.awaitDecode(5, TimeUnit.SECONDS);
            stub.releaseDecode();
            ChatCompletion ca = a.future().get(10, TimeUnit.SECONDS);
            ChatCompletion cb = b.future().get(10, TimeUnit.SECONDS);
            // Then
            assertEquals(FinishReason.stop, ca.reason());
            assertEquals(FinishReason.stop, cb.reason());
            assertTrue(stub.maxConcurrentBound.get() >= 2,
                    "expected overlapping binds, got " + stub.maxConcurrentBound.get());
            assertTrue(stub.decodeCalls.get() >= 1);
        }
    }

    @Test
    public void testGivenStepApiWhenAbortRunningThenEvicts() throws Exception {
        StepStub stub = new StepStub();
        stub.blockDecode = true;
        try (var engine = new InferenceEngine(stub, 2, 2, 64, 5_000)) {
            var handle = engine.submit(GenerationRequest.ofTokens(
                    new int[]{1, 2}, 50, 0.0, 0.9, false, 0, null));
            stub.awaitDecode(2, TimeUnit.SECONDS);
            handle.abort();
            stub.releaseDecode();
            stub.awaitEvict(1, 5, TimeUnit.SECONDS);
            try {
                handle.future().get(1, TimeUnit.SECONDS);
                fail("expected cancellation");
            } catch (Exception e) {
                Throwable c = e.getCause() != null ? e.getCause() : e;
                assertTrue(c instanceof CancellationException, "got " + c);
            }
            assertTrue(stub.evicted.get() >= 1, "evicted=" + stub.evicted.get());
        }
    }

    @Test
    public void testGivenMinPOfOneWhenSamplingHotThenOnlyTheLikeliestTokenIsDrawn() throws Exception {
        // at this temperature the 16 tokens are nearly equally likely, and one of them stops the reply
        StepStub stub = new StepStub();
        stub.nonStopDecodeCalls = 100;
        try (var engine = new InferenceEngine(stub, 2, 2, 64, 5_000)) {
            var request = GenerationRequest.ofTokens(new int[]{1, 2}, 16, 1e6, 1.0, false, 0, null).withMinP(1.0);
            ChatCompletion c = engine.submit(request).future().get(10, TimeUnit.SECONDS);
            assertEquals(FinishReason.length, c.reason());
        }
    }

    @Test
    public void testGivenMinPWhenTheExecutorCannotSpeculateItThenItDecodesPlainly() throws Exception {
        for (double minp : new double[]{0.0, 0.5}) {
            var rounds = new AtomicInteger();
            StepStub stub = new StepStub() {
                @Override public int[][] speculateStep(int[] requestIds, int[] lastTokens, int[] positions,
                                                       int numDrafts, double temperature, double topp) {
                    rounds.incrementAndGet();
                    return new int[][]{{2}};
                }
            };
            stub.nonStopDecodeCalls = 0;
            try (var engine = new InferenceEngine(stub, 2, 2, 64, 5_000)) {
                var request = GenerationRequest.ofTokens(new int[]{1, 2}, 8, 1.0, 1.0, false, 0, null, null, true, 2)
                        .withMinP(minp);
                engine.submit(request).future().get(10, TimeUnit.SECONDS);
            }
            assertEquals(minp == 0, rounds.get() > 0, "speculative rounds with min_p " + minp);
        }
    }

    @Test
    public void testGivenLogitsWhenMinPFiltersThenTokensBelowTheThresholdAreDropped() {
        // probabilities at temperature 1: 0.5, 0.3, 0.15, 0.05
        float[] logits = {(float) Math.log(0.5), (float) Math.log(0.3), (float) Math.log(0.15), (float) Math.log(0.05)};
        try (var in = smile.deep.tensor.Tensor.of(logits, 1, 4);
             var kept = Sampling.minP(in, 1.0, 0.25);
             var hot = Sampling.minP(in, 2.0, 0.25)) {
            for (int i = 0; i < 4; i++) {
                assertEquals(i < 3, Float.isFinite(kept.getFloat(0, i)), "token " + i);
                // a higher temperature flattens the probabilities, so that all pass
                assertTrue(Float.isFinite(hot.getFloat(0, i)), "token " + i);
            }
        }
        assertThrows(IllegalArgumentException.class,
                () -> GenerationRequest.ofTokens(new int[]{1}, 1, 1.0, 1.0, false, 0, null).withMinP(1.5));
    }

    /**
     * CPU step-API stub that returns peaked logits so greedy sampling is deterministic.
     */
    static class StepStub implements ModelExecutor {
        final AtomicInteger nextId = new AtomicInteger(1);
        final AtomicInteger bound = new AtomicInteger();
        final AtomicInteger maxConcurrentBound = new AtomicInteger();
        final AtomicInteger decodeCalls = new AtomicInteger();
        final AtomicInteger evicted = new AtomicInteger();
        final AtomicLong firstBindNs = new AtomicLong();
        volatile boolean blockDecode;
        volatile int nonStopDecodeCalls;
        private final Object decodeLock = new Object();
        private boolean decodeStarted;
        private boolean decodeReleased;

        void awaitDecode(long timeout, TimeUnit unit) throws InterruptedException {
            long deadline = System.nanoTime() + unit.toNanos(timeout);
            synchronized (decodeLock) {
                while (!decodeStarted) {
                    long rem = deadline - System.nanoTime();
                    if (rem <= 0) {
                        throw new InterruptedException("timeout waiting for decode");
                    }
                    decodeLock.wait(rem / 1_000_000L, (int) (rem % 1_000_000L));
                }
            }
        }

        void awaitEvict(int min, long timeout, TimeUnit unit) throws InterruptedException {
            long deadline = System.nanoTime() + unit.toNanos(timeout);
            while (evicted.get() < min) {
                long rem = deadline - System.nanoTime();
                if (rem <= 0) {
                    throw new InterruptedException(
                            "timeout waiting for evict (got " + evicted.get() + ")");
                }
                Thread.sleep(Math.min(20L, Math.max(1L, rem / 1_000_000L)));
            }
        }

        void releaseDecode() {
            synchronized (decodeLock) {
                decodeReleased = true;
                decodeLock.notifyAll();
            }
        }

        private smile.deep.tensor.Tensor peakedLogits(int batch, int tokenId) {
            float[] data = new float[batch * 16];
            for (int b = 0; b < batch; b++) {
                data[b * 16 + tokenId] = 10f;
            }
            return smile.deep.tensor.Tensor.of(data, batch, 16);
        }

        @Override public boolean supportsStepApi() { return true; }
        @Override public LanguageModel model() {
            return new LanguageModel() {
                @Override public String family() { return "test/step"; }
                @Override public String name() { return "step"; }
                @Override public int maxSeqLen() { return 64; }
                @Override public int[] encodeChat(Message... dialog) { return new int[]{1}; }
                @Override
                public ChatCompletion generate(int[] prompt, int maxGenLen, double temperature,
                                               double topp, boolean logprobs, long seed,
                                               GenerationListener listener,
                                               BooleanSupplier cancelRequested) {
                    throw new UnsupportedOperationException();
                }
                @Override
                public ChatCompletion chat(Message[] dialog, int maxGenLen, double temperature,
                                           double topp, boolean logprobs, long seed,
                                           GenerationListener listener,
                                           BooleanSupplier cancelRequested) {
                    throw new UnsupportedOperationException();
                }
            };
        }
        @Override public KvCachePool kvCachePool() { return null; }
        @Override public int padToken() { return 0; }
        @Override public int[] stopTokens() { return new int[]{2}; }
        @Override public String decode(int[] tokens) { return "ok"; }
        @Override public String tryDecode(int[] tokens, boolean skipSpecial) { return "ok"; }
        @Override public int bind(int[] prompt, int totalCapacity) {
            firstBindNs.compareAndSet(0L, System.nanoTime());
            int n = bound.incrementAndGet();
            maxConcurrentBound.updateAndGet(m -> Math.max(m, n));
            return nextId.getAndIncrement();
        }
        @Override public int prefixLen(int requestId) { return 0; }
        @Override public smile.deep.tensor.Tensor prefill(int requestId, int[] prompt, int prefixLen) {
            return peakedLogits(1, 9);
        }
        @Override public smile.deep.tensor.Tensor prefillChunk(int requestId, int[] prompt, int from, int to) {
            if (to < prompt.length) {
                return null;
            }
            return peakedLogits(1, 9);
        }
        @Override public smile.deep.tensor.Tensor decodeStep(int[] requestIds, int[] lastTokens, int[] positions) {
            int call = decodeCalls.incrementAndGet();
            synchronized (decodeLock) {
                decodeStarted = true;
                decodeLock.notifyAll();
                while (blockDecode && !decodeReleased) {
                    try {
                        decodeLock.wait(50);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
            }
            return peakedLogits(requestIds.length, call <= nonStopDecodeCalls ? 9 : 2);
        }
        @Override public void finish(int requestId, int[] sequenceTokens) {
            bound.decrementAndGet();
        }
        @Override public void evict(int requestId) {
            evicted.incrementAndGet();
            bound.decrementAndGet();
        }
    }

    /** Records the token ranges the engine asks the executor to replay and to prefill after a prefix hit. */
    static final class PrefixHitStub extends StepStub {
        final int matched;
        final java.util.List<int[]> warm = java.util.Collections.synchronizedList(new java.util.ArrayList<>());
        final java.util.List<int[]> chunks = java.util.Collections.synchronizedList(new java.util.ArrayList<>());

        PrefixHitStub(int matched) {
            this.matched = matched;
        }

        @Override public int prefixLen(int requestId) { return matched; }
        @Override public void warmPrefix(int requestId, int[] prompt, int prefixLen) {
            warm.add(new int[]{0, prefixLen});
        }
        @Override public smile.deep.tensor.Tensor prefillChunk(int requestId, int[] prompt, int from, int to) {
            chunks.add(new int[]{from, to});
            return super.prefillChunk(requestId, prompt, from, to);
        }
    }

    /** StepStub that prefills whole prompts together and records the group sizes. */
    static final class BatchedPrefillStub extends StepStub {
        final java.util.List<Integer> groups = java.util.Collections.synchronizedList(new java.util.ArrayList<>());
        final AtomicInteger singles = new AtomicInteger();

        @Override public boolean supportsBatchedPrefill() { return true; }
        @Override public smile.deep.tensor.Tensor[] prefillBatch(int[] requestIds, int[][] prompts) {
            groups.add(requestIds.length);
            smile.deep.tensor.Tensor[] out = new smile.deep.tensor.Tensor[requestIds.length];
            for (int i = 0; i < out.length; i++) {
                out[i] = prefill(requestIds[i], prompts[i], 0);
            }
            return out;
        }
        @Override public smile.deep.tensor.Tensor prefillChunk(int requestId, int[] prompt, int from, int to) {
            singles.incrementAndGet();
            return super.prefillChunk(requestId, prompt, from, to);
        }
    }

    @Test
    public void testGivenEqualMediaPromptsWithoutMediaReuseWhenAdmittedThenTheirKvKeysDiffer() throws Exception {
        var keys = new java.util.concurrent.CopyOnWriteArrayList<int[]>();
        var stub = new StepStub() {
            @Override public int bind(int[] prompt, int totalCapacity) {
                keys.add(prompt.clone());
                return super.bind(prompt, totalCapacity);
            }
            @Override public smile.deep.tensor.Tensor prefillMultimodal(int requestId, MultimodalPrompt prompt,
                                                                        int from, int to) {
                return prefillChunk(requestId, prompt.inputIds(), from, to);
            }
        };
        // Different images of one size give the same ids.
        MultimodalPrompt media = new MultimodalPrompt() {
            @Override public int[] inputIds() { return new int[]{1, 7, 7, 3}; }
            @Override public boolean hasVision() { return true; }
        };
        try (var engine = new InferenceEngine(stub, 4, 4, 64, 5_000, 0L)) {
            for (int i = 0; i < 2; i++) {
                engine.submit(GenerationRequest.ofMultimodal(media, 3, 0.0, 0.9, false, 0, null, null, false, 0))
                        .future().get(10, TimeUnit.SECONDS);
            }
        }
        assertEquals(2, keys.size());
        assertEquals(4, keys.get(0).length);
        assertNotEquals(keys.get(0)[0], keys.get(1)[0]);
        assertArrayEquals(new int[]{1, 7, 7, 3}, media.inputIds());
    }

    @Test
    public void testGivenSeveralWaitingPromptsWhenModelBatchesPrefillThenTheyArePrefilledTogether() throws Exception {
        var stub = new BatchedPrefillStub();
        try (var engine = new InferenceEngine(stub, 4, 4, 64, 5_000, 300L)) {
            var handles = new java.util.ArrayList<GenerationHandle>();
            for (int i = 0; i < 4; i++) {
                handles.add(engine.submit(GenerationRequest.ofTokens(
                        new int[]{1, 2, 3 + i}, 3, 0.0, 0.9, false, 0, null)));
            }
            for (var h : handles) {
                assertEquals("ok", h.future().get(10, TimeUnit.SECONDS).content());
            }
        }
        int batched = stub.groups.stream().mapToInt(Integer::intValue).sum();
        assertTrue(stub.groups.stream().anyMatch(g -> g >= 2), "groups=" + stub.groups);
        assertEquals(4, batched + stub.singles.get(), "every prompt prefilled exactly once");
    }

    @Test
    public void testGivenFullPromptPrefixHitWhenAdmittedThenReplayEndsWhereChunkedPrefillStarts() throws Exception {
        // a prompt that is exactly one page: the radix match covers all of it
        int[] prompt = new int[16];
        java.util.Arrays.fill(prompt, 5);
        var stub = new PrefixHitStub(16);
        try (var engine = new InferenceEngine(stub, 2, 2, 64, 5_000)) {
            engine.submit(GenerationRequest.ofTokens(prompt, 2, 0.0, 0.9, false, 0, null))
                    .future().get(5, TimeUnit.SECONDS);
        }
        assertEquals(1, stub.warm.size());
        assertEquals(1, stub.chunks.size());
        // the last token is prefilled to get logits, so the replay must stop before it: no token is applied twice
        assertEquals(15, stub.warm.get(0)[1], "replay length");
        assertEquals(15, stub.chunks.get(0)[0], "prefill start");
        assertEquals(16, stub.chunks.get(0)[1]);
    }

    @Test
    public void testGivenPartialPrefixHitWhenAdmittedThenReplayEqualsMatchAndPrefillContinues() throws Exception {
        int[] prompt = new int[22];
        java.util.Arrays.fill(prompt, 5);
        var stub = new PrefixHitStub(16);
        try (var engine = new InferenceEngine(stub, 2, 2, 64, 5_000)) {
            engine.submit(GenerationRequest.ofTokens(prompt, 2, 0.0, 0.9, false, 0, null))
                    .future().get(5, TimeUnit.SECONDS);
        }
        assertEquals(16, stub.warm.get(0)[1]);
        assertEquals(16, stub.chunks.get(0)[0]);
    }

    /** Minimal ModelExecutor that does not touch CUDA (generate fallback). */
    static final class StubExecutor implements ModelExecutor {
        volatile boolean blockFirst;
        volatile boolean loopUntilCancel;
        final AtomicInteger steps = new AtomicInteger();
        private final Object lock = new Object();
        private boolean started;
        private boolean released;

        void awaitStarted(long timeout, TimeUnit unit) throws InterruptedException {
            long deadline = System.nanoTime() + unit.toNanos(timeout);
            synchronized (lock) {
                while (!started) {
                    long rem = deadline - System.nanoTime();
                    if (rem <= 0) {
                        throw new InterruptedException("timeout waiting for start");
                    }
                    lock.wait(rem / 1_000_000L, (int) (rem % 1_000_000L));
                }
            }
        }

        void release() {
            synchronized (lock) {
                released = true;
                lock.notifyAll();
            }
        }

        @Override
        public LanguageModel model() {
            return new LanguageModel() {
                @Override public String family() { return "test/stub"; }
                @Override public String name() { return "stub"; }
                @Override public int maxSeqLen() { return 128; }
                @Override public int[] encodeChat(Message... dialog) { return new int[]{1}; }

                @Override
                public ChatCompletion generate(int[] prompt, int maxGenLen, double temperature,
                                               double topp, boolean logprobs, long seed,
                                               GenerationListener listener,
                                               BooleanSupplier cancelRequested) {
                    synchronized (lock) {
                        started = true;
                        lock.notifyAll();
                    }
                    if (loopUntilCancel) {
                        for (int i = 0; i < 10_000; i++) {
                            if (cancelRequested != null && cancelRequested.getAsBoolean()) {
                                throw new CancellationException("aborted");
                            }
                            steps.incrementAndGet();
                            try {
                                Thread.sleep(5);
                            } catch (InterruptedException e) {
                                Thread.currentThread().interrupt();
                                throw new CancellationException("aborted");
                            }
                        }
                        fail("cancel never observed");
                    }
                    if (blockFirst) {
                        synchronized (lock) {
                            while (!released) {
                                try {
                                    lock.wait(100);
                                } catch (InterruptedException e) {
                                    Thread.currentThread().interrupt();
                                    break;
                                }
                            }
                        }
                        blockFirst = false;
                    }
                    if (listener != null) {
                        listener.onInputTokens(prompt.length);
                        listener.onGeneratedTokens(1);
                    }
                    return new ChatCompletion("stub", "ok", prompt, new int[]{9},
                            FinishReason.stop, null);
                }

                @Override
                public ChatCompletion chat(Message[] dialog, int maxGenLen, double temperature,
                                           double topp, boolean logprobs, long seed,
                                           GenerationListener listener,
                                           BooleanSupplier cancelRequested) {
                    return generate(encodeChat(dialog), maxGenLen, temperature, topp,
                            logprobs, seed, listener, cancelRequested);
                }
            };
        }

        @Override public KvCachePool kvCachePool() { return null; }
        @Override public int padToken() { return 0; }
        @Override public int[] stopTokens() { return new int[]{2}; }
        @Override public String decode(int[] tokens) { return ""; }
        @Override public String tryDecode(int[] tokens, boolean skipSpecial) { return ""; }

        @Override public boolean supportsStepApi() { return false; }
        @Override public int bind(int[] prompt, int totalCapacity) {
            throw new UnsupportedOperationException();
        }
        @Override public int prefixLen(int requestId) { return 0; }
        @Override public smile.deep.tensor.Tensor prefill(int requestId, int[] prompt, int prefixLen) {
            throw new UnsupportedOperationException();
        }
        @Override public smile.deep.tensor.Tensor decodeStep(int[] requestIds, int[] lastTokens, int[] positions) {
            throw new UnsupportedOperationException();
        }
        @Override public void finish(int requestId, int[] sequenceTokens) {}
        @Override public void evict(int requestId) {}
    }

    /** StepStub that records which requests go through speculation and which through plain decode. */
    static final class SpecStub extends StepStub {
        final java.util.Set<Integer> speculated = java.util.concurrent.ConcurrentHashMap.newKeySet();
        final java.util.Set<Integer> plainDecoded = java.util.concurrent.ConcurrentHashMap.newKeySet();
        final java.util.Map<Integer, Integer> firstPromptToken = new java.util.concurrent.ConcurrentHashMap<>();

        @Override
        public int bind(int[] prompt, int totalCapacity) {
            int id = super.bind(prompt, totalCapacity);
            firstPromptToken.put(id, prompt[0]);
            return id;
        }

        @Override
        public int[][] speculateStep(int[] requestIds, int[] lastTokens, int[] positions,
                                     int numDrafts, double temperature, double topp) {
            int[][] out = new int[requestIds.length][];
            for (int i = 0; i < requestIds.length; i++) {
                speculated.add(requestIds[i]);
                out[i] = new int[]{9, 9};
            }
            return out;
        }

        @Override
        public smile.deep.tensor.Tensor decodeStep(int[] requestIds, int[] lastTokens, int[] positions) {
            for (int id : requestIds) {
                plainDecoded.add(id);
            }
            return super.decodeStep(requestIds, lastTokens, positions);
        }
    }

    @Test
    public void testGivenMoreSpeculativeRequestsThanSlotsWhenRunThenFirstKSpeculateStickilyAndRestDecodePlain()
            throws Exception {
        // Given – 2 speculation slots, 4 speculative-flagged requests, all in flight together
        SpecStub stub = new SpecStub();
        try (var engine = new InferenceEngine(stub, 4, 4, 64, 5_000, 300L)) {
            engine.setMaxSpeculativeConcurrency(2);
            var handles = new java.util.ArrayList<GenerationHandle>();
            for (int i = 0; i < 4; i++) {
                handles.add(engine.submit(GenerationRequest.ofTokens(
                        new int[]{1, 2, 3}, 12, 0.0, 0.9, false, 0, null, null, true, 2)));
            }
            for (var h : handles) {
                h.future().get(10, TimeUnit.SECONDS);
            }
            // Then – only the first two admitted requests ever speculated; the other two were
            // served entirely by plain batched decode (a speculating request may still take a
            // plain step for its last token or two, when no full draft window fits).
            assertEquals(java.util.Set.of(1, 2), stub.speculated, "speculated=" + stub.speculated);
            assertTrue(stub.plainDecoded.containsAll(java.util.Set.of(3, 4)),
                    "non-slot requests must be plain-decoded: " + stub.plainDecoded);
        }
    }

    @Test
    public void testGivenSeededSampledRequestWhenSpeculativeThenItDecodesPlainWhileGreedyOnesSpeculate()
            throws Exception {
        SpecStub stub = new SpecStub();
        try (var engine = new InferenceEngine(stub, 4, 4, 64, 5_000, 300L)) {
            engine.setMaxSpeculativeConcurrency(4);
            // The seeded sampled request is the one whose prompt starts with token 7.
            var h1 = engine.submit(GenerationRequest.ofTokens(
                    new int[]{1, 2, 3}, 12, 0.0, 0.9, false, 0, null, null, true, 2));
            var h2 = engine.submit(GenerationRequest.ofTokens(
                    new int[]{7, 2, 3}, 12, 0.7, 0.9, false, 1234, null, null, true, 2));
            var h3 = engine.submit(GenerationRequest.ofTokens(
                    new int[]{4, 2, 3}, 12, 0.0, 0.9, false, 0, null, null, true, 2));
            h1.future().get(10, TimeUnit.SECONDS);
            h2.future().get(10, TimeUnit.SECONDS);
            h3.future().get(10, TimeUnit.SECONDS);
            assertEquals(2, stub.speculated.size(), "speculated=" + stub.speculated);
            for (int id : stub.speculated) {
                assertNotEquals(7, stub.firstPromptToken.get(id),
                        "the seeded sampled request must never speculate");
            }
            for (int id : stub.firstPromptToken.keySet()) {
                if (stub.firstPromptToken.get(id) == 7) {
                    assertTrue(stub.plainDecoded.contains(id), "seeded request must plain-decode");
                }
            }
        }
    }

    @Test
    public void testGivenOneRequestWhoseDeliveryFailsWhenSpeculativeBatchThenOthersStillComplete()
            throws Exception {
        // A disconnected client closes its response publisher, so delivering its next token throws
        // ("Closed"). That must end only that request, not every request in the speculative batch.
        SpecStub stub = new SpecStub();
        try (var engine = new InferenceEngine(stub, 4, 4, 64, 5_000, 300L)) {
            engine.setMaxSpeculativeConcurrency(4);
            // Healthy through prefill (call 1) and the start of speculation, then the client
            // "disconnects": delivery fails inside a speculative round (call 3 and later).
            final AtomicInteger delivered = new AtomicInteger();
            GenerationListener broken = new GenerationListener() {
                @Override
                public void onGeneratedTokens(int count) {
                    if (delivered.incrementAndGet() >= 3) {
                        throw new IllegalStateException("Closed");
                    }
                }
            };
            var good1 = engine.submit(GenerationRequest.ofTokens(
                    new int[]{1, 2, 3}, 20, 0.0, 0.9, false, 0, null, null, true, 2));
            var bad = engine.submit(GenerationRequest.ofTokens(
                    new int[]{4, 2, 3}, 20, 0.0, 0.9, false, 0, broken, null, true, 2));
            var good2 = engine.submit(GenerationRequest.ofTokens(
                    new int[]{5, 2, 3}, 20, 0.0, 0.9, false, 0, null, null, true, 2));
            assertNotNull(good1.future().get(10, TimeUnit.SECONDS), "first healthy request must complete");
            assertNotNull(good2.future().get(10, TimeUnit.SECONDS), "second healthy request must complete");
            assertFalse(good1.future().isCompletedExceptionally());
            assertFalse(good2.future().isCompletedExceptionally());
            assertTrue(bad.future().isCompletedExceptionally()
                            || bad.future().get(10, TimeUnit.SECONDS) != null,
                    "the broken request must terminate on its own");
        }
    }

    @Test
    public void testGivenIdleEngineWhenBindThrowsKvCacheExhaustedThenFailsImmediatelyWithoutDeadLoop()
            throws Exception {
        // Given – an executor whose bind throws KvCacheExhaustedException even when active is empty
        StepStub stub = new StepStub() {
            @Override
            public int bind(int[] prompt, int totalCapacity) {
                throw new smile.llm.cache.KvCacheExhaustedException(
                        "KV cache exhausted: need " + totalCapacity + " slots, have 32 free");
            }
        };
        try (var engine = new InferenceEngine(stub, 1, 1, 64, 120_000L)) {
            // When
            var handle = engine.submit(GenerationRequest.ofTokens(
                    new int[]{1, 2, 3}, 100, 0.0, 0.9, false, 0, null));

            // Then – fails immediately rather than spinning until admissionTimeoutMs
            ExecutionException ex = assertThrows(ExecutionException.class,
                    () -> handle.future().get(2, TimeUnit.SECONDS));
            assertInstanceOf(smile.llm.cache.KvCacheExhaustedException.class, ex.getCause());
            assertEquals(0, engine.queueSize());
            assertEquals(0, engine.inFlight());
        }
    }

    @Test
    public void testGivenClampedBoundCapacityWhenRequestExceedsPoolThenGeneratesUpToClampedCapacity()
            throws Exception {
        // Given – executor uses speculative step (no native Tensor allocation) and clamps boundCapacity to 6
        StepStub stub = new StepStub() {
            @Override
            public int boundCapacity(int requestId, int desiredCapacity) {
                return Math.min(desiredCapacity, 6);
            }

            @Override
            public smile.deep.tensor.Tensor prefillChunk(int requestId, int[] prompt, int from, int to) {
                return null;
            }

            @Override
            public int[][] speculateStep(int[] requestIds, int[] lastTokens, int[] positions,
                                         int numDrafts, double temperature, double topp) {
                int[][] out = new int[requestIds.length][];
                for (int i = 0; i < requestIds.length; i++) {
                    out[i] = new int[]{9, 9};
                }
                return out;
            }
        };
        try (var engine = new InferenceEngine(stub, 1, 1, 64, 5_000L)) {
            // When – prompt has 4 tokens, requests maxGenLen=50, but bound capacity is 6 (room for 2 tokens)
            var handle = engine.submit(GenerationRequest.ofTokens(
                    new int[]{1, 2, 3, 4}, 50, 0.0, 0.9, false, 0, null, null, true, 2));
            ChatCompletion completion = handle.future().get(5, TimeUnit.SECONDS);

            // Then – stops cleanly at 2 generated tokens with FinishReason.length
            assertEquals(FinishReason.length, completion.reason());
            assertEquals(2, completion.completionTokens().length);
        }
    }
}

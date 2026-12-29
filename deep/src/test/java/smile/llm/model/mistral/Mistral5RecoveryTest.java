package smile.llm.model.mistral;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.function.IntFunction;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import smile.deep.tensor.Device;
import smile.deep.tensor.ScalarType;
import smile.deep.tensor.Tensor;
import smile.torch.Aten;
import smile.torch.Native;

import static org.junit.jupiter.api.Assertions.*;

/**
 * What happens when a GPU rank fails, and what {@code close} frees, on the first 8 blocks of the real model. Opt-in:
 * {@code MISTRAL5_RECOVERY=<gpus>} (at least 2).
 */
public class Mistral5RecoveryTest {
    private static final int LAYERS = 8;
    private static final int[] PROMPT = {1, 1000, 1001, 1002, 1003};

    private static int gpus() {
        int gpus = Integer.parseInt(System.getenv().getOrDefault("MISTRAL5_RECOVERY", "0"));
        Assumptions.assumeTrue(gpus > 1, "set MISTRAL5_RECOVERY");
        return gpus;
    }

    private static Mistral5 load(int gpus) throws IOException {
        Path dir = Path.of(System.getenv().getOrDefault("MISTRAL5_DIR", "model/mistral5-flash"));
        byte[] devices = new byte[gpus];
        for (int i = 0; i < gpus; i++) {
            devices[i] = (byte) i;
        }
        return Mistral5.build(dir.toString(), LAYERS, 4096, devices, 2, false);
    }

    private static int generate(Mistral5 model) {
        return model.generate(PROMPT, 4, 0.0, 1.0, false, 0, null, null).completionTokens().length;
    }

    /** The last rank fails at once; the others run {@code task}, whose collectives wait for it. */
    private static void failLastRank(Mistral5 model, int gpus, IntFunction<Object> task) {
        assertTimeoutPreemptively(Duration.ofSeconds(60), () -> {
            var error = assertThrows(RuntimeException.class, () -> model.onAllRanks(rank -> {
                if (rank == gpus - 1) {
                    throw new IllegalStateException("injected fault");
                }
                return task.apply(rank);
            }));
            assertEquals("injected fault", error.getCause().getMessage());
        });
    }

    /** The failed model refuses work and closes; a new one in the same process works. */
    private static void assertUnusableAndCloses(Mistral5 model, int gpus) {
        assertTimeoutPreemptively(Duration.ofSeconds(240), () -> {
            var error = assertThrows(IllegalStateException.class, () -> generate(model));
            assertTrue(error.getMessage().contains("unusable"), error.getMessage());
            model.close();
            try (Mistral5 next = load(gpus)) {
                assertEquals(4, generate(next));
            }
        });
    }

    @Test
    public void testGivenARankFailsBeforeACollectiveThenTheOthersAreReleased() throws Exception {
        int gpus = gpus();
        Mistral5 model = load(gpus);
        failLastRank(model, gpus, rank -> {
            try (Tensor t = Tensor.zeros(new Tensor.Options().dtype(ScalarType.Float).device(Device.CUDA((byte) rank)),
                    1 << 20)) {
                model.group.allReduceSumInPlace(rank, t);
                return Aten.one("aten::sum", t).doubleValue();      // waits for the all-reduce
            }
        });
        assertUnusableAndCloses(model, gpus);
    }

    @Test
    public void testGivenARankFailsDuringAGraphReplayThenTheOthersAreReleased() throws Exception {
        int gpus = gpus();
        Mistral5 model = load(gpus);
        int id = model.bind(PROMPT, PROMPT.length + 4);
        model.prefill(id, PROMPT, 0).close();
        model.decodeStep(new int[]{id}, new int[]{1000}, new int[]{PROMPT.length}).close();
        Mistral5Model.Session[] sessions = model.sessions.get(id);
        failLastRank(model, gpus, rank -> {
            model.replicas[rank].replay(1001, sessions[rank]).close();
            return rank;
        });
        model.evict(id);
        assertUnusableAndCloses(model, gpus);
    }

    @Test
    public void testGivenEveryRankFailsAlikeThenTheModelStaysUsable() throws Exception {
        int gpus = gpus();
        try (Mistral5 model = load(gpus)) {
            assertThrows(RuntimeException.class, () -> model.onAllRanks(rank -> {
                throw new IllegalStateException("injected fault");
            }));
            assertEquals(4, generate(model));
        }
    }

    @Test
    public void testGivenAClosedModelThenASecondOneReusesItsMemory() throws Exception {
        int gpus = gpus();
        long initial = Native.cudaMemGetInfo(0)[0];
        Mistral5 first = load(gpus);
        generate(first);
        long loaded = Native.cudaMemGetInfo(0)[0];
        first.close();
        try (Mistral5 second = load(gpus)) {
            generate(second);
            long again = Native.cudaMemGetInfo(0)[0];
            System.out.printf("GPU 0 free: %.1f GB, %.1f GB with one model, %.1f GB after close and reload%n",
                    initial / 1e9, loaded / 1e9, again / 1e9);
            assertTrue(loaded - again < (initial - loaded) / 4, "the first model's memory was not reused");
        }
    }
}

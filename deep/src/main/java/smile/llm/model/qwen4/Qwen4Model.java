/*
 * Copyright (c) 2010-2026 Haifeng Li. All rights reserved.
 *
 * SMILE is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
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
package smile.llm.model.qwen4;

import java.io.IOException;
import java.nio.file.Path;
import java.util.function.BiConsumer;
import smile.deep.tensor.Device;
import smile.deep.tensor.ScalarType;
import smile.deep.tensor.Tensor;
import smile.llm.model.deepseek.DeepSeekCheckpoint;
import smile.util.AutoScope;
import static smile.llm.model.qwen4.Qx.*;

/**
 * Qwen4-35B-A3B on one GPU: 40 layers (Gated DeltaNet or sparse full attention) with hyper-connections, an n-gram embedding
 * layer after the first layer's stream is formed, and a MoE with fp8 experts in every layer.
 */
public final class Qwen4Model implements AutoCloseable {
    private final Qwen4ModelArgs args;
    private final DeepSeekCheckpoint ck;
    private final Tensor embed;
    private final Tensor lmHead;
    private final Qwen4Hc[] attnHc;
    private final Qwen4Hc[] mlpHc;
    private final Qwen4Hc mixer;
    private final Qwen4Gdn[] gdn;
    private final Qwen4Attention[] attention;
    private final Qwen4Moe[] moe;
    private final Qwen4Ple ple;
    /** Receives named intermediate activations (tests); may be {@code null}. */
    public volatile BiConsumer<String, Tensor> tap;

    /** The state of one request. */
    public static final class Session {
        private final Object[] layers;
        private final Qwen4Ple.State ple;
        private int position;

        private Session(Object[] layers, Qwen4Ple.State ple) {
            this.layers = layers;
            this.ple = ple;
        }

        /**
         * The number of tokens processed.
         *
         * @return the position of the next token.
         */
        public int position() {
            return position;
        }

        /** Frees the caches and states. */
        public void close() {
            for (Object o : layers) {
                if (o instanceof Qwen4Attention.State a) {
                    a.close();
                } else if (o instanceof Qwen4Gdn.State g) {
                    g.close();
                }
            }
            if (ple != null) {
                ple.close();
            }
        }
    }

    private Qwen4Model(Qwen4ModelArgs args, DeepSeekCheckpoint ck) {
        this.args = args;
        this.ck = ck;
        int n = args.numLayers();
        this.embed = Qx.load(ck, "model.language_model.embed_tokens.weight");
        this.lmHead = Qx.load(ck, "lm_head.weight");
        this.attnHc = new Qwen4Hc[n];
        this.mlpHc = new Qwen4Hc[n];
        this.gdn = new Qwen4Gdn[n];
        this.attention = new Qwen4Attention[n];
        this.moe = new Qwen4Moe[n];
        for (int i = 0; i < n; i++) {
            String p = args.layerPrefix(i);
            attnHc[i] = new Qwen4Hc(ck, p + "attn_hyper_connection.", args, true);
            mlpHc[i] = new Qwen4Hc(ck, p + "mlp_hyper_connection.", args, true);
            if (args.fullAttention()[i]) {
                attention[i] = new Qwen4Attention(ck, p, args);
            } else {
                gdn[i] = new Qwen4Gdn(ck, p, args);
            }
            moe[i] = new Qwen4Moe(ck, p + "mlp.", args);
        }
        this.mixer = new Qwen4Hc(ck, "model.language_model.hyper_connection_mixer.", args, false);
        this.ple = args.pleLayer() < n ? new Qwen4Ple(ck, args) : null;
    }

    /**
     * Loads the model.
     *
     * @param checkpointDir the checkpoint.
     * @param layers        layers to load (0 = all).
     * @param device        the CUDA device index.
     * @return the model.
     * @throws IOException if the checkpoint cannot be read.
     */
    public static Qwen4Model load(String checkpointDir, int layers, byte device) throws IOException {
        Qx.setDevice(Device.CUDA(device));
        Qwen4ModelArgs args = Qwen4ModelArgs.load(Path.of(checkpointDir, "config.json").toFile());
        if (layers > 0 && layers < args.numLayers()) {
            args = args.slice(layers);
        }
        return new Qwen4Model(args, new DeepSeekCheckpoint(Path.of(checkpointDir)));
    }

    /**
     * The hyperparameters.
     *
     * @return the arguments.
     */
    public Qwen4ModelArgs args() {
        return args;
    }

    /**
     * Creates the state of a request.
     *
     * @param capacity the most positions it will hold.
     * @return the session.
     */
    public Session newSession(int capacity) {
        Object[] layers = new Object[args.numLayers()];
        for (int i = 0; i < layers.length; i++) {
            layers[i] = args.fullAttention()[i] ? attention[i].newState(capacity) : gdn[i].newState();
        }
        return new Session(layers, ple == null ? null : ple.newState());
    }

    private void tap(String name, Tensor t) {
        BiConsumer<String, Tensor> sink = tap;
        if (sink != null) {
            sink.accept(name, t);
        }
    }

    /**
     * Runs a chunk of tokens (a prefill chunk or one decode token).
     *
     * @param s   the request state.
     * @param ids the tokens.
     * @return the logits of the last token, {@code [vocab]} float32.
     */
    public Tensor forward(Session s, int[] ids) {
        return forward(s, ids, false);
    }

    /**
     * Runs a chunk of tokens.
     *
     * @param s    the request state.
     * @param ids  the tokens.
     * @param all  whether to return the logits of every token ({@code [T, vocab]}) instead of the last one.
     * @return the logits, float32.
     */
    public Tensor forward(Session s, int[] ids, boolean all) {
        long[] idl = new long[ids.length];
        for (int i = 0; i < ids.length; i++) {
            idl[i] = ids[i];
        }
        AutoScope scope = new AutoScope();
        Tensor.push(scope);
        try {
            Tensor emb = o("aten::embedding", embed, Tensor.of(idl).to(device()));
            tap("embed", emb);
            Tensor x = cat(1, emb, emb, emb, emb);
            for (int l = 0; l < args.numLayers(); l++) {
                AutoScope layerScope = new AutoScope();
                Tensor.push(layerScope);
                try {
                    if (l == args.pleLayer() && ple != null) {
                        x = ple.forward(x, ids, s.ple);
                        tap("ple" + l, x);
                    }
                    Qwen4Hc.Mixed m = attnHc[l].mix(x);
                    tap("attnin" + l, m.block());
                    Tensor a = args.fullAttention()[l]
                            ? attention[l].forward(m.block(), (Qwen4Attention.State) s.layers[l], s.position)
                            : gdn[l].forward(m.block(), (Qwen4Gdn.State) s.layers[l]);
                    tap("attn" + l, a);
                    x = attnHc[l].combine(x, a, m.normed());
                    tap("layer" + l + ".0", x);
                    Qwen4Hc.Mixed m2 = mlpHc[l].mix(x);
                    tap("mlpin" + l, m2.block());
                    Tensor mo = moe[l].forward(m2.block());
                    tap("mlp" + l, mo);
                    x = mlpHc[l].combine(x, mo, m2.normed());
                    x.promoteToParent();
                } finally {
                    Tensor.pop();
                }
            }
            Tensor fin = mixer.mix(x).block();
            tap("final", fin);
            Tensor last = all ? fin : narrow(fin, 0, fin.size(0) - 1, 1);
            Tensor logits = f32(linear(last, lmHead));
            if (!all) {
                logits = reshape(logits, (long) args.vocabSize());
            }
            logits.promoteToParent();
            s.position += ids.length;
            return logits;
        } finally {
            Tensor.pop();
        }
    }

    @Override
    public void close() {
        try {
            ck.close();
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }
}

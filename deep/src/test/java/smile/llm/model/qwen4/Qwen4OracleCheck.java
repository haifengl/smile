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

import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import smile.deep.tensor.Device;
import smile.deep.tensor.ScalarType;
import smile.deep.tensor.Tensor;
import smile.llm.model.deepseek.DeepSeekCheckpoint;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Compares the activations of {@link Qwen4Model} with the per-layer dump of the vLLM implementation
 * ({@code oracle/hooks.py}) and the logits with its prompt logprobs. Usage:
 * {@code Qwen4OracleCheck <checkpoint> <oracle dir> <case> <layers> <device>}; the oracle dir holds
 * {@code oracle_full.json} and {@code <case>/model.safetensors.index.json} + {@code layers.safetensors}.
 *
 * @author Haifeng Li
 */
public class Qwen4OracleCheck {
    public static void main(String[] args) throws Exception {
        String dir = args[0];
        Path oracle = Path.of(args[1]);
        String name = args[2];
        int layers = Integer.parseInt(args[3]);
        byte device = Byte.parseByte(args[4]);
        JsonNode root = new ObjectMapper().readTree(oracle.resolve("oracle_full.json").toFile());
        JsonNode c = root.get(name);
        int[] ids = new int[c.get("ids").size()];
        for (int i = 0; i < ids.length; i++) {
            ids[i] = c.get("ids").get(i).asInt();
        }
        try (DeepSeekCheckpoint ref = new DeepSeekCheckpoint(oracle.resolve(name));
             Qwen4Model model = Qwen4Model.load(dir, layers, device)) {
            Map<String, Tensor> got = new LinkedHashMap<>();
            model.tap = (n, t) -> {
                Tensor copy = t.to(Device.CPU()).to(ScalarType.Float);
                copy.detachFromScopes();
                got.put(n, copy);
            };
            long t0 = System.nanoTime();
            Qwen4Model.Session s = model.newSession(ids.length + 64);
            Tensor logits = model.forward(s, ids, true);
            System.out.printf("forward of %d tokens: %.2f s%n", ids.length, (System.nanoTime() - t0) / 1e9);
            for (var e : got.entrySet()) {
                String key = e.getKey();
                String refName = key;
                Tensor r;
                if (key.startsWith("mlp") && !key.startsWith("mlpin") && ref.has(key + ".routed")) {
                    // routed + sigmoid(gate) * shared, as the layer combines them
                    Tensor routed = ref.get(key + ".routed").to(ScalarType.Float);
                    Tensor shared = ref.get(key + ".shared").to(ScalarType.Float);
                    Tensor sg = ref.get(key + ".shared_gate").to(ScalarType.Float);
                    r = routed.add(shared.mul(smile.torch.Aten.one("aten::sigmoid", sg)));
                } else if (!ref.has(refName)) {
                    System.out.println(key + ": no oracle");
                    continue;
                } else {
                    r = ref.get(refName).to(ScalarType.Float);
                }
                Tensor g = e.getValue();
                double num = 0, den = 0;
                float[] a = g.floatArray();
                float[] b = r.floatArray();
                int n = Math.min(a.length, b.length);
                double worst = 0;
                for (int i = 0; i < n; i++) {
                    double d = a[i] - b[i];
                    num += d * d;
                    den += (double) b[i] * b[i];
                    worst = Math.max(worst, Math.abs(d));
                }
                System.out.printf("%-12s relL2 %.4f  max|d| %.4f  (%d values%s)%n", key, Math.sqrt(num / Math.max(den, 1e-30)), worst, n,
                        a.length == b.length ? "" : ", SIZE MISMATCH " + a.length + " vs " + b.length);
            }
            int vocab = model.args().vocabSize();
            float[] lg = logits.to(Device.CPU()).floatArray();
            JsonNode pl = c.get("prompt_logprobs");
            int n = ids.length;
            double sumAbs = 0;
            int top1 = 0, counted = 0, inTop20 = 0;
            for (int t = 1; t < n; t++) {
                // my log-softmax over the row t-1 at the prompt token t; the oracle's logprob of the same token
                int off = (t - 1) * vocab;
                double max = Double.NEGATIVE_INFINITY;
                int arg = 0;
                for (int i = 0; i < vocab; i++) {
                    if (lg[off + i] > max) {
                        max = lg[off + i];
                        arg = i;
                    }
                }
                double sum = 0;
                for (int i = 0; i < vocab; i++) {
                    sum += Math.exp(lg[off + i] - max);
                }
                double lse = max + Math.log(sum);
                JsonNode row = pl.get(t);
                String key = Integer.toString(ids[t]);
                double mine = lg[off + ids[t]] - lse;
                double theirs = row.get(key).get("logprob").asDouble();
                sumAbs += Math.abs(mine - theirs);
                counted++;
                // the oracle's best token at this position
                int best = -1;
                double bestLp = Double.NEGATIVE_INFINITY;
                for (var e : row.properties()) {
                    double lp = e.getValue().get("logprob").asDouble();
                    if (lp > bestLp) {
                        bestLp = lp;
                        best = Integer.parseInt(e.getKey());
                    }
                }
                top1 += best == arg ? 1 : 0;
                inTop20 += row.has(Integer.toString(arg)) ? 1 : 0;
            }
            System.out.printf("teacher-forced over %d prompt positions: mean |logprob diff| %.4f, top-1 agreement %d/%d, my argmax in the oracle's top-20 %d/%d%n",
                    counted, sumAbs / counted, top1, counted, inTop20, counted);
        }
        Runtime.getRuntime().halt(0);
    }
}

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
import smile.deep.tensor.Device;
import smile.deep.tensor.Tensor;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * The fused decode kernels of one layer against the generic operators on the same input and state (relative L2 error of the
 * output and of the state). Usage: {@code Qwen4LayerCompare <checkpoint> <oracle dir> <case> <device>}.
 *
 * @author Haifeng Li
 */
public class Qwen4LayerCompare {
    static double rel(Tensor a, Tensor b) {
        float[] x = a.to(smile.deep.tensor.ScalarType.Float).to(Device.CPU()).floatArray();
        float[] y = b.to(smile.deep.tensor.ScalarType.Float).to(Device.CPU()).floatArray();
        double d = 0, n = 0;
        for (int i = 0; i < x.length; i++) {
            d += (x[i] - y[i]) * (double) (x[i] - y[i]);
            n += x[i] * (double) x[i];
        }
        return Math.sqrt(d / Math.max(n, 1e-30));
    }

    public static void main(String[] args) throws Exception {
        JsonNode c = new ObjectMapper().readTree(Path.of(args[1], "oracle_full.json").toFile()).get(args[2]);
        int[] ids = new int[c.get("ids").size()];
        for (int i = 0; i < ids.length; i++) {
            ids[i] = c.get("ids").get(i).asInt();
        }
        try (Qwen4Model model = Qwen4Model.load(args[0], 0, Byte.parseByte(args[3]))) {
            Qwen4Model.Session s = model.newSession(ids.length + 64);
            model.forward(s, ids).close();
            int pos = s.position();
            var bf = new Tensor.Options().dtype(smile.deep.tensor.ScalarType.BFloat16).device(smile.deep.tensor.Device.CUDA((byte) 0));
            var fl = new Tensor.Options().dtype(smile.deep.tensor.ScalarType.Float).device(smile.deep.tensor.Device.CUDA((byte) 0));
            for (int l = 0; l < 40; l++) {
                Object st = model.layerState(s, l);
                Tensor x = smile.torch.Aten.one("aten::mul.Scalar", Tensor.randn(bf, 1, 2048), 1.0);
                if (st instanceof Qwen4Attention.State a) {
                    Tensor posF = Tensor.of(new float[]{pos}).to(smile.deep.tensor.Device.CUDA((byte) 0));
                    Tensor posL = Tensor.of(new long[]{pos}).to(smile.deep.tensor.Device.CUDA((byte) 0));
                    model.attentionLayer(l).ensureConstants(a);
                    Qwen4Attention.fusedDecode = false;
                    Tensor o0 = model.attentionLayer(l).decode(x, a, posF, posL, posF);
                    Qwen4Attention.fusedDecode = true;
                    Tensor o1 = model.attentionLayer(l).decode(x, a, posF, posL, posF);
                    System.out.printf("layer %2d attention: output relL2 %.5f%n", l, rel(o0, o1));
                } else if (st instanceof Qwen4Gdn.State g) {
                    Qwen4Gdn.State g0 = new Qwen4Gdn.State(smile.torch.Aten.one("aten::clone", g.conv), smile.torch.Aten.one("aten::clone", g.recurrent));
                    Qwen4Gdn.State g1 = new Qwen4Gdn.State(smile.torch.Aten.one("aten::clone", g.conv), smile.torch.Aten.one("aten::clone", g.recurrent));
                    Qwen4Gdn.fusedDecode = false;
                    Tensor o0 = model.gdnLayer(l).forward(x, g0);
                    Qwen4Gdn.fusedDecode = true;
                    Tensor o1 = model.gdnLayer(l).forward(x, g1);
                    System.out.printf("layer %2d deltanet: output relL2 %.5f, recurrent state %.5f, conv state %.5f%n", l,
                            rel(o0, o1), rel(g0.recurrent, g1.recurrent), rel(g0.conv, g1.conv));
                }
            }
        }
        Runtime.getRuntime().halt(0);
    }
}

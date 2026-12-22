/*
 * Copyright (c) 2010-2026 Haifeng Li. All rights reserved.
 *
 * Smile is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * Smile is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with Smile.  If not, see <https://www.gnu.org/licenses/>.
 */
package smile.deep.tensor;

import java.util.function.Function;
import org.junit.jupiter.api.Test;
import smile.torch.Aten;
import smile.torch.AtenOps;

import static org.junit.jupiter.api.Assertions.*;

/**
 * @author Haifeng Li
 */
public class ParityTest {
    private static void check(String op, int inputs, ParityFixtures.Kind kind, Function<Tensor[], Tensor> fn) {
        try (var fixtures = ParityFixtures.load("ops")) {
            for (String tag : new String[]{"f64", "f32"}) {
                String key = op + "." + tag;
                Tensor[] x = new Tensor[inputs];
                for (int i = 0; i < inputs; i++) x[i] = fixtures.get(key + ".in." + i);
                try (var out = fn.apply(x)) {
                    fixtures.assertClose(key + ".out", out, kind);
                }
            }
        }
    }

    @Test
    void testGivenPyTorchGoldensThenOpsMatch() {
        check("erf", 1, ParityFixtures.Kind.ELEMENTWISE, x -> Aten.one(AtenOps.ERF, x[0]));
        check("std", 1, ParityFixtures.Kind.REDUCTION, x -> Aten.one(AtenOps.STD_DIM, x[0], new long[]{1}));
        check("matmul", 2, ParityFixtures.Kind.REDUCTION, x -> Aten.one("aten::matmul", x[0], x[1]));
        check("conv2d", 2, ParityFixtures.Kind.CONVOLUTION, x -> Aten.one("aten::conv2d", x[0], x[1]));
    }

    @Test
    void testGivenWrongValuesThenAssertCloseFails() {
        try (var fixtures = ParityFixtures.load("ops");
             var wrong = Aten.one("aten::neg", fixtures.get("erf.f64.in.0"))) {
            assertThrows(AssertionError.class,
                    () -> fixtures.assertClose("erf.f64.out", wrong, ParityFixtures.Kind.ELEMENTWISE));
        }
    }
}

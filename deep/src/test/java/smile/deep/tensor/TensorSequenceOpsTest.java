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
package smile.deep.tensor;

import java.util.Optional;
import org.junit.jupiter.api.Test;
import smile.util.AutoScope;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit tests for autograd-safe sequence tensor operations:
 * {@code narrow}, {@code split}, {@code chunk}, {@code squeeze}, {@code tril},
 * {@code flip}, {@code cat}, {@code stack}, {@code pad}, {@code cumsum},
 * {@code logcumsumexp}, {@code solveTriangular}, functional activations,
 * {@code dropout(p, training)}, {@code scaledDotProductAttention} (including GQA),
 * and {@code grad()}.
 */
public class TensorSequenceOpsTest {

    private interface Scope extends AutoCloseable {
        @Override
        void close();
    }

    private static Scope scoped() {
        Tensor.push(new AutoScope());
        return Tensor::pop;
    }

    private static float[] toFloatArray(Tensor t) {
        try (Tensor c = t.contiguous();
             Tensor owned = c.copy()) {
            return owned.floatArray();
        }
    }

    private static void assertArrayClose(float[] expected, float[] actual, float tol, String msg) {
        assertEquals(expected.length, actual.length, msg + " (length mismatch)");
        for (int i = 0; i < expected.length; i++) {
            assertEquals(expected[i], actual[i], tol, msg + " at index " + i);
        }
    }

    // -----------------------------------------------------------------------
    // grad()
    // -----------------------------------------------------------------------

    @Test
    public void testGivenLeafTensorWhenBeforeAndAfterBackwardThenGradReturnsOptional() {
        try (var scope = scoped()) {
            Tensor x = Tensor.of(new float[]{2.0f, -3.0f, 4.0f}, 3).setRequireGrad(true);
            assertTrue(x.grad().isEmpty(), "grad() must be empty before backward()");

            Tensor y = x.mul(x).sum();
            y.backward();

            Optional<Tensor> gx = x.grad();
            assertTrue(gx.isPresent(), "grad() must be present after backward()");
            assertArrayClose(new float[]{4.0f, -6.0f, 8.0f}, toFloatArray(gx.get()), 1e-5f, "d/dx(x^2) = 2x");
        }
    }

    // -----------------------------------------------------------------------
    // narrow, split, chunk
    // -----------------------------------------------------------------------

    @Test
    public void testGivenTensorWhenNarrowedThenValuesAndAutogradFlowOnlyToSlice() {
        try (var scope = scoped()) {
            Tensor x = Tensor.of(new float[]{1, 2, 3, 4, 5, 6}, 2, 3).setRequireGrad(true);
            Tensor view = x.narrow(-1, 1, 2);
            assertArrayEquals(new long[]{2, 2}, view.shape());
            assertArrayClose(new float[]{2, 3, 5, 6}, toFloatArray(view), 1e-6f, "narrow values");

            Tensor loss = view.mul(Tensor.of(new float[]{10, 20, 30, 40}, 2, 2)).sum();
            loss.backward();
            Tensor g = x.grad().orElseThrow();
            assertArrayClose(new float[]{0, 10, 20, 0, 30, 40}, toFloatArray(g), 1e-5f, "narrow grad");
        }
    }

    @Test
    public void testGivenTensorWhenSplitBySizeAndSizesThenChunksAndGradsMatch() {
        try (var scope = scoped()) {
            Tensor x = Tensor.of(new float[]{1, 2, 3, 4, 5}, 1, 5).setRequireGrad(true);
            Tensor[] equalParts = x.split(2, -1);
            assertEquals(3, equalParts.length);
            assertArrayEquals(new long[]{1, 2}, equalParts[0].shape());
            assertArrayEquals(new long[]{1, 2}, equalParts[1].shape());
            assertArrayEquals(new long[]{1, 1}, equalParts[2].shape());
            assertArrayClose(new float[]{5}, toFloatArray(equalParts[2]), 1e-6f, "last split chunk");

            Tensor[] customParts = x.split(new long[]{1, 0, 3, 1}, 1);
            assertEquals(4, customParts.length);
            assertArrayEquals(new long[]{1, 0}, customParts[1].shape());
            assertArrayClose(new float[]{2, 3, 4}, toFloatArray(customParts[2]), 1e-6f, "custom split middle");

            // Weight each part differently and backprop
            Tensor loss = customParts[0].mul(1.0).sum()
                    .add(customParts[2].mul(2.0).sum())
                    .add(customParts[3].mul(3.0).sum());
            loss.backward();
            assertArrayClose(new float[]{1, 2, 2, 2, 3}, toFloatArray(x.grad().orElseThrow()), 1e-5f, "split grad");
        }
    }

    @Test
    public void testGivenTensorWhenChunkedThenMatchesPyTorchChunkSemantics() {
        try (var scope = scoped()) {
            Tensor x = Tensor.of(new float[]{1, 2, 3, 4, 5}, 5).setRequireGrad(true);
            Tensor[] chunks = x.chunk(2, 0);
            assertEquals(2, chunks.length);
            assertArrayEquals(new long[]{3}, chunks[0].shape());
            assertArrayEquals(new long[]{2}, chunks[1].shape());
            assertArrayClose(new float[]{1, 2, 3}, toFloatArray(chunks[0]), 1e-6f, "chunk 0");
            assertArrayClose(new float[]{4, 5}, toFloatArray(chunks[1]), 1e-6f, "chunk 1");

            // More chunks requested than elements yields at most total elements
            Tensor[] many = x.chunk(10, 0);
            assertEquals(5, many.length);

            assertThrows(IllegalArgumentException.class, () -> x.split(0, 0));
            assertThrows(IllegalArgumentException.class, () -> x.split(new long[]{2, 2}, 0));
            assertThrows(IllegalArgumentException.class, () -> x.split(new long[]{-1, 6}, 0));
            assertThrows(IllegalArgumentException.class, () -> x.chunk(0, 0));
            assertThrows(IllegalArgumentException.class, () -> x.chunk(2, 5));
        }
    }

    // -----------------------------------------------------------------------
    // squeeze
    // -----------------------------------------------------------------------

    @Test
    public void testGivenUnitDimsWhenSqueezedThenShapeAndAutogradPreserved() {
        try (var scope = scoped()) {
            Tensor x = Tensor.of(new float[]{1, 2, 3, 4}, 1, 2, 1, 2).setRequireGrad(true);
            Tensor sqAll = x.squeeze();
            assertArrayEquals(new long[]{2, 2}, sqAll.shape());

            Tensor sqDim = x.squeeze(0);
            assertArrayEquals(new long[]{2, 1, 2}, sqDim.shape());

            // Squeezing a non-unit dimension is a no-op in PyTorch
            Tensor sqNoOp = x.squeeze(1);
            assertArrayEquals(new long[]{1, 2, 1, 2}, sqNoOp.shape());

            sqAll.mul(3.0).sum().backward();
            Tensor g = x.grad().orElseThrow();
            assertArrayEquals(new long[]{1, 2, 1, 2}, g.shape());
            assertArrayClose(new float[]{3, 3, 3, 3}, toFloatArray(g), 1e-5f, "squeeze grad");
        }
    }

    // -----------------------------------------------------------------------
    // tril & flip
    // -----------------------------------------------------------------------

    @Test
    public void testGivenMatrixWhenTrilAppliedThenUpperZeroedAndAutogradMasked() {
        try (var scope = scoped()) {
            Tensor x = Tensor.of(new float[]{1, 2, 3, 4, 5, 6, 7, 8, 9}, 3, 3).setRequireGrad(true);
            Tensor lower = x.tril();
            assertArrayClose(new float[]{1, 0, 0, 4, 5, 0, 7, 8, 9}, toFloatArray(lower), 1e-6f, "tril(0)");

            Tensor strictLower = x.tril(-1);
            assertArrayClose(new float[]{0, 0, 0, 4, 0, 0, 7, 8, 0}, toFloatArray(strictLower), 1e-6f, "tril(-1)");

            lower.sum().backward();
            assertArrayClose(new float[]{1, 0, 0, 1, 1, 0, 1, 1, 1}, toFloatArray(x.grad().orElseThrow()), 1e-5f, "tril grad");
        }
    }

    @Test
    public void testGivenTensorWhenFlippedThenReversedAndAutogradReversesGrad() {
        try (var scope = scoped()) {
            Tensor x = Tensor.of(new float[]{1, 2, 3, 4, 5, 6}, 2, 3).setRequireGrad(true);
            Tensor f1 = x.flip(-1);
            assertArrayClose(new float[]{3, 2, 1, 6, 5, 4}, toFloatArray(f1), 1e-6f, "flip(-1)");

            Tensor fBoth = x.flip(0, 1);
            assertArrayClose(new float[]{6, 5, 4, 3, 2, 1}, toFloatArray(fBoth), 1e-6f, "flip(0, 1)");

            Tensor weights = Tensor.of(new float[]{1, 10, 100, 2, 20, 200}, 2, 3);
            f1.mul(weights).sum().backward();
            assertArrayClose(new float[]{100, 10, 1, 200, 20, 2}, toFloatArray(x.grad().orElseThrow()), 1e-5f, "flip grad");
        }
    }

    // -----------------------------------------------------------------------
    // cat, stack, pad
    // -----------------------------------------------------------------------

    @Test
    public void testGivenTensorsWhenCatAndStackThenValuesAndAutogradFlowToAllInputs() {
        try (var scope = scoped()) {
            Tensor a = Tensor.of(new float[]{1, 2, 3, 4}, 2, 2).setRequireGrad(true);
            Tensor b = Tensor.of(new float[]{5, 6, 7, 8}, 2, 2).setRequireGrad(true);

            Tensor c = Tensor.cat(1, a, b);
            assertArrayEquals(new long[]{2, 4}, c.shape());
            assertArrayClose(new float[]{1, 2, 5, 6, 3, 4, 7, 8}, toFloatArray(c), 1e-6f, "cat dim=1");

            Tensor w = Tensor.of(new float[]{1, 1, 2, 2, 1, 1, 2, 2}, 2, 4);
            c.mul(w).sum().backward();
            assertArrayClose(new float[]{1, 1, 1, 1}, toFloatArray(a.grad().orElseThrow()), 1e-5f, "cat grad a");
            assertArrayClose(new float[]{2, 2, 2, 2}, toFloatArray(b.grad().orElseThrow()), 1e-5f, "cat grad b");

            Tensor p = Tensor.of(new float[]{1, 2}, 2).setRequireGrad(true);
            Tensor q = Tensor.of(new float[]{3, 4}, 2).setRequireGrad(true);
            Tensor s = Tensor.stack(0, p, q);
            assertArrayEquals(new long[]{2, 2}, s.shape());
            assertArrayClose(new float[]{1, 2, 3, 4}, toFloatArray(s), 1e-6f, "stack dim=0");

            s.mul(Tensor.of(new float[]{1, 2, 3, 4}, 2, 2)).sum().backward();
            assertArrayClose(new float[]{1, 2}, toFloatArray(p.grad().orElseThrow()), 1e-5f, "stack grad p");
            assertArrayClose(new float[]{3, 4}, toFloatArray(q.grad().orElseThrow()), 1e-5f, "stack grad q");

            assertThrows(IllegalArgumentException.class, () -> Tensor.cat(0));
            assertThrows(IllegalArgumentException.class, () -> Tensor.stack(0));
        }
    }

    @Test
    public void testGivenTensorWhenPaddedThenConstantFillAndAutogradFlowToInnerRegion() {
        try (var scope = scoped()) {
            Tensor x = Tensor.of(new float[]{1, 2, 3, 4}, 2, 2).setRequireGrad(true);
            // Causal-style left padding on last dim: left=2, right=0
            Tensor padded = x.pad(new long[]{2, 0}, -1.0);
            assertArrayEquals(new long[]{2, 4}, padded.shape());
            assertArrayClose(new float[]{-1, -1, 1, 2, -1, -1, 3, 4}, toFloatArray(padded), 1e-6f, "left pad");

            Tensor w = Tensor.of(new float[]{9, 9, 10, 20, 9, 9, 30, 40}, 2, 4);
            padded.mul(w).sum().backward();
            assertArrayClose(new float[]{10, 20, 30, 40}, toFloatArray(x.grad().orElseThrow()), 1e-5f, "pad grad");

            assertThrows(IllegalArgumentException.class, () -> x.pad(new long[]{1, 2, 3}, 0.0));
        }
    }

    // -----------------------------------------------------------------------
    // cumsum & logcumsumexp
    // -----------------------------------------------------------------------

    @Test
    public void testGivenTensorWhenCumsumAppliedThenValuesAndReverseCumsumGradMatch() {
        try (var scope = scoped()) {
            Tensor x = Tensor.of(new float[]{1, 2, 3, 4}, 4).setRequireGrad(true);
            Tensor cs = x.cumsum(0);
            assertArrayClose(new float[]{1, 3, 6, 10}, toFloatArray(cs), 1e-6f, "cumsum");

            // Loss = sum(cs) -> dL/dx_i = (4 - i)
            cs.sum().backward();
            assertArrayClose(new float[]{4, 3, 2, 1}, toFloatArray(x.grad().orElseThrow()), 1e-5f, "cumsum grad");
        }
    }

    @Test
    public void testGivenLargeAndNormalInputsWhenLogcumsumexpAppliedThenStableAndAutogradAccurate() {
        try (var scope = scoped()) {
            // Numerical stability check with large positive values (naive exp would overflow float32)
            Tensor big = Tensor.of(new float[]{1000.0f, 1000.0f, 1001.0f}, 3);
            float[] bigOut = toFloatArray(big.logcumsumexp(0));
            double e0 = 1000.0;
            double e1 = 1000.0 + Math.log(2.0);
            double e2 = 1001.0 + Math.log(1.0 + 2.0 * Math.exp(-1.0));
            assertArrayClose(new float[]{(float) e0, (float) e1, (float) e2}, bigOut, 1e-4f, "stable logcumsumexp");

            // Autograd vs central finite differences
            float[] vals = {0.3f, -0.7f, 1.2f, 0.5f};
            float[] upstream = {0.4f, -0.2f, 0.8f, 1.1f};
            Tensor x = Tensor.of(vals, 4).setRequireGrad(true);
            Tensor y = x.logcumsumexp(0);
            y.mul(Tensor.of(upstream, 4)).sum().backward();
            float[] analytic = toFloatArray(x.grad().orElseThrow());

            float eps = 1e-3f;
            float[] numeric = new float[vals.length];
            for (int i = 0; i < vals.length; i++) {
                float[] plus = vals.clone();
                float[] minus = vals.clone();
                plus[i] += eps;
                minus[i] -= eps;
                float lp = Tensor.of(plus, 4).logcumsumexp(0).mul(Tensor.of(upstream, 4)).sum().floatValue();
                float lm = Tensor.of(minus, 4).logcumsumexp(0).mul(Tensor.of(upstream, 4)).sum().floatValue();
                numeric[i] = (lp - lm) / (2.0f * eps);
            }
            assertArrayClose(numeric, analytic, 2e-3f, "logcumsumexp grad vs finite diff");
        }
    }

    // -----------------------------------------------------------------------
    // solveTriangular
    // -----------------------------------------------------------------------

    @Test
    public void testGivenLowerTriangularSystemWhenSolvedThenResidualZeroAndAutogradMatchesFiniteDiff() {
        try (var scope = scoped()) {
            // Unit-lower-triangular 3x3 matrix L (as used in GatedDeltaNet WY solve)
            float[] aVals = {
                    1.0f, 0.0f, 0.0f,
                    0.4f, 1.0f, 0.0f,
                    -0.3f, 0.5f, 1.0f
            };
            float[] bVals = {
                    1.0f, 2.0f,
                    3.0f, -1.0f,
                    0.5f, 4.0f
            };
            Tensor a = Tensor.of(aVals, 3, 3).setRequireGrad(true);
            Tensor b = Tensor.of(bVals, 3, 2).setRequireGrad(true);

            Tensor x = Tensor.solveTriangular(a, b, false, true, true);
            assertArrayEquals(new long[]{3, 2}, x.shape());

            // Verify A @ X == B
            Tensor recon = a.matmul(x);
            assertArrayClose(bVals, toFloatArray(recon), 1e-5f, "A @ X == B");

            // Autograd gradient check wrt B and lower-strict entries of A
            float[] wVals = {0.5f, -0.3f, 0.7f, 0.2f, -0.4f, 0.9f};
            Tensor w = Tensor.of(wVals, 3, 2);
            x.mul(w).sum().backward();
            float[] gradA = toFloatArray(a.grad().orElseThrow());
            float[] gradB = toFloatArray(b.grad().orElseThrow());

            float eps = 1e-3f;
            for (int i = 0; i < bVals.length; i++) {
                float[] bp = bVals.clone();
                float[] bm = bVals.clone();
                bp[i] += eps;
                bm[i] -= eps;
                float lp = Tensor.solveTriangular(Tensor.of(aVals, 3, 3), Tensor.of(bp, 3, 2), false, true, true)
                        .mul(w).sum().floatValue();
                float lm = Tensor.solveTriangular(Tensor.of(aVals, 3, 3), Tensor.of(bm, 3, 2), false, true, true)
                        .mul(w).sum().floatValue();
                assertEquals((lp - lm) / (2 * eps), gradB[i], 2e-3f, "gradB[" + i + "]");
            }
            // Check strictly lower entries of A: (1,0)=3, (2,0)=6, (2,1)=7
            for (int idx : new int[]{3, 6, 7}) {
                float[] ap = aVals.clone();
                float[] am = aVals.clone();
                ap[idx] += eps;
                am[idx] -= eps;
                float lp = Tensor.solveTriangular(Tensor.of(ap, 3, 3), Tensor.of(bVals, 3, 2), false, true, true)
                        .mul(w).sum().floatValue();
                float lm = Tensor.solveTriangular(Tensor.of(am, 3, 3), Tensor.of(bVals, 3, 2), false, true, true)
                        .mul(w).sum().floatValue();
                assertEquals((lp - lm) / (2 * eps), gradA[idx], 2e-3f, "gradA[" + idx + "]");
            }
        }
    }

    @Test
    public void testGivenUpperRightTriangularSystemWhenSolvedThenXATimesEqualsB() {
        try (var scope = scoped()) {
            // Solve X U = B (upper=true, left=false, unitriangular=false)
            float[] uVals = {
                    2.0f, 1.0f,
                    0.0f, 4.0f
            };
            float[] bVals = {
                    2.0f, 5.0f,
                    6.0f, 11.0f,
                    -4.0f, 2.0f
            };
            Tensor u = Tensor.of(uVals, 2, 2);
            Tensor b = Tensor.of(bVals, 3, 2);
            Tensor x = Tensor.solveTriangular(u, b, true, false, false);
            assertArrayClose(bVals, toFloatArray(x.matmul(u)), 1e-5f, "X @ U == B");
        }
    }

    // -----------------------------------------------------------------------
    // Activations: softplus, sigmoid, logSigmoid, tanh, silu
    // -----------------------------------------------------------------------

    @Test
    public void testGivenInputsWhenFunctionalActivationsCalledThenValuesAndGradsExact() {
        float[] xs = {-2.0f, -0.5f, 0.0f, 0.5f, 2.0f};

        // softplus: y = log(1 + exp(x)), dy/dx = sigmoid(x)
        try (var scope = scoped()) {
            Tensor x = Tensor.of(xs, 5).setRequireGrad(true);
            Tensor y = x.softplus();
            float[] expY = new float[5];
            float[] expG = new float[5];
            for (int i = 0; i < 5; i++) {
                expY[i] = (float) Math.log1p(Math.exp(xs[i]));
                expG[i] = (float) (1.0 / (1.0 + Math.exp(-xs[i])));
            }
            assertArrayClose(expY, toFloatArray(y), 1e-5f, "softplus forward");
            y.sum().backward();
            assertArrayClose(expG, toFloatArray(x.grad().orElseThrow()), 1e-5f, "softplus grad");
        }

        // sigmoid: y = 1/(1+exp(-x)), dy/dx = y*(1-y)
        try (var scope = scoped()) {
            Tensor x = Tensor.of(xs, 5).setRequireGrad(true);
            Tensor y = x.sigmoid();
            float[] expY = new float[5];
            float[] expG = new float[5];
            for (int i = 0; i < 5; i++) {
                double s = 1.0 / (1.0 + Math.exp(-xs[i]));
                expY[i] = (float) s;
                expG[i] = (float) (s * (1.0 - s));
            }
            assertArrayClose(expY, toFloatArray(y), 1e-5f, "sigmoid forward");
            y.sum().backward();
            assertArrayClose(expG, toFloatArray(x.grad().orElseThrow()), 1e-5f, "sigmoid grad");
        }

        // logSigmoid: y = -log(1 + exp(-x)), dy/dx = 1 - sigmoid(x)
        try (var scope = scoped()) {
            Tensor x = Tensor.of(xs, 5).setRequireGrad(true);
            Tensor y = x.logSigmoid();
            float[] expY = new float[5];
            float[] expG = new float[5];
            for (int i = 0; i < 5; i++) {
                double s = 1.0 / (1.0 + Math.exp(-xs[i]));
                expY[i] = (float) Math.log(s);
                expG[i] = (float) (1.0 - s);
            }
            assertArrayClose(expY, toFloatArray(y), 1e-5f, "logSigmoid forward");
            y.sum().backward();
            assertArrayClose(expG, toFloatArray(x.grad().orElseThrow()), 1e-5f, "logSigmoid grad");
        }

        // tanh: y = tanh(x), dy/dx = 1 - tanh^2(x)
        try (var scope = scoped()) {
            Tensor x = Tensor.of(xs, 5).setRequireGrad(true);
            Tensor y = x.tanh();
            float[] expY = new float[5];
            float[] expG = new float[5];
            for (int i = 0; i < 5; i++) {
                double th = Math.tanh(xs[i]);
                expY[i] = (float) th;
                expG[i] = (float) (1.0 - th * th);
            }
            assertArrayClose(expY, toFloatArray(y), 1e-5f, "tanh forward");
            y.sum().backward();
            assertArrayClose(expG, toFloatArray(x.grad().orElseThrow()), 1e-5f, "tanh grad");
        }

        // silu: y = x * sigmoid(x), dy/dx = s * (1 + x * (1 - s))
        try (var scope = scoped()) {
            Tensor x = Tensor.of(xs, 5).setRequireGrad(true);
            Tensor y = x.silu();
            float[] expY = new float[5];
            float[] expG = new float[5];
            for (int i = 0; i < 5; i++) {
                double s = 1.0 / (1.0 + Math.exp(-xs[i]));
                expY[i] = (float) (xs[i] * s);
                expG[i] = (float) (s * (1.0 + xs[i] * (1.0 - s)));
            }
            assertArrayClose(expY, toFloatArray(y), 1e-5f, "silu forward");
            y.sum().backward();
            assertArrayClose(expG, toFloatArray(x.grad().orElseThrow()), 1e-5f, "silu grad");
        }
    }

    // -----------------------------------------------------------------------
    // dropout(p, training) and fixed dropout(p)
    // -----------------------------------------------------------------------

    @Test
    public void testGivenDropoutWhenTrainingFalseVsTrueThenBehaviorAndAutogradCorrect() {
        try (var scope = scoped()) {
            Tensor xEval = Tensor.ones(1000).setRequireGrad(true);
            Tensor yEval = xEval.dropout(0.5, false);
            for (float v : toFloatArray(yEval)) {
                assertEquals(1.0f, v, 1e-6f, "dropout(p, false) must be identity");
            }
            yEval.sum().backward();
            for (float g : toFloatArray(xEval.grad().orElseThrow())) {
                assertEquals(1.0f, g, 1e-6f, "dropout(p, false) grad must be 1");
            }

            // training = true via both dropout(0.5, true) and fixed dropout(0.5)
            Tensor xTrain = Tensor.ones(4000).setRequireGrad(true);
            Tensor yTrain = xTrain.dropout(0.5);
            float[] out = toFloatArray(yTrain);
            int zeros = 0;
            int scaled = 0;
            for (float v : out) {
                if (v == 0.0f) {
                    zeros++;
                } else {
                    assertEquals(2.0f, v, 1e-5f, "surviving element must be scaled by 1/(1-p)");
                    scaled++;
                }
            }
            assertTrue(zeros > 1500 && zeros < 2500, "expected ~50% dropped, got " + zeros);
            assertEquals(4000, zeros + scaled);

            yTrain.sum().backward();
            float[] grad = toFloatArray(xTrain.grad().orElseThrow());
            assertArrayClose(out, grad, 1e-5f, "dropout grad matches mask*scale");

            assertThrows(IllegalArgumentException.class, () -> xEval.dropout(-0.1, true));
            assertThrows(IllegalArgumentException.class, () -> xEval.dropout(1.1, true));
            assertThrows(IllegalArgumentException.class, () -> xEval.dropout(Double.NaN, true));
        }
    }

    // -----------------------------------------------------------------------
    // scaledDotProductAttention (MHA, causal, mask, scale, GQA)
    // -----------------------------------------------------------------------

    private static Tensor referenceAttention(Tensor q, Tensor k, Tensor v,
                                             Tensor mask, boolean isCausal, Double scale) {
        long[] qs = q.shape(); // [B, Hq, L, D]
        long[] ks = k.shape(); // [B, Hkv, S, D]
        long hq = qs[1];
        long hkv = ks[1];
        Tensor kUse = k;
        Tensor vUse = v;
        if (hq != hkv) {
            int repeats = (int) (hq / hkv);
            Tensor[] kRep = new Tensor[(int) hq];
            Tensor[] vRep = new Tensor[(int) hq];
            for (int h = 0; h < hkv; h++) {
                Tensor kh = k.narrow(1, h, 1);
                Tensor vh = v.narrow(1, h, 1);
                for (int r = 0; r < repeats; r++) {
                    kRep[h * repeats + r] = kh;
                    vRep[h * repeats + r] = vh;
                }
            }
            kUse = Tensor.cat(1, kRep);
            vUse = Tensor.cat(1, vRep);
        }
        double s = scale != null ? scale : 1.0 / Math.sqrt(qs[3]);
        Tensor scores = q.matmul(kUse.transpose(-2, -1)).mul(s);
        if (isCausal) {
            long l = qs[2];
            long sl = ks[2];
            float[] m = new float[(int) (l * sl)];
            for (int i = 0; i < l; i++) {
                for (int j = 0; j < sl; j++) {
                    m[(int) (i * sl + j)] = (j <= i) ? 0.0f : Float.NEGATIVE_INFINITY;
                }
            }
            scores = scores.add(Tensor.of(m, 1, 1, l, sl));
        }
        if (mask != null) {
            scores = scores.add(mask);
        }
        Tensor probs = scores.softmax(-1);
        return probs.matmul(vUse);
    }

    @Test
    public void testGivenQkvWhenSdpaCalledWithCausalAndMaskThenMatchesReferenceAndFlowsAutograd() {
        try (var scope = scoped()) {
            // Causal self-attention
            Tensor q = Tensor.randn(2, 3, 5, 8).setRequireGrad(true);
            Tensor k = Tensor.randn(2, 3, 5, 8).setRequireGrad(true);
            Tensor v = Tensor.randn(2, 3, 5, 8).setRequireGrad(true);

            Tensor out = Tensor.scaledDotProductAttention(q, k, v, null, 0.0, true, null, false);
            Tensor ref = referenceAttention(q.detach(), k.detach(), v.detach(), null, true, null);
            assertArrayEquals(ref.shape(), out.shape());
            assertArrayClose(toFloatArray(ref), toFloatArray(out), 1e-5f, "causal SDPA");

            out.sum().backward();
            assertTrue(q.grad().isPresent());
            assertTrue(k.grad().isPresent());
            assertTrue(v.grad().isPresent());

            // Explicit additive mask + custom scale (cross-attention L=4, S=6)
            Tensor qc = Tensor.randn(1, 2, 4, 6);
            Tensor kc = Tensor.randn(1, 2, 6, 6);
            Tensor vc = Tensor.randn(1, 2, 6, 6);
            float[] maskArr = new float[4 * 6];
            for (int i = 0; i < 4; i++) {
                for (int j = 0; j < 6; j++) {
                    maskArr[i * 6 + j] = (j >= 4) ? -1e4f : 0.0f;
                }
            }
            Tensor mask = Tensor.of(maskArr, 1, 1, 4, 6);
            double customScale = 0.25;
            Tensor outMasked = Tensor.scaledDotProductAttention(qc, kc, vc, mask, 0.0, false, customScale, false);
            Tensor refMasked = referenceAttention(qc, kc, vc, mask, false, customScale);
            assertArrayClose(toFloatArray(refMasked), toFloatArray(outMasked), 1e-5f, "masked SDPA custom scale");
        }
    }

    @Test
    public void testGivenGqaInputsWhenSdpaCalledWithEnableGqaThenMatchesReferenceAndFlowsAutograd() {
        try (var scope = scoped()) {
            // Hq = 4, Hkv = 2 (group size = 2)
            Tensor q = Tensor.randn(2, 4, 5, 8).setRequireGrad(true);
            Tensor k = Tensor.randn(2, 2, 5, 8).setRequireGrad(true);
            Tensor v = Tensor.randn(2, 2, 5, 8).setRequireGrad(true);

            Tensor out = Tensor.scaledDotProductAttention(q, k, v, null, 0.0, true, null, true);
            Tensor ref = referenceAttention(q.detach(), k.detach(), v.detach(), null, true, null);
            assertArrayEquals(new long[]{2, 4, 5, 8}, out.shape());
            assertArrayClose(toFloatArray(ref), toFloatArray(out), 1e-5f, "GQA SDPA");

            // Check gradients match reference backward
            Tensor w = Tensor.randn(2, 4, 5, 8);
            out.mul(w).sum().backward();

            Tensor qRef = q.detach().copy().setRequireGrad(true);
            Tensor kRef = k.detach().copy().setRequireGrad(true);
            Tensor vRef = v.detach().copy().setRequireGrad(true);
            referenceAttention(qRef, kRef, vRef, null, true, null).mul(w).sum().backward();

            assertArrayClose(toFloatArray(qRef.grad().orElseThrow()), toFloatArray(q.grad().orElseThrow()), 1e-4f, "GQA q grad");
            assertArrayClose(toFloatArray(kRef.grad().orElseThrow()), toFloatArray(k.grad().orElseThrow()), 1e-4f, "GQA k grad");
            assertArrayClose(toFloatArray(vRef.grad().orElseThrow()), toFloatArray(v.grad().orElseThrow()), 1e-4f, "GQA v grad");
        }
    }

    // -----------------------------------------------------------------------
    // Edge-case, overflow, batched, and error-path tests (Review Finding 4)
    // -----------------------------------------------------------------------

    @Test
    public void testGivenLeafTensorWhenGradCalledTwiceAndFirstClosedThenSecondRemainsValid() {
        try (var scope = scoped()) {
            Tensor x = Tensor.of(new float[]{2.0f, -3.0f, 5.0f}, 3).setRequireGrad(true);
            x.mul(x).sum().backward();

            Tensor g1 = x.grad().orElseThrow();
            assertArrayClose(new float[]{4.0f, -6.0f, 10.0f}, toFloatArray(g1), 1e-6f, "first grad");
            g1.close();

            Tensor g2 = x.grad().orElseThrow();
            assertArrayClose(new float[]{4.0f, -6.0f, 10.0f}, toFloatArray(g2), 1e-6f, "second grad after closing first");
        }
    }

    @Test
    public void testGivenLargeSplitSizeOrZeroSizedDimWhenSplitOrChunkCalledThenNoOverflowAndValidViews() {
        try (var scope = scoped()) {
            // Overflow regression: total + splitSize - 1 > Long.MAX_VALUE
            Tensor x = Tensor.of(new float[]{1, 2, 3, 4}, 4);
            Tensor[] single = x.split(Long.MAX_VALUE, 0);
            assertEquals(1, single.length);
            assertArrayEquals(new long[]{4}, single[0].shape());
            assertArrayClose(new float[]{1, 2, 3, 4}, toFloatArray(single[0]), 1e-6f, "split(Long.MAX_VALUE)");

            // Overflow regression in split(long[], dim) sum check
            assertThrows(IllegalArgumentException.class, () -> x.split(new long[]{Long.MAX_VALUE, 5L}, 0));

            // Zero-sized dimension: [0, 3]
            Tensor empty = Tensor.zeros(0, 3);
            Tensor[] emptySplit = empty.split(2, 0);
            assertEquals(1, emptySplit.length);
            assertArrayEquals(new long[]{0, 3}, emptySplit[0].shape());

            Tensor[] emptyExplicit = empty.split(new long[]{}, 0);
            assertEquals(0, emptyExplicit.length);

            Tensor[] emptyChunks = empty.chunk(3, 0);
            assertEquals(3, emptyChunks.length);
            for (Tensor c : emptyChunks) {
                assertArrayEquals(new long[]{0, 3}, c.shape());
            }
        }
    }

    @Test
    public void testGivenBatched4DTensorsWhenSolveTriangularAndTrilCalledThenValuesAndGradsAreCorrect() {
        try (var scope = scoped()) {
            // Batched 4D [B=2, H=2, C=3, C=3] lower-triangular unitriangular solve (GatedDeltaNet pattern)
            float[] aRaw = new float[2 * 2 * 3 * 3];
            float[] bRaw = new float[2 * 2 * 3 * 2];
            for (int bh = 0; bh < 4; bh++) {
                int aBase = bh * 9;
                float scale = 0.2f * (bh + 1);
                // Unit lower triangular
                aRaw[aBase] = 1.0f;
                aRaw[aBase + 3] = scale;
                aRaw[aBase + 4] = 1.0f;
                aRaw[aBase + 6] = -0.5f * scale;
                aRaw[aBase + 7] = 0.75f * scale;
                aRaw[aBase + 8] = 1.0f;
                int bBase = bh * 6;
                for (int i = 0; i < 6; i++) {
                    bRaw[bBase + i] = (bh + 1) * 0.5f + i * 0.3f;
                }
            }
            Tensor a = Tensor.of(aRaw, 2, 2, 3, 3).setRequireGrad(true);
            Tensor b = Tensor.of(bRaw, 2, 2, 3, 2).setRequireGrad(true);

            Tensor x = Tensor.solveTriangular(a, b, false, true, true);
            assertArrayEquals(new long[]{2, 2, 3, 2}, x.shape());
            Tensor residual = a.matmul(x).sub(b);
            for (float r : toFloatArray(residual)) {
                assertEquals(0.0f, r, 1e-5f, "batched 4D A*X - B residual");
            }
            x.sum().backward();
            assertTrue(a.grad().isPresent());
            assertTrue(b.grad().isPresent());

            // Batched 3D/4D tril(+1) and tril(-1)
            Tensor m3 = Tensor.ones(2, 3, 3);
            Tensor tPlus = m3.tril(1);
            assertArrayEquals(new long[]{2, 3, 3}, tPlus.shape());
            float[] tp = toFloatArray(tPlus);
            assertEquals(1.0f, tp[1], 1e-6f); // (0, 1) kept by diagonal=+1
            assertEquals(0.0f, tp[2], 1e-6f); // (0, 2) zeroed
            assertEquals(0.0f, tp[9 + 2], 1e-6f);

            Tensor m4 = Tensor.ones(2, 2, 3, 3);
            Tensor tMinus = m4.tril(-1);
            assertArrayEquals(new long[]{2, 2, 3, 3}, tMinus.shape());
            float[] tm = toFloatArray(tMinus);
            assertEquals(0.0f, tm[0], 1e-6f); // main diagonal zeroed
            assertEquals(1.0f, tm[3], 1e-6f); // (1, 0) kept
            assertEquals(0.0f, tm[4], 1e-6f); // (1, 1) zeroed
        }
    }

    @Test
    public void testGivenEmptyFlipAnd2DPadWhenCalledThenShapesAndValuesAreCorrect() {
        try (var scope = scoped()) {
            Tensor x = Tensor.of(new float[]{1, 2, 3, 4}, 2, 2).setRequireGrad(true);
            Tensor flippedEmpty = x.flip();
            assertArrayEquals(new long[]{2, 2}, flippedEmpty.shape());
            assertArrayClose(new float[]{1, 2, 3, 4}, toFloatArray(flippedEmpty), 1e-6f, "empty flip");

            Tensor paddedEmpty = x.pad(new long[0], 9.0);
            assertArrayEquals(new long[]{2, 2}, paddedEmpty.shape());
            assertArrayClose(new float[]{1, 2, 3, 4}, toFloatArray(paddedEmpty), 1e-6f, "empty pad");

            // 4-element pad: last dim (left=1, right=0), second-to-last dim (top=0, bottom=1) -> [3, 3]
            Tensor pad2d = x.pad(new long[]{1, 0, 0, 1}, -1.0);
            assertArrayEquals(new long[]{3, 3}, pad2d.shape());
            assertArrayClose(
                    new float[]{-1, 1, 2, -1, 3, 4, -1, -1, -1},
                    toFloatArray(pad2d), 1e-6f, "2D pad");

            pad2d.sum().backward();
            assertArrayClose(new float[]{1, 1, 1, 1}, toFloatArray(x.grad().orElseThrow()), 1e-6f, "2D pad grad");
        }
    }

    @Test
    public void testGivenDropoutBoundaryProbabilitiesWhenCalledThenZeroNoOpAndOneAllZerosNoNan() {
        try (var scope = scoped()) {
            Tensor x0 = Tensor.of(new float[]{1.5f, -2.5f, 3.0f, 4.0f}, 4).setRequireGrad(true);
            Tensor y0 = x0.dropout(0.0, true);
            assertArrayClose(new float[]{1.5f, -2.5f, 3.0f, 4.0f}, toFloatArray(y0), 1e-6f, "dropout(0.0, true)");
            y0.sum().backward();
            assertArrayClose(new float[]{1, 1, 1, 1}, toFloatArray(x0.grad().orElseThrow()), 1e-6f, "dropout(0.0, true) grad");

            Tensor x1 = Tensor.of(new float[]{1.5f, -2.5f, 3.0f, 4.0f}, 4).setRequireGrad(true);
            Tensor y1 = x1.dropout(1.0, true);
            for (float v : toFloatArray(y1)) {
                assertFalse(Float.isNaN(v), "dropout(1.0, true) must not produce NaN");
                assertEquals(0.0f, v, 1e-6f, "dropout(1.0, true) must be all zeros");
            }
            y1.sum().backward();
            for (float g : toFloatArray(x1.grad().orElseThrow())) {
                assertFalse(Float.isNaN(g), "dropout(1.0, true) grad must not produce NaN");
                assertEquals(0.0f, g, 1e-6f, "dropout(1.0, true) grad must be all zeros");
            }
        }
    }

    @Test
    public void testGivenInvalidInputsWhenCatStackOrSdpaCalledThenThrowsCleanly() {
        try (var scope = scoped()) {
            Tensor a = Tensor.zeros(2, 3);
            Tensor b = Tensor.zeros(2, 4);
            // Shape mismatch on dim 0 for cat and stack
            assertThrows(RuntimeException.class, () -> Tensor.cat(0, a, b));
            assertThrows(RuntimeException.class, () -> Tensor.stack(0, a, b));

            Tensor q = Tensor.randn(1, 4, 3, 4);
            Tensor k = Tensor.randn(1, 4, 3, 4);
            Tensor v = Tensor.randn(1, 4, 3, 4);
            Tensor mask = Tensor.zeros(1, 1, 3, 3);

            // attnMask != null && isCausal == true
            assertThrows(IllegalArgumentException.class,
                    () -> Tensor.scaledDotProductAttention(q, k, v, mask, 0.0, true, null, false));
            // invalid dropoutP
            assertThrows(IllegalArgumentException.class,
                    () -> Tensor.scaledDotProductAttention(q, k, v, null, -0.1, false, null, false));
            assertThrows(IllegalArgumentException.class,
                    () -> Tensor.scaledDotProductAttention(q, k, v, null, 1.5, false, null, false));
            assertThrows(IllegalArgumentException.class,
                    () -> Tensor.scaledDotProductAttention(q, k, v, null, Double.NaN, false, null, false));
            // non-finite scale
            assertThrows(IllegalArgumentException.class,
                    () -> Tensor.scaledDotProductAttention(q, k, v, null, 0.0, false, Double.NaN, false));
            assertThrows(IllegalArgumentException.class,
                    () -> Tensor.scaledDotProductAttention(q, k, v, null, 0.0, false, Double.POSITIVE_INFINITY, false));
            // non-divisible GQA head count (Hq=4, Hkv=3)
            Tensor kBad = Tensor.randn(1, 3, 3, 4);
            Tensor vBad = Tensor.randn(1, 3, 3, 4);
            assertThrows(RuntimeException.class,
                    () -> Tensor.scaledDotProductAttention(q, kBad, vBad, null, 0.0, false, null, true));
        }
    }
}

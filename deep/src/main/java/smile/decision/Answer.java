/*
 * Copyright (c) 2010-2026 Haifeng Li. All rights reserved.
 *
 * SMILE is free software: you can redistribute it and/or modify it
 * under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * SMILE is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with SMILE. If not, see <https://www.gnu.org/licenses/>.
 */
package smile.decision;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The answer to a {@link Question}, with the confidence measures of the
 * System One API.
 *
 * @author Haifeng Li
 */
public sealed interface Answer {
    /**
     * The answer to a choice question.
     *
     * @param choice the most probable choice.
     * @param confidence how far its probability is above a uniform guess, in [0, 1].
     * @param probabilities the probability of each choice.
     */
    record Choice(String choice, double confidence, Map<String, Double> probabilities) implements Answer {
    }

    /**
     * The answer to a yes or no question.
     *
     * @param noul the probability that the condition holds.
     */
    record Noul(double noul) implements Answer {
    }

    /**
     * The answer to a score question.
     *
     * @param score the expected level.
     * @param confidence how close the probability mass is to the most probable level, in [0, 1].
     * @param legend the meaning of each level.
     * @param probabilities the probability of each level.
     */
    record Score(double score, double confidence, Map<String, Object> legend,
                 Map<String, Double> probabilities) implements Answer {
    }

    /**
     * Returns the answer that the probabilities of the options give.
     *
     * @param question the question.
     * @param p the probability of each option, in the order of the options.
     * @return the answer.
     */
    static Answer of(Question question, double[] p) {
        List<String> options = question.options();
        int n = options.size();
        if (p.length != n) {
            throw new IllegalArgumentException("Expected " + n + " probabilities, not " + p.length);
        }
        if (question.type() == Question.Type.NOUL) {
            return new Noul(p[1]);
        }
        int best = 0;
        Map<String, Double> probabilities = new LinkedHashMap<>();
        for (int i = 0; i < n; i++) {
            probabilities.put(options.get(i), p[i]);
            if (p[i] > p[best]) {
                best = i;
            }
        }
        if (question.type() == Question.Type.CHOICE) {
            double confidence = n == 1 ? 1.0 : Math.max(0.0, (p[best] - 1.0 / n) / (1 - 1.0 / n));
            return new Choice(options.get(best), confidence, probabilities);
        }
        double score = 0;
        double distance = 0;
        double uniform = 0;
        Map<String, Object> legend = new LinkedHashMap<>();
        for (int i = 0; i < n; i++) {
            score += i * p[i];
            distance += p[i] * Math.abs(i - best);
            uniform += Math.abs(i - (n - 1) / 2.0);
            legend.put(options.get(i), question.descriptions().get(i));
        }
        double confidence = n == 1 ? 1.0 : Math.max(0.0, 1 - distance / (uniform / n));
        return new Score(score, confidence, legend, probabilities);
    }
}

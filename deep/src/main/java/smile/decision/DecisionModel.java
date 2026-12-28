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

import java.util.List;
import java.util.Map;

/**
 * A model that reads a state and named questions, and returns a probability for
 * every allowed answer. It generates no text.
 *
 * @author Haifeng Li
 */
public interface DecisionModel extends AutoCloseable {
    /** How the questions of a request share the attention. */
    enum Layout {
        /** One read per question: the state and the question see each other. */
        STATE_SEES_OWN_QUESTION,
        /** One read per request: the state sees only itself, and each question the state and itself. */
        STATE_SEES_NO_QUESTIONS;

        /**
         * Returns the name in a request or a setting.
         *
         * @return the name.
         */
        public String value() {
            return name().toLowerCase(java.util.Locale.ROOT);
        }

        /**
         * Returns the layout with the given name.
         *
         * @param value the name.
         * @return the layout.
         * @throws IllegalArgumentException if no layout has this name.
         */
        public static Layout of(String value) {
            for (Layout layout : values()) {
                if (layout.value().equals(value)) {
                    return layout;
                }
            }
            throw new IllegalArgumentException("Unknown decision attention layout: " + value);
        }
    }

    /**
     * The answers to a request.
     *
     * @param answers the answer to each question, by name and in the order asked.
     * @param inputTokens the number of tokens of all reads.
     * @param reads the number of reads.
     */
    record Decision(Map<String, Answer> answers, int inputTokens, int reads) {
    }

    /**
     * Returns the name of the model.
     *
     * @return the name of the model.
     */
    String name();

    /**
     * Returns the largest number of tokens of one read.
     *
     * @return the largest number of tokens of one read.
     */
    int maxInputTokens();

    /**
     * Sets the largest number of tokens of one read.
     *
     * @param tokens the limit, at most that of the model.
     */
    void setMaxInputTokens(int tokens);

    /**
     * Sets the largest number of tokens of all reads of one request, which
     * bounds the time that a request takes. There is no limit by default.
     *
     * @param tokens the limit.
     */
    void setMaxRequestTokens(int tokens);

    /**
     * Answers the questions about a state.
     *
     * @param state the state, a JSON value.
     * @param questions the questions, with distinct names.
     * @param layout how the questions share the attention.
     * @return the answers.
     * @throws IllegalArgumentException if a read is too long or the request exceeds a limit of the model.
     *                                  Nothing is truncated.
     */
    Decision decide(Object state, List<Question> questions, Layout layout);

    @Override
    void close();
}

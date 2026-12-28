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

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * A question about a state, with the answers that it allows. A decision model
 * returns a probability for each of them.
 *
 * @param name the name under which the answer is returned.
 * @param type the kind of question.
 * @param instructions what is asked: a JSON value ({@code null}, {@code Boolean},
 *                     {@code Number}, {@code String}, {@code List} or {@code Map}).
 * @param options the names of the answers: the choices, the levels
 *                {@code "0"}, {@code "1"}, ... of a score, or {@code "false"}
 *                and {@code "true"}.
 * @param descriptions what each answer means, a JSON value per option.
 *
 * @author Haifeng Li
 */
public record Question(String name, Type type, Object instructions, List<String> options,
                       List<Object> descriptions) {
    /** The kinds of question. */
    public enum Type {
        /** One of several named choices. */
        CHOICE,
        /** Whether a condition holds. */
        NOUL,
        /** A level on an ordered scale. */
        SCORE;

        /**
         * Returns the name in a request: {@code choice}, {@code noul} or {@code score}.
         *
         * @return the name.
         */
        public String value() {
            return name().toLowerCase(java.util.Locale.ROOT);
        }
    }

    /** The meaning of {@code false} if a noul question does not give one. */
    private static final String FALSE = "No, the condition does not hold.";
    /** The meaning of {@code true} if a noul question does not give one. */
    private static final String TRUE = "Yes, the condition holds.";

    /** Checks the components. */
    public Question {
        if (name == null || name.isEmpty()) {
            throw new IllegalArgumentException("A question needs a name");
        }
        if (type == null || options == null || options.isEmpty() || descriptions == null
                || descriptions.size() != options.size()) {
            throw new IllegalArgumentException(name + ": a question needs a type, options and their descriptions");
        }
    }

    /**
     * Returns a question with named choices.
     *
     * @param name the name of the question.
     * @param instructions what is asked.
     * @param criteria the choices and their descriptions, in order.
     * @return the question.
     */
    public static Question choice(String name, Object instructions, Map<String, ?> criteria) {
        if (criteria == null || criteria.isEmpty() || criteria.keySet().stream().anyMatch(String::isEmpty)) {
            throw new IllegalArgumentException(name + ": criteria must name at least one choice");
        }
        return new Question(name, Type.CHOICE, instructions, List.copyOf(criteria.keySet()),
                new ArrayList<>(criteria.values()));
    }

    /**
     * Returns a yes or no question.
     *
     * @param name the name of the question.
     * @param instructions the condition.
     * @param criteria what {@code "false"} and {@code "true"} mean, or null.
     * @return the question.
     */
    public static Question noul(String name, Object instructions, Map<String, ?> criteria) {
        if (criteria != null && !List.of("false", "true").containsAll(criteria.keySet())) {
            throw new IllegalArgumentException(name + ": noul criteria may only contain false and true");
        }
        List<Object> descriptions = new ArrayList<>();
        descriptions.add(criteria != null && criteria.containsKey("false") ? criteria.get("false") : FALSE);
        descriptions.add(criteria != null && criteria.containsKey("true") ? criteria.get("true") : TRUE);
        return new Question(name, Type.NOUL, instructions, List.of("false", "true"), descriptions);
    }

    /**
     * Returns a question about a level on a scale.
     *
     * @param name the name of the question.
     * @param instructions what is rated.
     * @param levels the meaning of each level, from the lowest.
     * @return the question.
     */
    public static Question score(String name, Object instructions, List<?> levels) {
        if (levels == null || levels.size() < 2) {
            throw new IllegalArgumentException(name + ": criteria must list at least two levels");
        }
        List<String> options = java.util.stream.IntStream.range(0, levels.size())
                .mapToObj(Integer::toString).toList();
        return new Question(name, Type.SCORE, instructions, options, new ArrayList<>(levels));
    }

    /**
     * Reads a question of a System One request.
     *
     * @param name the name of the question.
     * @param value the parsed JSON object with {@code type}, {@code instructions} and {@code criteria}.
     * @return the question.
     * @throws IllegalArgumentException if the object is not a valid question.
     */
    @SuppressWarnings("unchecked")
    public static Question of(String name, Object value) {
        if (!(value instanceof Map<?, ?> question)) {
            throw new IllegalArgumentException(name + ": a question must be an object");
        }
        for (Object key : question.keySet()) {
            if (!List.of("type", "instructions", "criteria").contains(key)) {
                throw new IllegalArgumentException(name + ": unsupported field " + key);
            }
        }
        Object instructions = question.get("instructions");
        Object criteria = question.get("criteria");
        Object type = question.get("type");
        if ("score".equals(type) && criteria instanceof List<?> levels) {
            return score(name, instructions, levels);
        }
        if ("choice".equals(type) && criteria instanceof Map<?, ?> choices) {
            return choice(name, instructions, (Map<String, ?>) choices);
        }
        if ("noul".equals(type) && (criteria == null || criteria instanceof Map<?, ?>)) {
            return noul(name, instructions, (Map<String, ?>) criteria);
        }
        throw new IllegalArgumentException("choice".equals(type) || "score".equals(type) || "noul".equals(type)
                ? name + ": invalid criteria of a " + type + " question"
                : name + ": type must be choice, noul or score");
    }
}

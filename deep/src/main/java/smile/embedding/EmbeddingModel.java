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
package smile.embedding;

import java.util.Map;

/**
 * A model that turns a text into a vector, for search and classification.
 * It takes token ids; {@link #tokenize} makes them.
 *
 * @author Haifeng Li
 */
public interface EmbeddingModel extends AutoCloseable {
    /**
     * Returns the model name.
     * @return the model name.
     */
    String name();

    /**
     * Returns the length of a vector.
     * @return the number of dimensions.
     */
    int dimensions();

    /**
     * Returns the lengths that a vector may be cut to, see {@link #truncate}.
     * @return the supported lengths, {@link #dimensions()} among them.
     */
    default int[] supportedDimensions() {
        return new int[] {dimensions()};
    }

    /**
     * Returns the largest number of tokens of one input.
     * @return the token limit.
     */
    int maxInputTokens();

    /**
     * Returns a length of text in characters over which an input certainly has
     * more than {@link #maxInputTokens()} tokens, so that it can be refused
     * before it is tokenized.
     * @return the character limit.
     */
    default int maxInputCharacters() {
        return Integer.MAX_VALUE;
    }

    /**
     * Returns the number of token ids.
     * @return the vocabulary size.
     */
    int vocabularySize();

    /**
     * Returns the instructions that the model was trained with, by name, such as
     * {@code query} and {@code document}. A caller puts one before its text;
     * the model adds none.
     * @return the prompts, empty if there are none.
     */
    default Map<String, String> prompts() {
        return Map.of();
    }

    /**
     * Returns the token ids of a text, with the special tokens that the model
     * expects around it. A text over {@link #maxInputTokens()} is not cut.
     * @param text the text.
     * @return the token ids.
     */
    int[] tokenize(String text);

    /**
     * Embeds a batch of inputs.
     * @param tokens the token ids of each input, of any length from 1 to {@link #maxInputTokens()}.
     * @return a unit vector of {@link #dimensions()} for each input, in the order of the inputs.
     * @throws IllegalArgumentException if an input is empty, too long or has an unknown token id.
     */
    float[][] embed(int[][] tokens);

    /**
     * Cuts a vector to its first components and scales it to length 1 again, as
     * models trained for several lengths (Matryoshka) allow.
     * @param vector the vector.
     * @param dimensions the new length.
     * @return the shorter unit vector, or the vector itself if it has this length.
     */
    static float[] truncate(float[] vector, int dimensions) {
        if (dimensions == vector.length) return vector;
        if (dimensions <= 0 || dimensions > vector.length) {
            throw new IllegalArgumentException("Cannot cut a vector of " + vector.length + " to " + dimensions);
        }
        double sum = 0;
        for (int i = 0; i < dimensions; i++) {
            sum += (double) vector[i] * vector[i];
        }
        float scale = (float) (1 / Math.max(Math.sqrt(sum), 1e-12));
        float[] result = new float[dimensions];
        for (int i = 0; i < dimensions; i++) {
            result[i] = vector[i] * scale;
        }
        return result;
    }

    @Override
    void close();
}

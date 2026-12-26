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
package smile.rerank;

import java.util.List;

/**
 * A model that scores documents against a query.
 *
 * @author Haifeng Li
 */
public interface RerankModel extends AutoCloseable {
    /**
     * How to rank.
     *
     * @param instruction what relevance means, or {@code null} for the default of the model.
     * @param maxDocumentTokens a longer document is cut to this many tokens, or 0 for no limit of its own.
     */
    record Options(String instruction, int maxDocumentTokens) {
        /** The defaults of the model. */
        public static final Options DEFAULT = new Options(null, 0);
    }

    /**
     * The result of a ranking.
     *
     * @param scores the relevance of each document, from 0 to 1, in the order given.
     * @param inputTokens the number of tokens read.
     */
    record Ranking(double[] scores, long inputTokens) {
    }

    /**
     * Returns the model name.
     * @return the model name.
     */
    String name();

    /**
     * Returns the largest number of tokens of one read, which holds the query and one document.
     * @return the token limit.
     */
    int maxInputTokens();

    /**
     * Scores every document against the query. A document that does not fit in a
     * read is cut at its end.
     *
     * @param query the query.
     * @param documents the documents.
     * @param options how to rank.
     * @return the scores.
     * @throws IllegalArgumentException if the query and instruction leave no room for a document,
     *         or the request exceeds a limit of the model.
     */
    Ranking rank(String query, List<String> documents, Options options);

    @Override
    void close();
}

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
package smile.llm.model.qwen;

import java.io.IOException;
import smile.deep.tensor.Tensor;
import smile.llm.ChatOptions;
import smile.llm.Message;

/**
 * The image side of a model with a Qwen text decoder and its own vision tower:
 * it turns a dialog into token ids with image placeholders and pixels, and
 * encodes the pixels into one embedding per placeholder.
 *
 * @author Haifeng Li
 */
public interface VisionFrontEnd extends AutoCloseable {
    /** Loads a front end while its decoder is being built. */
    @FunctionalInterface
    interface Loader {
        /**
         * Loads the front end.
         *
         * @param tokenizer the tokenizer of the checkpoint.
         * @param device the device of the decoder.
         * @param dtype the compute dtype of the decoder.
         * @param hidden the width of the decoder.
         * @return the front end.
         * @throws IOException if the checkpoint cannot be read.
         */
        VisionFrontEnd load(Tokenizer tokenizer, smile.deep.tensor.Device device,
                            smile.deep.tensor.ScalarType dtype, int hidden) throws IOException;
    }

    /**
     * Renders a dialog, with or without images, into a prompt.
     *
     * @param dialog the messages.
     * @param options chat options; may be {@code null}.
     * @return the prompt ids, the pixels on the CPU and the position planes.
     * @throws IOException if an image cannot be read.
     */
    QwenVlProcessor.ProcessedMultimodal process(Message[] dialog, ChatOptions options) throws IOException;

    /**
     * Encodes the images of a prompt.
     *
     * @param prompt a prompt made by {@link #process}, with its pixels on any device.
     * @return the embeddings {@code [placeholders, hidden]} in the order of the placeholders.
     */
    Tensor encode(QwenVlProcessor.ProcessedMultimodal prompt);

    /**
     * Returns the family of the model, such as {@code openbmb/minicpm-ocr}.
     *
     * @return the family, whose first segment is the publisher.
     */
    String family();

    /**
     * Returns the id of the image placeholder token.
     *
     * @return the token id.
     */
    int imageTokenId();

    @Override
    void close();
}

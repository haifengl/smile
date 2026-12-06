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

import java.util.List;
import smile.llm.engine.MultimodalPrompt;

/**
 * A prompt with images: the tokens (every image is a run of placeholder tokens), the rotary positions of the three axes
 * (time, height, width) of every token, the offset of the positions after the prompt and the preprocessed images.
 *
 * @author Haifeng Li
 */
public final class Qwen4Multimodal implements MultimodalPrompt {
    private final int[] inputIds;
    final float[][] rope;
    final int ropeDelta;
    final List<Qwen4Vision.Image> images;
    final int imagePad;

    Qwen4Multimodal(int[] inputIds, float[][] rope, int ropeDelta, List<Qwen4Vision.Image> images, int imagePad) {
        this.inputIds = inputIds;
        this.rope = rope;
        this.ropeDelta = ropeDelta;
        this.images = images;
        this.imagePad = imagePad;
    }

    @Override
    public int[] inputIds() {
        return inputIds;
    }

    @Override
    public boolean hasVision() {
        return !images.isEmpty();
    }
}

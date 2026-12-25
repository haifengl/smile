/*
 * Copyright (c) 2010-2026 Haifeng Li. All rights reserved.
 *
 * SMILE Serve is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 */
package smile.serve.model;

/**
 * Canonical model kind discriminator exposed on {@link ModelObject#kind()}.
 *
 * @author Haifeng Li
 */
public enum ModelKind {
    /** Serialized SMILE {@code .sml} tabular / classic ML model. */
    SMILE,
    /** ONNX Runtime computational graph ({@code .onnx}). */
    ONNX,
    /** Chat / completion large language model. */
    LLM,
    /** Dense or sparse text/multimodal embedding model. */
    EMBEDDING,
    /** Cross-encoder / passage reranking model. */
    RERANK,
    /** Decision model: probabilities of the answers to named questions about a state. */
    DECISION,
    /** Automatic speech recognition (speech-to-text) model. */
    ASR,
    /** Text-to-speech synthesis model. */
    TTS;

    /**
     * Returns {@code true} for predictive model kinds served through
     * {@code /v1/smile/*} or {@code /v1/onnx/*}.
     *
     * @return {@code true} when this kind is {@link #SMILE} or {@link #ONNX}.
     */
    public boolean isPredictive() {
        return this == SMILE || this == ONNX;
    }
}

#!/usr/bin/env python3
# Copyright (c) 2010-2026 Haifeng Li. All rights reserved.
#
# SMILE is free software: you can redistribute it and/or modify it
# under the terms of the GNU General Public License as published by
# the Free Software Foundation, either version 3 of the License, or
# (at your option) any later version.
#
# SMILE is distributed in the hope that it will be useful,
# but WITHOUT ANY WARRANTY; without even the implied warranty of
# MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
# GNU General Public License for more details.
#
# You should have received a copy of the GNU General Public License
# along with SMILE. If not, see <https://www.gnu.org/licenses/>.
"""Records the transformers outputs that the SMILE EmbeddingGemma 2 tests compare against.

    embeddinggemma_reference.py ROOT

Reads ROOT/embeddinggemma-2 (the checkpoint) and, if present, ROOT/corpus.txt
(one extra text per line, for the tokenizer only). Writes ROOT/reference/:
tokens.jsonl (text and token ids), cases.jsonl (the texts that have vectors) and
vectors.safetensors (pooled, normalized vectors in float32 and bfloat16, and
per-layer hidden states of two cases). ROOT is model/embedding. Needs torch,
transformers and safetensors; downloads nothing.
"""
import json
import pathlib
import sys

import torch
from safetensors.torch import save_file
from transformers import AutoModel, AutoTokenizer

SENTENCE = "The quick brown fox jumps over the lazy dog near the river bank. "
CASES = {
    "short": "What is the capital of France?",
    "one_char": "a",
    "multilingual": "Bonjour le monde. 你好，世界。こんにちは世界。مرحبا بالعالم. Привет, мир! नमस्ते दुनिया",
    "whitespace": "  leading,   runs    of spaces\t\ttabs\n\n\nnewlines \r\n and trailing   ",
    "code": "public static int add(int a, int b) {\n    return a + b; // sum\n}\n",
    "emoji_rare": "Rocket 🚀 family 👨‍👩‍👧 math ∮ℵ𝔘 rare 𓀀𓀁 private \ue000 control \x01\x7f",
    "special_text": "a <eos> b <bos> c <|image|> d <unused5> e",
    "medium": SENTENCE * 40,
    # Longer than twice the sliding window of 512, so that the window matters.
    "long": "".join(f"{i}. {SENTENCE}" for i in range(100)),
    "max": SENTENCE * 545,
}


def main():
    root = pathlib.Path(sys.argv[1])
    model_dir = root / "embeddinggemma-2"
    out = root / "reference"
    out.mkdir(exist_ok=True)
    tokenizer = AutoTokenizer.from_pretrained(model_dir)
    prompts = json.load(open(model_dir / "config_sentence_transformers.json"))["prompts"]
    cases = dict(CASES)
    for name, prompt in prompts.items():
        cases["prompt_" + name] = prompt + "how do heat pumps work?"

    corpus = root / "corpus.txt"
    extra = corpus.read_text(encoding="utf-8").split("\n") if corpus.exists() else []
    with open(out / "tokens.jsonl", "w", encoding="utf-8") as f:
        for text in list(cases.values()) + [""] + extra:
            f.write(json.dumps({"text": text, "ids": tokenizer(text)["input_ids"]}) + "\n")

    ids = {name: tokenizer(text)["input_ids"] for name, text in cases.items()}
    with open(out / "cases.jsonl", "w", encoding="utf-8") as f:
        for name, text in cases.items():
            f.write(json.dumps({"name": name, "text": text, "ids": ids[name]}) + "\n")
    print({name: len(v) for name, v in ids.items() if not name.startswith("prompt_")})

    tensors = {}
    for dtype, tag in ((torch.float32, "f32"), (torch.bfloat16, "bf16")):
        model = AutoModel.from_pretrained(model_dir, dtype=dtype).cuda().eval()
        layers = model.language_model.layers
        for name, tokens in ids.items():
            states = []
            keep = name in ("short", "long")
            hooks = [layer.register_forward_hook(lambda m, a, o: states.append(o[0].float().cpu()))
                     for layer in layers] if keep else []
            with torch.no_grad():
                hidden = model(input_ids=torch.tensor([tokens], device="cuda")).last_hidden_state
            for hook in hooks:
                hook.remove()
            pooled = hidden.float()[0].mean(0)
            tensors[f"{tag}.{name}"] = (pooled / pooled.norm()).cpu().contiguous()
            for i, state in enumerate(states):
                tensors[f"{tag}.{name}.layer{i}"] = state.contiguous()
    save_file(tensors, out / "vectors.safetensors")
    worst = min(float(tensors[f"f32.{n}"] @ tensors[f"bf16.{n}"]) for n in ids)
    print(f"{len(ids)} cases; lowest float32-vs-bfloat16 cosine {worst:.6f}")


if __name__ == "__main__":
    main()

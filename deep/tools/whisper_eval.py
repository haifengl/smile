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
"""Measures the word error rate of SMILE's Whisper against transformers.

    whisper_eval.py ROOT reference      # writes ROOT/eval/clips.jsonl with transformers' text
    whisper_eval.py ROOT score NAME...  # scores ROOT/eval/hyp_NAME.jsonl of WhisperEvaluationTest

ROOT is model/whisper, as for whisper_reference.py. The set is every FLEURS dev
clip of up to 30 s, and long recordings joined from them. Chinese and Japanese
are scored by character, the others by word, after Whisper's own normalizers.
Needs torch and transformers; downloads nothing.
"""
import json
import pathlib
import runpy
import sys

import numpy as np
import torch
from transformers import WhisperForConditionalGeneration, WhisperProcessor
from transformers.models.whisper.english_normalizer import BasicTextNormalizer

COMMON = runpy.run_path(str(pathlib.Path(__file__).with_name("whisper_reference.py")))
RATE, WINDOW, LANGUAGES = COMMON["RATE"], COMMON["WINDOW"], COMMON["LANGUAGES"]
read_wav, write_wav, rows = COMMON["read_wav"], COMMON["write_wav"], COMMON["rows"]
BATCH = 16
LONG_SECONDS = 150
LONG_RECORDINGS = 10


def all_rows(root, lang):
    """Every (file, transcription) pair of a language: several speakers read each sentence."""
    folder = root / "fleurs" / lang
    for line in (folder / "dev.tsv").read_text(encoding="utf-8").splitlines():
        row = line.split("\t")
        path = folder / "wav" / "dev" / pathlib.Path(row[1]).name
        if path.is_file():
            yield path, row[2]


def reference(root):
    out = root / "eval"
    (out / "long").mkdir(parents=True, exist_ok=True)
    checkpoint = str(root / "large-v3")
    processor = WhisperProcessor.from_pretrained(checkpoint)
    model = WhisperForConditionalGeneration.from_pretrained(checkpoint, dtype=torch.float32).cuda().eval()
    sot = model.generation_config.decoder_start_token_id
    codes = {v: k[2:-2] for k, v in model.generation_config.lang_to_id.items()}
    clips = []

    def greedy(features, code, **kwargs):
        tokens = model.generate(features, language=code, task="transcribe", num_beams=1, do_sample=False, **kwargs)
        return processor.batch_decode(tokens, skip_special_tokens=True)

    with torch.inference_mode():
        for lang, code in LANGUAGES.items():
            short, skipped = [], 0
            for path, text in all_rows(root, lang):
                audio = read_wav(path)
                if len(audio) <= WINDOW:
                    short.append((path, text, audio))
                else:
                    skipped += 1
            for i in range(0, len(short), BATCH):
                batch = short[i:i + BATCH]
                features = processor([a for _, _, a in batch], sampling_rate=RATE,
                                     return_tensors="pt").input_features.cuda()
                logits = model(input_features=features,
                               decoder_input_ids=torch.full((len(batch), 1), sot).cuda()).logits[:, -1]
                ids = list(codes)
                detected = [codes[ids[j]] for j in logits[:, ids].argmax(-1).tolist()]
                for (path, text, _), hyp, found in zip(batch, greedy(features, code), detected):
                    clips.append({"id": f"{code}/{path.stem}", "kind": "short", "language": code,
                                  "path": str(path.relative_to(root)), "truth": text, "ref": hyp,
                                  "ref_detected": found})
            print(f"{code}: {len(short)} short clips, {skipped} over 30 s left out", flush=True)

            # Long recordings: one reading of each sentence, joined as they are.
            sentences = rows(root, lang)
            position = 0
            for n in range(LONG_RECORDINGS):
                parts, texts, length = [], [], 0
                while position < len(sentences) and length < LONG_SECONDS * RATE:
                    path, text = sentences[position]
                    position += 1
                    parts.append(read_wav(path))
                    texts.append(text)
                    length += len(parts[-1])
                if length < LONG_SECONDS * RATE:
                    break
                wav = out / "long" / f"{code}_{n}.wav"
                write_wav(wav, np.concatenate(parts))
                audio = read_wav(wav)
                inputs = processor(audio, sampling_rate=RATE, return_tensors="pt", truncation=False,
                                   padding="longest", return_attention_mask=True).to("cuda")
                hyp = greedy(inputs.input_features, code, attention_mask=inputs.attention_mask,
                             return_timestamps=True)[0]
                clips.append({"id": f"{code}/long_{n}", "kind": "long", "language": code,
                              "path": str(wav.relative_to(root)), "truth": " ".join(texts), "ref": hyp})
            print(f"{code}: {sum(c['kind'] == 'long' and c['language'] == code for c in clips)} long recordings",
                  flush=True)

    (out / "clips.jsonl").write_text("".join(json.dumps(c, ensure_ascii=False) + "\n" for c in clips),
                                     encoding="utf-8")


def distance(a, b):
    """The Levenshtein distance of two sequences."""
    previous = list(range(len(b) + 1))
    for i, x in enumerate(a, 1):
        current = [i]
        for j, y in enumerate(b, 1):
            current.append(min(previous[j] + 1, current[j - 1] + 1, previous[j - 1] + (x != y)))
        previous = current
    return previous[-1]


def score(root, names):
    out = root / "eval"
    processor = WhisperProcessor.from_pretrained(str(root / "large-v3"))
    basic = BasicTextNormalizer()

    def units(text, code):
        if code == "en":
            return processor.tokenizer.normalize(text).split()
        if code in ("zh", "ja"):
            return list("".join(basic(text).split()))
        return basic(text).split()

    clips = [json.loads(line) for line in (out / "clips.jsonl").read_text(encoding="utf-8").splitlines()]
    for name in names:
        hyps = {h["id"]: h for h in map(json.loads, (out / f"hyp_{name}.jsonl").read_text(encoding="utf-8")
                                        .splitlines())}
        print(f"== {name}: error rate in percent")
        for kind, suffix in (("short", ""), ("long", ""), ("long", "#timestamps")):
            for code in LANGUAGES.values():
                group = [c for c in clips if c["kind"] == kind and c["language"] == code and c["id"] + suffix in hyps]
                if not group:
                    continue
                total = sum(len(units(c["truth"], code)) for c in group)
                ref = sum(distance(units(c["truth"], code), units(c["ref"], code)) for c in group)
                ours = sum(distance(units(c["truth"], code), units(hyps[c["id"] + suffix]["text"], code))
                           for c in group)
                line = (f"{kind + suffix:16} {code}: {len(group):4} clips, transformers {100 * ref / total:6.2f}, "
                        f"smile {100 * ours / total:6.2f}, difference {100 * (ours - ref) / total:+.2f}")
                if kind == "short":
                    same = sum(c["ref"] == hyps[c["id"]]["text"] for c in group)
                    found = sum(hyps[c["id"]]["language"] == code for c in group)
                    agree = sum(hyps[c["id"]]["language"] == c["ref_detected"] for c in group)
                    line += f"; same text {same}; language right {found}, as transformers {agree}"
                print(line)


if __name__ == "__main__":
    data = pathlib.Path(sys.argv[1])
    if sys.argv[2] == "reference":
        reference(data)
    else:
        score(data, sys.argv[3:])

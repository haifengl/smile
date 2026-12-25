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
"""Records the transformers outputs that the SMILE Whisper tests compare against.

Reads ROOT/large-v3 (the checkpoint) and ROOT/fleurs/<lang>/{dev.tsv,wav/dev}
(FLEURS, CC-BY 4.0). Writes ROOT/audio/*.wav (16 kHz mono PCM16) and
ROOT/reference/. ROOT is model/whisper. Needs torch, transformers and
safetensors; downloads nothing.
"""
import csv
import json
import pathlib
import struct
import sys

import numpy as np
import torch
from safetensors.torch import save_file
from transformers import WhisperForConditionalGeneration, WhisperProcessor

RATE = 16000
WINDOW = 30 * RATE
LANGUAGES = {"en_us": "en", "fr_fr": "fr", "cmn_hans_cn": "zh", "ja_jp": "ja"}
LONG = {"en_us": 75, "fr_fr": 45}


def read_wav(path):
    """Reads a mono 16 kHz WAV file (PCM16 or float32) as floats in [-1, 1]."""
    data = path.read_bytes()
    if data[:4] != b"RIFF" or data[8:12] != b"WAVE":
        raise ValueError(f"not a WAV file: {path}")
    pos, fmt, samples = 12, None, None
    while pos + 8 <= len(data):
        chunk, size = data[pos:pos + 4], struct.unpack_from("<I", data, pos + 4)[0]
        body = data[pos + 8:pos + 8 + size]
        if chunk == b"fmt ":
            tag, channels, rate = struct.unpack_from("<HHI", body)
            bits = struct.unpack_from("<H", body, 14)[0]
            if tag == 0xFFFE:
                tag = struct.unpack_from("<H", body, 24)[0]
            fmt = (tag, channels, rate, bits)
        elif chunk == b"data":
            samples = body
        pos += 8 + size + (size & 1)
    tag, channels, rate, bits = fmt
    if channels != 1 or rate != RATE:
        raise ValueError(f"need mono {RATE} Hz, got {channels} channels at {rate} Hz: {path}")
    if (tag, bits) == (1, 16):
        return np.frombuffer(samples, "<i2").astype(np.float32) / 32768.0
    if (tag, bits) == (3, 32):
        return np.frombuffer(samples, "<f4").astype(np.float32)
    raise ValueError(f"unsupported WAV format {tag}/{bits}: {path}")


def write_wav(path, audio):
    pcm = np.clip(np.round(audio * 32768.0), -32768, 32767).astype("<i2").tobytes()
    header = struct.pack("<4sI4s4sIHHIIHH4sI", b"RIFF", 36 + len(pcm), b"WAVE", b"fmt ", 16,
                         1, 1, RATE, 2 * RATE, 2, 16, b"data", len(pcm))
    path.write_bytes(header + pcm)


def rows(root, lang):
    """The (file, transcription) pairs of one language, in file name order, one per sentence."""
    folder = root / "fleurs" / lang
    seen, result = set(), []
    with open(folder / "dev.tsv", encoding="utf-8") as tsv:
        for row in sorted(csv.reader(tsv, delimiter="\t", quoting=csv.QUOTE_NONE), key=lambda r: r[1]):
            path = folder / "wav" / "dev" / pathlib.Path(row[1]).name
            if row[0] not in seen and path.is_file():
                seen.add(row[0])
                result.append((path, row[2]))
    return result


def clips(root):
    """Yields (name, language, audio, ground truth)."""
    for lang, code in LANGUAGES.items():
        usable = [(a, t) for p, t in rows(root, lang)[:60] for a in [read_wav(p)]
                  if 5 * RATE <= len(a) <= 25 * RATE]
        for i, (audio, text) in enumerate(usable[:2]):
            yield f"{code}_{i}", code, audio, text
        if lang in LONG:
            parts, texts, length = [], [], 0
            for audio, text in usable[2:]:
                parts += [audio, np.zeros(RATE // 2, np.float32)]
                texts.append(text)
                length += len(audio) + RATE // 2
                if length >= LONG[lang] * RATE:
                    break
            yield f"{code}_long", code, np.concatenate(parts), " ".join(texts)


def record_tokenizer(out, processor, truths):
    """Token ids of plain text (special-token names included) and of prompts.

    Timestamp names such as <|0.00|> are left out: transformers turns them into their tokens,
    while SMILE deliberately never turns text into a control token.
    """
    texts = truths + [
        "", " ", "Hello, world!", "  two  spaces\n\nand\ttabs ", "I'm sure we'll see they've gone.",
        "<|endoftext|> <|en|>", "na\u00efve caf\u00e9 \u2014 \u201cquotes\u201d \U0001F3A7", "1234567.89 km\u00b2",
        "\u041f\u0440\u0438\u0432\u0435\u0442 \u043c\u0438\u0440", "\uc548\ub155\ud558\uc138\uc694", "non\u00a0breaking\u3000spaces",
    ]
    prompts = ["SMILE, Envoy, Agent Router", "  padded words  ", " ".join(truths)]
    tokenizer = processor.tokenizer
    limit = 448 // 2 - 1
    previous = tokenizer.convert_tokens_to_ids("<|startofprev|>")

    def encode(text):
        return tokenizer.encode(text, add_special_tokens=False, split_special_tokens=True)

    data = {"cases": [{"text": t, "ids": encode(t)} for t in texts],
            # As OpenAI Whisper builds a prompt: the last tokens of " " + text.
            "prompts": [{"text": p, "ids": [previous] + encode(" " + p.strip())[-limit:]} for p in prompts]}
    (out / "tokenizer.json").write_text(json.dumps(data, ensure_ascii=False, indent=1), encoding="utf-8")


def main():
    root = pathlib.Path(sys.argv[1] if len(sys.argv) > 1 else "model/whisper")
    out, audio_dir = root / "reference", root / "audio"
    out.mkdir(exist_ok=True)
    audio_dir.mkdir(exist_ok=True)

    checkpoint = str(root / "large-v3")
    processor = WhisperProcessor.from_pretrained(checkpoint)
    model = WhisperForConditionalGeneration.from_pretrained(checkpoint, dtype=torch.float32).cuda().eval()
    tokenizer = processor.tokenizer
    sot, transcribe, notimestamps = tokenizer.convert_tokens_to_ids(
        ["<|startoftranscript|>", "<|transcribe|>", "<|notimestamps|>"])
    languages = model.generation_config.lang_to_id

    index = []
    for name, code, audio, truth in clips(root):
        write_wav(audio_dir / f"{name}.wav", audio)
        audio = read_wav(audio_dir / f"{name}.wav")  # the samples the tests will see
        tensors, entry = {}, {"name": name, "language": code, "samples": len(audio), "truth": truth}

        with torch.inference_mode():
            for w in range(min(2, -(-len(audio) // WINDOW))):
                features = processor(audio[w * WINDOW:(w + 1) * WINDOW], sampling_rate=RATE,
                                     return_tensors="pt").input_features.cuda()
                encoded = model.model.encoder(features).last_hidden_state
                tensors[f"features.{w}"] = features[0].cpu().contiguous()
                tensors[f"encoder.{w}"] = encoded[0].cpu().contiguous()

            first = tensors["encoder.0"][None].cuda()

            def logits(ids):
                return model(encoder_outputs=(first,), decoder_input_ids=torch.tensor([ids]).cuda()).logits[0, -1]

            ids = [sot, languages[f"<|{code}|>"], transcribe, notimestamps]
            tensors["logits.first"] = logits(ids).cpu()
            probs = logits([sot])[list(languages.values())].softmax(-1)
            best = int(probs.argmax())
            entry["prompt_ids"] = ids
            entry["detected_language"] = list(languages)[best]
            entry["language_probability"] = float(probs[best])

            greedy = dict(language=code, task="transcribe", num_beams=1, do_sample=False)
            if len(audio) <= WINDOW:
                inputs = processor(audio, sampling_rate=RATE, return_tensors="pt", return_attention_mask=True)
            else:
                inputs = processor(audio, sampling_rate=RATE, return_tensors="pt", return_attention_mask=True,
                                   truncation=False, padding="longest")
            inputs = inputs.to("cuda")
            modes = [("timestamps", True)] + ([("plain", False)] if len(audio) <= WINDOW else [])
            for key, timestamps in modes:
                tokens = model.generate(**inputs, **greedy, return_timestamps=timestamps)[0].tolist()
                entry[key] = {"ids": tokens,
                              "text": tokenizer.decode(tokens, skip_special_tokens=True),
                              "raw": tokenizer.decode(tokens, skip_special_tokens=False, decode_with_timestamps=True)}

        save_file(tensors, out / f"{name}.safetensors")
        index.append(entry)
        print(f"{name}: {len(audio) / RATE:.1f}s detected {entry['detected_language']} "
              f"{entry['language_probability']:.3f}\n  ref : {truth}\n  hyp : {entry['timestamps']['text']}",
              flush=True)

    (out / "index.json").write_text(json.dumps(index, ensure_ascii=False, indent=1), encoding="utf-8")
    record_tokenizer(out, processor, [entry["truth"] for entry in index])


if __name__ == "__main__":
    main()

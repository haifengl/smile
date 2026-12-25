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
"""Records the transformers outputs that the SMILE MiniCPM-OCR tests compare against.

    minicpmocr_reference.py ROOT [CJK_FONT]

Reads ROOT/MiniCPM-OCR-1.0 (the checkpoint). Renders synthetic test images with
the DejaVu fonts (and CJK_FONT for the Chinese one) into ROOT/reference/images/
and writes ROOT/reference/cases.jsonl (prompt ids, grids, greedy tokens) and one
ROOT/reference/<case>.safetensors per image (processed pixels, vision features,
first-step logits). ROOT is model/ocr. Needs torch, torchvision, pillow,
safetensors and transformers 5.21 or later; downloads nothing.
"""
import json
import pathlib
import sys

import torch
from PIL import Image, ImageDraw, ImageFont, ImageOps
from safetensors.torch import save_file
from transformers import AutoModelForImageTextToText, AutoProcessor

FONT = "/usr/share/fonts/truetype/dejavu/"
WORDS = ("the quick brown fox jumps over the lazy dog while seven wizards quietly judge "
         "boxes of fresh mangoes near an old stone bridge").split()


def font(size, name="DejaVuSans.ttf"):
    return ImageFont.truetype(FONT + name, size)


def page(width, height, lines, size, margin=20, mode="RGB", background="white"):
    image = Image.new(mode, (width, height), background)
    draw = ImageDraw.Draw(image)
    for i, line in enumerate(lines):
        draw.text((margin, margin + i * size * 3 // 2), line, font=font(size), fill="black")
    return image


def sentences(count, per_line):
    return [f"{i + 1}. " + " ".join(WORDS[(i * 3 + j) % len(WORDS)] for j in range(per_line))
            for i in range(count)]


def table():
    image = Image.new("RGB", (800, 360), "white")
    draw = ImageDraw.Draw(image)
    rows = [["Item", "Qty", "Unit price", "Total"], ["Router", "2", "149.00", "298.00"],
            ["Cable", "10", "3.50", "35.00"], ["Rack", "1", "820.00", "820.00"],
            ["Sum", "", "", "1153.00"]]
    for r, row in enumerate(rows):
        for c, cell in enumerate(row):
            x, y = 20 + c * 190, 20 + r * 60
            draw.rectangle([x, y, x + 190, y + 60], outline="black", width=2)
            draw.text((x + 10, y + 16), cell, font=font(24), fill="black")
    return image


def formula():
    image = Image.new("RGB", (560, 160), "white")
    ImageDraw.Draw(image).text((30, 55), "E = mc²,   ∑ᵢ xᵢ² ≤ (∑ᵢ |xᵢ|)²", font=font(30, "DejaVuSerif.ttf"),
                               fill="black")
    return image


def seal():
    image = Image.new("RGB", (400, 400), "white")
    draw = ImageDraw.Draw(image)
    draw.ellipse([20, 20, 380, 380], outline=(200, 0, 0), width=8)
    draw.text((90, 120), "NORTH HARBOR", font=font(26, "DejaVuSans-Bold.ttf"), fill=(200, 0, 0))
    draw.text((150, 185), "★ 2026 ★", font=font(24), fill=(200, 0, 0))
    draw.text((105, 250), "APPROVED", font=font(34, "DejaVuSans-Bold.ttf"), fill=(200, 0, 0))
    return image


def make_images(directory, cjk):
    directory.mkdir(parents=True, exist_ok=True)
    images = {
        "tiny": page(60, 24, ["OK 42"], 12, margin=4),
        "small": page(320, 120, ["Invoice No. 7731", "Date: 2026-12-25", "Total: $1,153.00"], 20),
        "square": page(448, 448, sentences(12, 5), 16),
        "wide": page(900, 450, sentences(10, 9), 22),
        "tall": page(1400, 1800, sentences(38, 11), 26, margin=50),
        "strip": page(1600, 100, ["A single very long line of text to read: " + " ".join(WORDS[:8])], 28),
        "large": page(3000, 2200, sentences(30, 12), 44, margin=80),
        "table": table(),
        "formula": formula(),
        "seal": seal(),
        "gray": page(500, 200, ["Grayscale scan, line one", "and line two."], 24, mode="L", background=235),
    }
    alpha = Image.new("RGBA", (500, 160), (255, 0, 0, 0))
    ImageDraw.Draw(alpha).rectangle([10, 10, 490, 150], fill=(255, 255, 255, 255))
    ImageDraw.Draw(alpha).text((40, 60), "Transparent border", font=font(30), fill=(0, 0, 0, 255))
    images["alpha"] = alpha
    if cjk:
        image = Image.new("RGB", (640, 200), "white")
        draw = ImageDraw.Draw(image)
        for i, line in enumerate(["光学字符识别测试", "今天天气很好，我们去公园。", "价格：三百二十元"]):
            draw.text((30, 20 + i * 55), line, font=ImageFont.truetype(cjk, 34), fill="black")
        images["chinese"] = image
    files = {}
    for name, image in images.items():
        files[name] = directory / f"{name}.png"
        image.save(files[name])
    # A JPEG stored sideways with an EXIF orientation that stands it upright.
    exif = Image.Exif()
    exif[274] = 6
    upright = page(360, 480, ["Rotated by EXIF", "second line", "third line"], 26)
    files["exif"] = directory / "exif.jpg"
    upright.transpose(Image.Transpose.ROTATE_90).save(files["exif"], quality=95, exif=exif)
    return files


PROMPTS = {"table": "Table Recognition:", "formula": "Formula Recognition:", "seal": "Seal Recognition:"}


def main():
    root = pathlib.Path(sys.argv[1])
    model_dir = root / "MiniCPM-OCR-1.0"
    out = root / "reference"
    files = make_images(out / "images", sys.argv[2] if len(sys.argv) > 2 else None)
    processor = AutoProcessor.from_pretrained(model_dir)
    model = AutoModelForImageTextToText.from_pretrained(model_dir, dtype=torch.bfloat16, use_kernels=False).cuda().eval()
    cases = []
    for name, file in files.items():
        image = ImageOps.exif_transpose(Image.open(file)).convert("RGB")
        prompt = PROMPTS.get(name, "Text Recognition:")
        messages = [{"role": "user", "content": [{"type": "image"}, {"type": "text", "text": prompt}]}]
        text = processor.apply_chat_template(messages, tokenize=False, add_generation_prompt=True)
        inputs = processor(text=[text], images=[image], return_tensors="pt").to("cuda")
        ids = inputs["input_ids"][0].tolist()
        with torch.no_grad():
            features = model.model.get_image_features(inputs["pixel_values"], inputs["target_sizes"]).pooler_output
            logits = model(input_ids=inputs["input_ids"], pixel_values=inputs["pixel_values"],
                           target_sizes=inputs["target_sizes"], use_cache=False).logits[0, -1]
            generated = model.generate(**inputs, max_new_tokens=1024, do_sample=False)[0, len(ids):].tolist()
        tensors = {"pixel_values": inputs["pixel_values"].cpu().contiguous(),
                   "features.bf16": torch.cat(list(features)).float().cpu().contiguous(),
                   "logits.bf16": logits.float().cpu().contiguous()}
        save_file(tensors, out / f"{name}.safetensors")
        cases.append({"name": name, "file": f"images/{file.name}", "prompt": prompt, "text": text, "ids": ids,
                      "target_sizes": inputs["target_sizes"].tolist(), "generated": generated,
                      "answer": processor.tokenizer.decode(generated, skip_special_tokens=True)})
        print(name, image.size, len(ids), inputs["target_sizes"].tolist()[:2], len(generated),
              repr(cases[-1]["answer"][:80]), flush=True)

    # Vision features in float32, where the two implementations can be compared closely.
    model = model.float()
    for case in cases:
        image = ImageOps.exif_transpose(Image.open(out / case["file"])).convert("RGB")
        inputs = processor(text=[case["text"]], images=[image], return_tensors="pt").to("cuda")
        with torch.no_grad():
            features = model.model.get_image_features(inputs["pixel_values"], inputs["target_sizes"]).pooler_output
        path = out / f"{case['name']}.safetensors"
        from safetensors.torch import load_file
        tensors = load_file(path)
        tensors["features.f32"] = torch.cat(list(features)).cpu().contiguous()
        save_file(tensors, path)
    with open(out / "cases.jsonl", "w", encoding="utf-8") as f:
        for case in cases:
            f.write(json.dumps(case, ensure_ascii=False) + "\n")


if __name__ == "__main__":
    main()

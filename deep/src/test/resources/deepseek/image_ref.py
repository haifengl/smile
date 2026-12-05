"""Reference image preprocessing and prompt expansion of DeepSeek-V4.1 for DeepSeekImageCheck.

Run in a PyTorch image with the checkpoint mounted at /ck: python3 image_ref.py OUT_DIR
Writes, per case, meta.txt (nVitH nVitW nLlmH nLlmW), patches.bin (little-endian float32) and, for the dialogs,
tokens.txt / types.txt of the expanded prompt. The synthetic images are written to OUT_DIR as PNG files.
"""
import json, os, sys, types
import numpy as np
from PIL import Image
ck = "/ck"
sys.path.insert(0, ck + "/inference"); sys.path.insert(0, ck + "/encoding")
import image_processor
from encoding import encode_case
from transformers import AutoTokenizer

out = sys.argv[1]
os.makedirs(out, exist_ok=True)
cfg = json.load(open(ck + "/inference/config.json"))
a = types.SimpleNamespace(**cfg)
a.vision_enabled = True

rng = np.random.default_rng(7)
def synth(name, w, h, mode="RGB"):
    y, x = np.mgrid[0:h, 0:w]
    img = np.stack([(x * 255 // max(w - 1, 1)), (y * 255 // max(h - 1, 1)), ((x + y) * 7) % 256], -1).astype(np.uint8)
    img = np.clip(img.astype(int) + rng.integers(-20, 20, img.shape), 0, 255).astype(np.uint8)
    im = Image.fromarray(img)
    if mode == "RGBA":
        im = im.convert("RGBA"); im.putalpha(Image.fromarray(rng.integers(0, 255, (h, w)).astype(np.uint8)))
    p = f"{out}/{name}.png"; im.save(p); return p

paths = {
    "carrots": ck + "/inference/examples/images/carrots.jpeg",
    "corn": ck + "/inference/examples/images/corn.jpeg",
    "tiny": synth("tiny", 100, 60),
    "small_rgba": synth("small_rgba", 300, 200, "RGBA"),
    "wide": synth("wide", 4000, 300),
    "tall": synth("tall", 200, 3000),
    "big": synth("big", 3000, 2000),
    "odd": synth("odd", 571, 433),
}
for name, p in paths.items():
    patches, nh, nw, lh, lw = image_processor.load_image({"url": p}, a)
    d = f"{out}/{name}"; os.makedirs(d, exist_ok=True)
    open(d + "/meta.txt", "w").write(f"{nh} {nw} {lh} {lw}\n")
    patches.float().numpy().astype("<f4").tofile(d + "/patches.bin")
    print(name, tuple(patches.shape), lh, lw)

tok = AutoTokenizer.from_pretrained(ck)
dialogs = {
    "dialog1": [{"role": "user", "content": [{"type": "text", "text": "What is this?"},
                                              {"type": "image_url", "image_url": {"url": paths["odd"]}}]}],
    "dialog2": [{"role": "system", "content": "Be brief."},
                {"role": "user", "content": [{"type": "image_url", "image_url": {"url": paths["tiny"]}},
                                              {"type": "text", "text": "and"},
                                              {"type": "image_url", "image_url": {"url": paths["small_rgba"]}},
                                              {"type": "text", "text": "differ how?"}]}],
}
for name, msgs in dialogs.items():
    prompt, records = encode_case({"messages": msgs}, "chat")
    tokens, types_, images = image_processor.prepare_vl_inputs(prompt, records, tok, a)
    d = f"{out}/{name}"; os.makedirs(d, exist_ok=True)
    open(d + "/tokens.txt", "w").write(" ".join(map(str, tokens)))
    open(d + "/types.txt", "w").write(" ".join(map(str, types_)))
    open(d + "/prompt.txt", "w").write(prompt)
    print(name, len(tokens), [(i.start, i.n_vit_h, i.n_vit_w) for i in images])

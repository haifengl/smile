#!/usr/bin/env python3
"""Reference outputs for the image input of the Java Mistral 5 implementation.

Usage: mistral5_vision_oracle.py CHECKPOINT_DIR OUT_DIR   (needs mistral-common 2.0.0rc1 with OpenCV, torch)

Writes OUT_DIR/vision.safetensors and vision.json: a set of synthetic images with the pixels mistral-common prepares
from them, the features of the vision encoder (a float32 transcription of vLLM's pixtral.py, with the approximate GELU
that params.json asks for), and the token ids of dialogs that show these images.
"""
import glob
import json
import sys

import numpy as np
import torch
import torch.nn.functional as F
from mistral_common.protocol.instruct.chunk import ImageChunk, TextChunk
from mistral_common.protocol.instruct.messages import AssistantMessage, SystemMessage, UserMessage
from mistral_common.protocol.instruct.request import ChatCompletionRequest
from mistral_common.tokens.tokenizers.mistral import MistralTokenizer
from PIL import Image
from safetensors import safe_open
from safetensors.torch import save_file

# width, height, channels: tiny, small (enlarged to the grid), larger than the limit in both or one dimension, and RGBA
SHAPES = [(5, 3, 3), (100, 60, 3), (640, 480, 3), (2000, 100, 3), (3000, 2000, 3), (200, 150, 4), (1540, 28, 3)]
# each dialog: (role, parts); a part is a text or the index of an image
DIALOGS = [
    [("user", ["What is in this image?", 1])],
    [("user", [1, "Describe it."])],
    [("system", ["You are terse."]), ("user", ["First", 1, "second", 5, "which is wider?"])],
    [("user", [1]), ("assistant", ["A pattern."]), ("user", ["And this?", 5])],
    [("user", ["one "]), ("user", [1, 5]), ("assistant", ["ok"]), ("user", ["bye"])],
    [("user", ["alpha"]), ("user", ["beta", 1])],
    [("user", ["alpha"]), ("user", [1])],
    [("user", [1]), ("user", ["beta"]), ("user", ["gamma"])],
    [("user", ["al", "pha", 1])],
    [("user", [1, "x", 5])],
]


class Weights:
    def __init__(self, root):
        self.files = {}
        for path in sorted(glob.glob(root + "/consolidated*.safetensors")):
            f = safe_open(path, "pt")
            for key in f.keys():
                self.files[key] = f

    def get(self, name, device):
        return self.files[name].get_tensor(name).to(device).float()


def rms(x, w, eps=1e-5):
    return x * torch.rsqrt(x.pow(2).mean(-1, keepdim=True) + eps) * w


def encode(ck, pixels, args, device):
    """pixels [3, h, w] -> [tokens, dim]"""
    patch, merge = args["patch_size"], args["spatial_merge_size"]
    heads, layers = args["num_attention_heads"], args["num_hidden_layers"]
    x = F.conv2d(pixels[None].to(device), ck.get("vision_encoder.patch_conv.weight", device), stride=patch)[0]
    dim, ph, pw = x.shape
    x = rms(x.flatten(1).t(), ck.get("vision_encoder.ln_pre.weight", device))
    head_dim = dim // heads
    freqs = 1.0 / (args["rope_theta"] ** (torch.arange(0, head_dim, 2).float() / head_dim))
    rows = torch.arange(ph).repeat_interleave(pw)
    cols = torch.arange(pw).repeat(ph)
    angles = torch.cat([torch.outer(rows.float(), freqs[::2]), torch.outer(cols.float(), freqs[1::2])], 1)
    rotation = torch.polar(torch.ones_like(angles), angles).to(device)     # [n, head_dim / 2]

    def rotate(t):
        c = torch.view_as_complex(t.float().reshape(t.shape[0], heads, -1, 2))
        return torch.view_as_real(c * rotation[:, None, :]).reshape(t.shape).to(t.dtype)

    for i in range(layers):
        p = f"vision_encoder.transformer.layers.{i}."
        h = rms(x, ck.get(p + "attention_norm.weight", device))
        q, k, v = (h @ ck.get(p + f"attention.w{n}.weight", device).t() for n in "qkv")
        q, k = rotate(q), rotate(k)
        q, k, v = (t.reshape(t.shape[0], heads, head_dim).transpose(0, 1) for t in (q, k, v))
        a = F.scaled_dot_product_attention(q, k, v).transpose(0, 1).reshape(h.shape[0], dim)
        x = x + a @ ck.get(p + "attention.wo.weight", device).t()
        h = rms(x, ck.get(p + "ffn_norm.weight", device))
        y = F.silu(h @ ck.get(p + "feed_forward.w1.weight", device).t()) * (h @ ck.get(p + "feed_forward.w3.weight", device).t())
        x = x + y @ ck.get(p + "feed_forward.w2.weight", device).t()
    x = rms(x, ck.get("pre_mm_projector_norm.weight", device))
    # merge x merge patches to one token, channel-major like F.unfold
    grid = x.t().reshape(1, dim, ph, pw)
    x = F.unfold(grid, kernel_size=merge, stride=merge)[0].t()
    x = x @ ck.get("patch_merger.merging_layer.weight", device).t()
    x = F.gelu(x @ ck.get("vision_language_adapter.w_in.weight", device).t(), approximate="tanh")
    return x @ ck.get("vision_language_adapter.w_out.weight", device).t()


def image(width, height, channels, seed):
    rng = np.random.default_rng(seed)
    y, x = np.mgrid[0:height, 0:width]
    base = np.stack([x * 255 // max(width - 1, 1), y * 255 // max(height - 1, 1), (x // 8 + y // 8) % 2 * 255,
                     (x + y) * 255 // max(width + height - 2, 1)], -1)[..., :channels]
    noise = rng.integers(-40, 41, base.shape)
    return np.clip(base + noise, 0, 255).astype(np.uint8)


def main():
    root, out = sys.argv[1], sys.argv[2]
    params = json.load(open(root + "/params.json"))["vision_encoder"]
    tokenizer = MistralTokenizer.from_file(root + "/tekken.json")
    ck = Weights(root)
    device = "cuda" if torch.cuda.is_available() else "cpu"
    arrays = [image(w, h, c, i) for i, (w, h, c) in enumerate(SHAPES)]
    pils = [Image.fromarray(a, "RGBA" if a.shape[2] == 4 else "RGB") for a in arrays]
    tensors = {}
    encoder = tokenizer.instruct_tokenizer.image_encoder
    for i, (a, pil) in enumerate(zip(arrays, pils)):
        encoding = encoder(ImageChunk(image=pil))
        pixels = torch.from_numpy(np.ascontiguousarray(encoding.image)).float()
        tensors[f"image{i}"] = torch.from_numpy(a.copy())
        tensors[f"pixels{i}"] = pixels.contiguous()
        with torch.no_grad():
            tensors[f"features{i}"] = encode(ck, pixels, params, device).cpu().contiguous()
        print(i, SHAPES[i], "pixels", tuple(pixels.shape), "features", tuple(tensors[f"features{i}"].shape), flush=True)

    kinds = {"system": SystemMessage, "user": UserMessage, "assistant": AssistantMessage}
    for j, dialog in enumerate(DIALOGS):
        messages = []
        for role, parts in dialog:
            if all(isinstance(p, str) for p in parts) and len(parts) == 1:
                messages.append(kinds[role](content=parts[0]))
            else:
                messages.append(kinds[role](content=[TextChunk(text=p) if isinstance(p, str)
                                                     else ImageChunk(image=pils[p]) for p in parts]))
        ids = tokenizer.encode_chat_completion(ChatCompletionRequest(messages=messages)).tokens
        tensors[f"ids{j}"] = torch.tensor(ids, dtype=torch.int64)
        print("dialog", j, len(ids), "tokens")
    save_file(tensors, out + "/vision.safetensors")
    json.dump({"dialogs": DIALOGS, "images": len(SHAPES)}, open(out + "/vision.json", "w"))


if __name__ == "__main__":
    main()

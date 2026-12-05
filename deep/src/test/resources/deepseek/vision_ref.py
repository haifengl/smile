import sys, json, types, torch, numpy as np
from safetensors import safe_open
ck = "/ck"; sys.path.insert(0, ck + "/inference")
import vision, image_processor
cfg = json.load(open(ck + "/inference/config.json"))
a = types.SimpleNamespace(**{k: v for k, v in cfg.items()})
a.vision_n_layers = cfg["vision_n_layers"]
vit, ali = vision.ViT(a), vision.Aligner(a)
idx = json.load(open(ck + "/model.safetensors.index.json"))["weight_map"]
sd, asd = {}, {}
files = {}
for k, f in idx.items():
    if k.startswith(("vision.", "aligner.")):
        files.setdefault(f, []).append(k)
for f, ks in files.items():
    with safe_open(ck + "/" + f, "pt") as fh:
        for k in ks:
            (sd if k.startswith("vision.") else asd)[k.split(".", 1)[1]] = fh.get_tensor(k)
vit.load_state_dict(sd); ali.load_state_dict(asd)
vit = vit.cuda().to(torch.bfloat16)
for m in vit.modules():
    if isinstance(m, vision.RMSNorm): m.float()
ali = ali.cuda().to(torch.bfloat16)
torch.set_default_device("cuda")
img = sys.argv[2]
patches, nh, nw, lh, lw = image_processor.load_image({"url": img}, a)
out = sys.argv[1]
import os; os.makedirs(out, exist_ok=True)
with torch.inference_mode():
    p = patches.cuda()
    x = vit(p, nh, nw); y = ali(x, nh, nw)
print("patches", patches.shape, nh, nw, "vit", x.shape, "aligned", y.shape, lh, lw)
open(out + "/meta.txt", "w").write(f"{nh} {nw}\n")
patches.float().cpu().numpy().astype("<f4").tofile(out + "/patches.bin")
x.float().cpu().numpy().astype("<f4").tofile(out + "/vit.bin")
y.float().cpu().numpy().astype("<f4").tofile(out + "/aligned.bin")

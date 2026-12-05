"""Converts the MMMU validation parquet files (one per subject) into PNG/JPEG files and items.json: python3 mmmu_convert.py PARQUET_DIR OUT_DIR"""
import ast, io, json, os, sys
import pyarrow.parquet as pq
from PIL import Image
src, out = sys.argv[1], sys.argv[2]
os.makedirs(out, exist_ok=True)
items = []
for f in sorted(os.listdir(src)):
    if not f.endswith(".parquet"):
        continue
    subject = f[:-8]
    t = pq.read_table(os.path.join(src, f)).to_pylist()
    for r in t:
        files = []
        for k in range(1, 8):
            im = r.get("image_%d" % k)
            if not im or not im.get("bytes"):
                continue
            data = im["bytes"]
            p = "%s/%s_%d.png" % (out, r["id"], k)
            if len(data) > 1_200_000:     # keep request bodies small: re-encode large images as JPEG
                img = Image.open(io.BytesIO(data)).convert("RGB")
                img.thumbnail((1792, 1792))
                p = "%s/%s_%d.jpg" % (out, r["id"], k)
                img.save(p, quality=92)
            else:
                open(p, "wb").write(data)
            files.append(p)
        try:
            options = ast.literal_eval(r["options"])
        except Exception:
            options = []
        items.append({"id": r["id"], "subject": subject, "type": r["question_type"], "question": r["question"],
                      "options": options, "answer": r["answer"], "images": files})
json.dump(items, open(out + "/items.json", "w"))
print(len(items), "items,", sum(1 for i in items if i["type"] == "multiple-choice"), "multiple-choice")

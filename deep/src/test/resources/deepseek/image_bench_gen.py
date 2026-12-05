import json, os, random, sys
from PIL import Image, ImageDraw, ImageFont
out = sys.argv[1]; os.makedirs(out, exist_ok=True)
rnd = random.Random(2026)
COL = {"red": (220, 30, 30), "green": (30, 160, 50), "blue": (30, 70, 220), "yellow": (240, 210, 20), "black": (0, 0, 0), "purple": (130, 40, 170), "orange": (250, 140, 20)}
def font(sz): return ImageFont.load_default(size=sz)
items = []
def save(im, name, q, a, kind):
    p = f"{out}/{name}.png"; im.save(p); items.append({"file": p, "q": q, "a": a, "kind": kind})
for i in range(12):   # colour of the single shape
    c = rnd.choice(list(COL)); im = Image.new("RGB", (448, 448), "white"); d = ImageDraw.Draw(im)
    shape = rnd.choice(["circle", "square", "triangle"])
    if shape == "circle": d.ellipse((100, 100, 350, 350), fill=COL[c])
    elif shape == "square": d.rectangle((100, 100, 350, 350), fill=COL[c])
    else: d.polygon([(224, 80), (90, 360), (360, 360)], fill=COL[c])
    save(im, f"color{i}", f"What color is the {shape}? Answer with one word.", c, "color")
for i in range(12):   # count circles
    n = rnd.randint(1, 9); im = Image.new("RGB", (560, 420), "white"); d = ImageDraw.Draw(im); pts = []
    while len(pts) < n:
        x, y = rnd.randint(40, 520), rnd.randint(40, 380)
        if all((x - a) ** 2 + (y - b) ** 2 > 90 ** 2 for a, b in pts): pts.append((x, y))
    for x, y in pts: d.ellipse((x - 28, y - 28, x + 28, y + 28), fill=COL[rnd.choice(["red", "blue", "green"])])
    save(im, f"count{i}", "How many circles are in the image? Answer with a number only.", str(n), "count")
for i in range(12):   # OCR of a number
    s = str(rnd.randint(1000, 99999)); im = Image.new("RGB", (640, 220), "white"); ImageDraw.Draw(im).text((40, 50), s, fill="black", font=font(110))
    save(im, f"ocr{i}", "What number is written in the image? Answer with the number only.", s, "ocr")
for i in range(12):   # arithmetic read from the image
    a, b = rnd.randint(11, 60), rnd.randint(11, 60); im = Image.new("RGB", (640, 220), "white"); ImageDraw.Draw(im).text((40, 60), f"{a} + {b} = ?", fill="black", font=font(100))
    save(im, f"sum{i}", "Solve the sum shown in the image. Answer with the number only.", str(a + b), "sum")
for i in range(12):   # which side
    c1, c2 = rnd.sample(list(COL), 2); im = Image.new("RGB", (640, 320), "white"); d = ImageDraw.Draw(im)
    d.rectangle((60, 80, 260, 260), fill=COL[c1]); d.ellipse((380, 80, 580, 260), fill=COL[c2])
    save(im, f"side{i}", "What color is the shape on the right? Answer with one word.", c2, "position")
for i in range(12):   # bar chart: which bar is tallest
    names = ["A", "B", "C", "D"]; vals = rnd.sample(range(20, 200, 10), 4); im = Image.new("RGB", (560, 320), "white"); d = ImageDraw.Draw(im)
    for j, (nm, v) in enumerate(zip(names, vals)):
        x = 60 + j * 120; d.rectangle((x, 280 - v, x + 70, 280), fill=(60, 90, 200)); d.text((x + 25, 288), nm, fill="black", font=font(26))
    save(im, f"bar{i}", "Which bar is the tallest: A, B, C or D? Answer with the letter only.", names[vals.index(max(vals))], "chart")
json.dump(items, open(out + "/items.json", "w")); print(len(items), "items")

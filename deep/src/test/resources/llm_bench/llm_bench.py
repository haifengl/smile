"""Small self-checking benchmark for a served chat model (reasoning models included).

usage: llm_bench.py <base-url> [images-dir-with-items.json]
Text: 24 multi-step arithmetic word problems and 16 "what does this code print" questions, generated with a fixed seed and
checked by computing the answer here. Images (optional): the 72 generated images of deepseek/image_bench_gen.py.
Every question is asked with temperature 0 and a generous max_tokens (the reasoning is hidden, the answer follows it);
a question counts when its expected answer is the last number / the only token of the reply. Prints BENCH lines.
"""
import base64, collections, concurrent.futures as cf, json, random, re, sys, urllib.request

URL = sys.argv[1].rstrip("/") + "/v1/chat/completions"
rnd = random.Random(7)


def ask(content, max_tokens=3000):
    body = {"max_tokens": max_tokens, "temperature": 0, "messages": [{"role": "user", "content": content}]}
    r = urllib.request.Request(URL, json.dumps(body).encode(), {"Content-Type": "application/json"})
    return json.load(urllib.request.urlopen(r, timeout=1800))["choices"][0]["message"]["content"] or ""


def last_number(text):
    nums = re.findall(r"-?\d[\d,]*\.?\d*", text.replace("**", ""))
    return nums[-1].replace(",", "").rstrip(".") if nums else ""


items = []
for i in range(24):
    a, b, c, d = rnd.randint(12, 90), rnd.randint(3, 19), rnd.randint(5, 60), rnd.randint(2, 9)
    kind = i % 3
    if kind == 0:
        q, ans = f"A shop sells {a} boxes with {b} pens each. It then sells {c} pens and receives {d} more boxes of {b} pens. How many pens does it have now? Answer with the number only.", a * b - c + d * b
    elif kind == 1:
        q, ans = f"A train goes {a} km/h for {d} hours, then {b + 20} km/h for {c % 7 + 1} hours. What is the total distance in km? Answer with the number only.", a * d + (b + 20) * (c % 7 + 1)
    else:
        q, ans = f"What is ({a} + {b}) * {d} - {c}? Answer with the number only.", (a + b) * d - c
    items.append(("math", q, str(ans)))
SNIPS = [
    "x = [i * i for i in range(6)]\nprint(sum(x[2:5]))",
    "s = 'banana'\nprint(s.count('an') + s.index('n'))",
    "def f(n):\n    return 1 if n < 2 else f(n-1) + f(n-2)\nprint(f(10))",
    "d = {}\nfor w in 'a b a c b a'.split():\n    d[w] = d.get(w, 0) + 1\nprint(d['a'] * 10 + d['b'])",
    "print(len(set([3, 1, 3, 2, 1, 5])))",
    "a = [5, 3, 8, 1]\na.sort()\nprint(a[1] * a[-1])",
    "print(sum(range(1, 11)) % 7)",
    "t = 0\nfor i in range(1, 6):\n    if i % 2: t += i\n    else: t -= i\nprint(t)",
    "print(int('101', 2) + int('11', 2))",
    "x = 10\nwhile x > 1:\n    x = x // 2 if x % 2 == 0 else 3 * x + 1\nprint(x)",
    "print(max('apple', 'fig', 'banana', key=len).count('a'))",
    "print(sum(1 for i in range(1, 50) if i % 3 == 0 and i % 5 != 0))",
    "m = [[1, 2], [3, 4]]\nprint(m[0][1] * m[1][0] - m[0][0] * m[1][1])",
    "print(' '.join('ab cd ef'.split()[::-1]).index('c'))",
    "print(2 ** 10 // 3 + 7 % 4)",
    "print(len(str(2 ** 64)))",
]
import contextlib, io
for code in SNIPS:
    buf = io.StringIO()
    with contextlib.redirect_stdout(buf):   # the expected answer is what the (fixed, our own) snippet prints
        exec(code, {})
    items.append(("code", f"What does this Python program print? Answer with the number only.\n\n{code}", buf.getvalue().strip()))
if len(sys.argv) > 2:
    for it in json.load(open(sys.argv[2] + "/items.json")):
        items.append(("image:" + it["kind"], it, it["a"]))


def run(it):
    kind, q, ans = it
    if isinstance(q, dict):
        uri = "data:image/png;base64," + base64.b64encode(open(q["file"].replace("/t/", sys.argv[2].rstrip("/") + "/"), "rb").read()).decode()
        out = ask([{"type": "image_url", "image_url": {"url": uri}}, {"type": "text", "text": q["q"]}], 1500)
        t = out.lower().replace("*", "").replace(".", "")
        return kind, ans, out, ans.lower() in t.split() or t.strip() == ans.lower()
    out = ask(q)
    return kind, ans, out, last_number(out) == ans


ok, tot, wrong = collections.Counter(), collections.Counter(), []
with cf.ThreadPoolExecutor(4) as ex:
    for kind, ans, out, good in ex.map(run, items):
        k = kind.split(":")[0] if kind.startswith("image") else kind
        tot[kind] += 1; ok[kind] += good
        if not good:
            wrong.append((kind, ans, out.strip()[-60:].replace("\n", " ")))
for k in tot:
    print(f"BENCH {k}: {ok[k]}/{tot[k]}")
print("BENCH total:", sum(ok.values()), "/", sum(tot.values()))
for w in wrong:
    print("BENCH wrong:", w)

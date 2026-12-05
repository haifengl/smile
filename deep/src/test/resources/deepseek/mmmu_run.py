"""Scores the multiple-choice MMMU questions against the chat server: python3 mmmu_run.py DIR [limit] [threads]"""
import base64, collections, concurrent.futures, json, re, sys, urllib.request, urllib.error
d = sys.argv[1]
limit = int(sys.argv[2]) if len(sys.argv) > 2 else 10**9
threads = int(sys.argv[3]) if len(sys.argv) > 3 else 4
items = [i for i in json.load(open(d + "/items.json")) if i["type"] == "multiple-choice" and i["options"]][:limit]
def uri(p):
    mime = "image/png" if p.endswith(".png") else "image/jpeg"
    return "data:%s;base64,%s" % (mime, base64.b64encode(open(p, "rb").read()).decode())
def ask(it):
    letters = "ABCDEFGHIJ"
    q = it["question"] + "\n" + "\n".join("%s. %s" % (letters[k], o) for k, o in enumerate(it["options"])) + \
        "\nAnswer with the option's letter from the given choices directly."
    content = [{"type": "image_url", "image_url": {"url": uri(p)}} for p in it["images"]] + [{"type": "text", "text": q}]
    body = {"model": "deepseek", "max_tokens": 16, "temperature": 0, "messages": [{"role": "user", "content": content}]}
    r = urllib.request.Request("http://localhost:8081/v1/chat/completions", json.dumps(body).encode(), {"Content-Type": "application/json"})
    try:
        a = json.load(urllib.request.urlopen(r, timeout=900))["choices"][0]["message"]["content"].strip()
    except urllib.error.HTTPError as e:
        return it, "HTTP%d" % e.code
    except Exception as e:
        return it, "ERR " + str(e)[:40]
    m = re.search(r"\b([A-J])\b", a)
    return it, m.group(1) if m else a[:20]
ok, tot, skipped = collections.Counter(), collections.Counter(), collections.Counter()
with concurrent.futures.ThreadPoolExecutor(threads) as ex:
    for n, (it, a) in enumerate(ex.map(ask, items)):
        if a.startswith(("HTTP", "ERR")):
            skipped[a[:8]] += 1
            continue
        tot[it["subject"]] += 1
        ok[it["subject"]] += (a == it["answer"])
        if n % 50 == 0:
            print("MMMU progress", n, "/", len(items), sum(ok.values()), "/", sum(tot.values()), flush=True)
for s in sorted(tot):
    print("MMMU %-34s %3d/%3d  %.1f%%" % (s, ok[s], tot[s], 100.0 * ok[s] / tot[s]))
print("MMMU total (multiple-choice, validation): %d/%d = %.1f%%; skipped %s" % (sum(ok.values()), sum(tot.values()), 100.0 * sum(ok.values()) / max(1, sum(tot.values())), dict(skipped)))

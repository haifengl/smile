import base64, json, sys, time, urllib.request, collections
items = json.load(open(sys.argv[1] + "/items.json"))
def ask(it):
    uri = "data:image/png;base64," + base64.b64encode(open(it["file"], "rb").read()).decode()
    body = {"model": "deepseek", "max_tokens": 40, "temperature": 0, "messages": [{"role": "user", "content": [
        {"type": "image_url", "image_url": {"url": uri}}, {"type": "text", "text": it["q"]}]}]}
    r = urllib.request.Request("http://localhost:8081/v1/chat/completions", json.dumps(body).encode(), {"Content-Type": "application/json"})
    return json.load(urllib.request.urlopen(r, timeout=600))["choices"][0]["message"]["content"].strip()
ok, tot, wrong = collections.Counter(), collections.Counter(), []
for it in items:
    a = ask(it); good = it["a"].lower() in a.lower().replace("*", "").replace(".", "").split() or a.lower().replace("*", "").strip(". ") == it["a"].lower()
    tot[it["kind"]] += 1; ok[it["kind"]] += good
    if not good: wrong.append((it["file"].split("/")[-1], it["a"], a[:60]))
for k in tot: print(f"BENCH {k}: {ok[k]}/{tot[k]}")
print("BENCH total:", sum(ok.values()), "/", sum(tot.values()))
for w in wrong: print("BENCH wrong:", w)

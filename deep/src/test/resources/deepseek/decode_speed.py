import json, sys, time, urllib.request
n = int(sys.argv[1])
filler = "The sky was grey and the market was quiet that morning. "
body = filler * n
def ask(q, mt):
    req = {"model": "deepseek", "max_tokens": mt, "temperature": 0, "messages": [{"role": "user", "content": body + "\n" + q}]}
    r = urllib.request.Request("http://localhost:8081/v1/chat/completions", json.dumps(req).encode(), {"Content-Type": "application/json"})
    t = time.time()
    d = json.load(urllib.request.urlopen(r, timeout=1200))
    return time.time() - t, d["usage"], d["choices"][0]["message"]["content"]
t1, u1, c1 = ask("Write a long story about the market.", 1)
t2, u2, c2 = ask("Write a long story about the market.", 201)
print("prompt", u2["prompt_tokens"], "prefill-ish", round(t1, 1), "s; 201 tokens in", round(t2, 1), "s; decode ~", round(200 / max(t2 - 0.5, 0.1), 1), "tok/s (second request resumes from the prefix cache)")

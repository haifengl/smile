#!/usr/bin/env python3
"""Reference implementation of the Mistral 5 Flash text model in plain PyTorch, for checking the Java port.

Transcribed from Mistral's vLLM fork (Mistral5-NemoChonk-Preview, commit 16916ca8d880, mistral_large5/nvidia), which
cannot run on A100. No compiled vLLM code. The blocks are spread over all visible GPUs (experts stay 4-bit and are
dequantised per use), and decoding is incremental. See halo/docs/design/llm/MISTRAL5.md.

  mistral5_oracle.py CKPT chat "What is the capital of France?"       greedy reply
  mistral5_oracle.py CKPT dump OUT.safetensors --tokens ids.json     per-block streams and logits of one prompt
  mistral5_oracle.py CKPT mtp SEQUENCES.json                        accept rate of the MTP drafter
"""
import argparse
import json
import math
import sys
import time

import torch
import torch.nn.functional as F
from safetensors import safe_open
from safetensors.torch import save_file

BF16, F32 = torch.bfloat16, torch.float32
HIDDEN, STREAMS, MAX_FORGET, EPS = 5632, 3, 0.1, 1e-5
E2M1 = [0.0, 0.5, 1.0, 1.5, 2.0, 3.0, 4.0, 6.0, -0.0, -0.5, -1.0, -1.5, -2.0, -3.0, -4.0, -6.0]


class Checkpoint:
    def __init__(self, root):
        self.root = root
        self.params = json.load(open(f"{root}/params.json"))
        self.index = json.load(open(f"{root}/consolidated.safetensors.index.json"))["weight_map"]
        self.handles = {}

    def get(self, name, device):
        shard = self.index[name]
        if shard not in self.handles:
            self.handles[shard] = safe_open(f"{self.root}/{shard}", framework="pt")
        return self.handles[shard].get_tensor(name).to(device)


def blocks_of(pattern):
    """[(sublayer index of the mixer, 'M' or '*', None | '-' | 'E')]"""
    out = []
    for i, c in enumerate(pattern):
        if c in "M*":
            out.append([i, c, None])
        else:
            out[-1][2] = c
    return out


def rms(x, w, eps=EPS):
    f = x.float()
    return (f * torch.rsqrt(f.pow(2).mean(-1, keepdim=True) + eps) * w.float()).to(BF16)


def read(streams, logit, norm):
    factor = torch.sigmoid(logit.float()).to(BF16).float()
    mix = (streams.float().view(-1, STREAMS, HIDDEN) * factor[None, :, None]).sum(1)
    return rms(mix, norm)


def write(streams, update, write_logit, retention_logit):
    w = 2 * torch.sigmoid(write_logit.float())
    keep = 1 - MAX_FORGET * torch.sigmoid(-retention_logit.float())
    s = streams.float().view(-1, STREAMS, HIDDEN)
    return (s * keep[None, :, None] + update.float()[:, None, :] * w[None, :, None]).to(BF16).view(streams.shape)


def lin(x, w):
    return F.linear(x, w)


def act(x):
    """relu(16 tanh(x / 16))^2, evaluated in float32."""
    return torch.relu(16.0 * torch.tanh(x.float() / 16.0)).square().to(BF16)


def pow2_scale(amax):
    """The power of two at or above amax / 448, and its reciprocal (0 for 0)."""
    bits = (amax / 448.0).view(torch.int32)
    scale = ((bits + 0x7FFFFF) & 0x7F800000).view(F32)
    return scale, torch.where(scale == 0, torch.zeros_like(scale), 1.0 / scale)


def fp8(x, group):
    """Fake-quantises the last dimension in groups: (e4m3 values as float32, scales [..., n_groups])."""
    g = x.float().unflatten(-1, (-1, group))
    scale, inv = pow2_scale(g.abs().amax(-1))
    q = (g * inv[..., None]).clamp(-448, 448).to(torch.float8_e4m3fn).float()
    return q.flatten(-2), scale


def fp8_round_trip(x, group):
    q, scale = fp8(x, group)
    return (q.unflatten(-1, (-1, group)) * scale[..., None]).flatten(-2)


class Gdp:
    def __init__(self, ck, p, dev):
        t = lambda n: ck.get(f"{p}.{n}", dev)
        self.wq, self.wk, self.wv = t("attention.wq.weight"), t("attention.wk.weight"), t("attention.wv.weight")
        self.wz, self.wo = t("attention.wo_gate.weight"), t("attention.wo.weight")
        self.wd, self.wb = t("attention.w_decay.weight"), t("attention.w_beta.weight")
        self.conv = torch.cat([t(f"attention.{n}_conv1d.weight") for n in "qkv"]).float()
        self.a_log, self.dt_bias = t("attention.decay.A_log").float(), t("attention.decay.dt_bias").float()
        self.o_norm = t("attention.o_norm.weight")
        self.lower = ck.params["gdp"]["decay"]["lower_bound"]

    def __call__(self, x, state):
        T = x.shape[0]
        qkv = torch.cat([lin(x, self.wq), lin(x, self.wk), lin(x, self.wv)], -1).float()
        if state is None:
            state = {"tail": qkv.new_zeros(3, qkv.shape[1]),
                     "S": qkv.new_zeros(40, 64, 128)}
        ext = torch.cat([state["tail"], qkv])
        y = sum(ext[i:i + T] * self.conv[None, :, i] for i in range(4))
        state["tail"] = ext[-3:].clone()
        y = F.silu(y).to(BF16).float()
        q = y[:, :5120].view(T, 40, 128)
        k = y[:, 5120:20480].view(T, 40, 3, 128)
        v = y[:, 20480:].view(T, 40, 3, 64)
        d = lin(x, self.wd).float() + self.dt_bias
        softplus = torch.where(d <= 20, torch.log1p(torch.exp(d)), d)
        decay = torch.exp(torch.clamp_min(-torch.exp(self.a_log) * softplus, self.lower))
        beta = torch.sigmoid(lin(x, self.wb).float()).view(T, 40, 3)
        q = q * torch.rsqrt(q.pow(2).sum(-1, keepdim=True) + 1e-6) / math.sqrt(128)
        k = k * torch.rsqrt(k.pow(2).sum(-1, keepdim=True) + 1e-6)
        S = state["S"]
        o = q.new_zeros(T, 40, 64)
        for t in range(T):
            S = S * decay[t, :, None, None]
            for j in range(3):
                kj = k[t, :, j]
                delta = beta[t, :, j, None] * (v[t, :, j] - torch.einsum("hvk,hk->hv", S, kj))
                S = S + delta[:, :, None] * kj[:, None, :]
            o[t] = torch.einsum("hvk,hk->hv", S, q[t])
        state["S"] = S
        z = lin(x, self.wz).view(T, 40, 64)
        o = o.to(BF16) * F.silu(z.float()).to(BF16)
        o = rms(o, self.o_norm.view(40, 64)).flatten(1)
        return lin(o, self.wo), state


class Dsa:
    def __init__(self, ck, p, dev, fp8_cache=True):
        self.cache = (lambda x: fp8_round_trip(x, 128)) if fp8_cache else (lambda x: x.float())
        t = lambda n: ck.get(f"{p}.attention.{n}", dev)
        self.wq, self.wk, self.wv, self.wo = (t(f"{n}.weight") for n in ("wq", "wk", "wv", "wo"))
        self.q_norm_w, self.q_norm_b = t("indexer.q_input_norm.weight"), t("indexer.q_input_norm.bias")
        self.k_norm_w, self.k_norm_b = t("indexer.k_norm.weight"), t("indexer.k_norm.bias")
        self.wq_b, self.wk_i, self.wp = t("indexer.wq_b.weight"), t("indexer.wk.weight"), t("indexer.weights_proj.weight")
        self.topk = ck.params["dsa"]["topk"]

    def __call__(self, x, state):
        T = x.shape[0]
        if state is None:
            state = {"k": x.new_zeros(0, 256, dtype=F32), "v": x.new_zeros(0, 256, dtype=F32),
                     "ik": x.new_zeros(0, 128, dtype=F32)}
        q = lin(x, self.wq).view(T, 32, 256).float()
        state["k"] = torch.cat([state["k"], self.cache(lin(x, self.wk))])
        state["v"] = torch.cat([state["v"], self.cache(lin(x, self.wv))])

        qn = F.layer_norm(x.float(), (HIDDEN,), self.q_norm_w.float(), self.q_norm_b.float(), 1e-6).to(BF16)
        iq, iq_scale = fp8(lin(qn, self.wq_b).view(T, 8, 128), 128)
        w = lin(x, self.wp).float() * iq_scale[..., 0] * (128 ** -0.5 * 8 ** -0.5)
        ik = F.layer_norm(lin(x, self.wk_i).float(), (128,), self.k_norm_w.float(), self.k_norm_b.float(), 1e-6)
        state["ik"] = torch.cat([state["ik"], fp8_round_trip(ik.to(BF16), 128)])

        n, past = state["k"].shape[0], state["k"].shape[0] - T
        out = q.new_zeros(T, 32, 256)
        for a in range(0, T, 64):
            b = min(T, a + 64)
            score = (torch.relu(torch.einsum("thd,sd->ths", iq[a:b], state["ik"])) * w[a:b, :, None]).sum(1)
            position = torch.arange(n, device=x.device)
            score = score.masked_fill(position[None] > past + torch.arange(a, b, device=x.device)[:, None],
                                      float("-inf"))
            for t in range(a, b):
                visible = past + t + 1
                sel = score[t - a, :visible].topk(min(self.topk, visible)).indices
                s = torch.einsum("hd,sd->hs", q[t], state["k"][sel]) / 16.0
                out[t] = torch.softmax(s, -1) @ state["v"][sel]
        return lin(out.flatten(1).to(BF16), self.wo), state


class Moe:
    def __init__(self, ck, p, dev, flush):
        t = lambda n: ck.get(f"{p}.{n}", dev)
        self.gate = t("gate.weight").float()
        self.bias = t("router_biases").float()
        self.down, self.up = t("routed_expert_down_proj.weight"), t("routed_expert_up_proj.weight")
        self.norm = t("routed_expert_norm.weight")
        self.shared1, self.shared2 = t("shared_experts.w1.weight"), t("shared_experts.w2.weight")
        self.w1 = [t(f"experts.{e}.w1.weight") for e in range(512)]
        self.s1 = [t(f"experts.{e}.w1.weight_scale") for e in range(512)]
        self.w2 = [t(f"experts.{e}.w2.weight") for e in range(512)]
        self.s2 = [t(f"experts.{e}.w2.weight_scale") for e in range(512)]
        self.lut = torch.tensor(E2M1, device=dev)
        self.flush = flush
        self.scale = ck.params["moe"]["routed_scale"]

    def dequant(self, w, s):
        raw = w.view(torch.uint8)
        values = torch.stack((self.lut[(raw & 0xF).long()], self.lut[(raw >> 4).long()]), -1)
        e = s.view(torch.uint8).int()
        scale = (e << 23).view(F32)  # an E8M0 byte is a float32 exponent field
        if self.flush:  # keep only the `flush` largest powers of two of the matrix (15: E4M3 normals, as NVFP4)
            scale = torch.where(e < e.max() - (self.flush - 1), 0.0, scale)
        return (values.view(*e.shape, 32) * scale[..., None]).view(e.shape[0], -1).to(BF16)

    def routed(self, shortcut):
        logits = shortcut.float() @ self.gate.T
        ids = (logits + self.bias).topk(10, -1).indices
        weights = torch.sigmoid(logits.gather(1, ids))
        weights = weights / weights.sum(-1, keepdim=True) * self.scale
        down = lin(shortcut, self.down)
        out = down.new_zeros(down.shape, dtype=F32)
        for e in ids.unique().tolist():
            rows, slot = (ids == e).nonzero(as_tuple=True)
            y = lin(act(lin(down[rows], self.dequant(self.w1[e], self.s1[e]))), self.dequant(self.w2[e], self.s2[e]))
            out.index_add_(0, rows, y.float() * weights[rows, slot, None])
        return lin(rms(out, self.norm), self.up)

    def shared(self, x):
        return lin(act(lin(x, self.shared1)), self.shared2)


class Block:
    def __init__(self, ck, spec, dev, flush):
        n, mixer, ffn = spec
        p = f"layers.{n}"
        # MoE weights sit under the mixer's sublayer index, dense FFN weights under the index of the "-" after it
        fp = f"layers.{n + 1}" if ffn == "-" else p
        t = lambda name: ck.get(f"{p}.{name}", dev)
        ft = lambda name: ck.get(f"{fp}.{name}", dev)
        def connection(get, c):
            return (get(f"{c}_connection.reader.read_logit"), get(f"{c}_connection.writer.write_logit"),
                    get(f"{c}_connection.writer.discount.retention_logit"))
        self.dev, self.ffn_kind = dev, ffn
        self.attn_norm, self.attn_conn = t("attention_norm.weight"), connection(t, "attention")
        self.attn = (Gdp if mixer == "M" else Dsa)(ck, p, dev)
        if ffn:
            self.ffn_norm, self.ffn_conn = ft("ffn_norm.weight"), connection(ft, "ffn")
        if ffn == "E":
            self.moe = Moe(ck, p, dev, flush)
            self.short_norm, self.short_logit = t("shortcut_moe_pre_norm.weight"), t("shortcut_moe_reader.read_logit")
        elif ffn == "-":
            self.w1, self.w2 = ft("ffn.ffn.w1.weight"), ft("ffn.ffn.w2.weight")

    def __call__(self, streams, state):
        shortcut = read(streams, self.short_logit, self.short_norm) if self.ffn_kind == "E" else None
        y, state = self.attn(read(streams, self.attn_conn[0], self.attn_norm), state)
        streams = write(streams, y, self.attn_conn[1], self.attn_conn[2])
        if self.ffn_kind:
            x = read(streams, self.ffn_conn[0], self.ffn_norm)
            if self.ffn_kind == "E":
                update = self.moe.shared(x).float() + self.moe.routed(shortcut).float()
            else:
                update = lin(act(lin(x, self.w1)), self.w2)
            streams = write(streams, update, self.ffn_conn[1], self.ffn_conn[2])
        return streams, state


class Drafter:
    """The bundled MTP drafter: one sparse-attention and MoE layer, applied once per draft.

    Its input at position p is the token at p + 1 and the target's hidden state at p; its output predicts the token at
    p + 2. The caches hold every position, written with the target's true states; a draft step appends one entry that a
    later absorb overwrites.
    """

    def __init__(self, ck, dev, fp8_cache):
        p = "mtp_layers.0"
        t = lambda n: ck.get(n, dev)
        self.dev = dev
        self.linear, self.norm = t("mtp_linear.weight"), t("mtp_norm.weight")
        self.norm_e, self.norm_h = t("mtp_norm_e.weight"), t("mtp_norm_h.weight")
        self.attn_norm, self.ffn_norm = t(f"{p}.attention_norm.weight"), t(f"{p}.ffn_norm.weight")
        self.dsa = Dsa(ck, p, dev, fp8_cache)
        self.moe = Moe(ck, p, dev, 0)

    def __call__(self, embeddings, hidden, state):
        x = lin(torch.cat([rms(embeddings, self.norm_e), rms(hidden, self.norm_h)], -1), self.linear)
        y, state = self.dsa(rms(x, self.attn_norm), state)
        r = x + y
        z = rms(r, self.ffn_norm)
        r = r + (self.moe.shared(z).float() + self.moe.routed(z).float()).to(BF16)
        return rms(r, self.norm), state


@torch.inference_mode()
def measure_drafts(model, drafter, tokens, prompt_len, depth=3):
    """Walks a sequence the target produced, drafting as speculative decoding would, and counts the drafts that match.

    Returns (accepted drafts of each round, hits of the first draft at every generated position, positions, how often
    the reference's top token is the sequence's next token)."""
    states, part = [None] * len(model.blocks), {}
    logits = model.forward(tokens, states, part, last_only=False)
    dev = drafter.dev
    hidden = part["hidden"].to(dev)
    ids = torch.tensor(tokens, device=model.embed.device)
    embeddings = model.embed[ids].to(dev)
    top = logits.argmax(-1).cpu()
    agree = sum(int(top[i]) == tokens[i + 1] for i in range(prompt_len - 1, len(tokens) - 1))

    def draft(h):
        return int((h[-1:].float() @ model.head.to(dev).T).argmax()) if h.shape[0] else None

    # the true entries: (token p + 1, hidden p) for every p with a next token
    out, state = drafter(embeddings[1:], hidden[:-1], None)
    first = (out.float() @ model.head.to(dev).T).argmax(-1).cpu()
    first_hits = sum(int(first[n - 1]) == tokens[n + 1] for n in range(prompt_len, len(tokens) - 1))
    positions = len(tokens) - 1 - prompt_len

    accepted = []
    n = prompt_len  # tokens[:n] are processed by the target, tokens[n] is known
    while n + 1 < len(tokens):
        h = out[n - 1:n]
        token = int(first[n - 1])
        cache = {k: v[:n] for k, v in state.items()}
        hits = 0
        while hits < depth and n + 1 + hits < len(tokens) and token == tokens[n + 1 + hits]:
            hits += 1
            if hits < depth:
                e = model.embed[token:token + 1].to(dev)
                h, cache = drafter(e, h, cache)
                token = draft(h)
        accepted.append(hits)
        n += hits + 1
    return accepted, first_hits, positions, agree


class Model:
    def __init__(self, root, flush=0, num_blocks=None):
        ck = Checkpoint(root)
        specs = blocks_of(ck.params["hybrid_layer_pattern"])[:num_blocks]
        gpus = torch.cuda.device_count()
        start = time.time()
        self.embed = ck.get("tok_embeddings.weight", "cuda:0")
        self.blocks = []
        for i, spec in enumerate(specs):
            self.blocks.append(Block(ck, spec, f"cuda:{i * gpus // len(specs)}", flush))
        last = self.blocks[-1].dev
        self.readout = ck.get("wide_residual_readout.read_logit", last)
        self.norm = ck.get("norm.weight", last)
        self.head = ck.get("output.weight", last).float()
        print(f"loaded {len(specs)} blocks in {time.time() - start:.0f}s", file=sys.stderr)

    @torch.inference_mode()
    def forward(self, tokens, states, trace=None, last_only=True):
        """Appends tokens to the sequence held in states; returns the float32 logits."""
        ids = torch.tensor(tokens, device=self.embed.device)
        streams = self.embed[ids].repeat(1, STREAMS)
        for i, block in enumerate(self.blocks):
            streams, states[i] = block(streams.to(block.dev), states[i])
            if trace is not None:
                trace[f"block.{i}"] = streams.cpu()
        h = read(streams, self.readout, self.norm)
        if trace is not None:
            trace["hidden"] = h.cpu()
        return (h[-1:] if last_only else h).float() @ self.head.T

    def generate(self, tokens, max_new, eos=2):
        states = [None] * len(self.blocks)
        out, feed = [], tokens
        while len(out) < max_new:
            token = int(self.forward(feed, states)[-1].argmax())
            if token == eos:
                break
            out.append(token)
            feed = [token]
        return out


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("checkpoint")
    ap.add_argument("command", choices=["chat", "dump", "mtp"])
    ap.add_argument("arg", nargs="+", help="chat: one or more prompts; dump: the output file; mtp: a JSON list of sequences, each "
                    "{name, mode, prompt, completion} with token ids")
    ap.add_argument("--tokens", help="dump: a JSON list of prompt token ids")
    ap.add_argument("--split", type=int, default=0, metavar="N", help="dump: decode the last N tokens one at a time")
    ap.add_argument("--effort", default="low", choices=["low", "high", "max"])
    ap.add_argument("--max-new", type=int, default=64)
    ap.add_argument("--blocks", type=int, help="only the first N blocks (a slice for tests)")
    ap.add_argument("--flush", type=int, default=0, metavar="N",
                    help="zero the expert scales below the N largest powers of two of their matrix (NVFP4 holds 15)")
    args = ap.parse_args()
    model = Model(args.checkpoint, args.flush, args.blocks)
    if args.command == "mtp":
        sequences = json.load(open(args.arg[0]))
        ck = Checkpoint(args.checkpoint)
        for fp8_cache in (True, False):
            drafter = Drafter(ck, model.blocks[-1].dev, fp8_cache)
            total = {}
            for q in sequences:
                if len(q["completion"]) < 8:
                    continue
                tokens = q["prompt"] + q["completion"]
                accepted, first_hits, positions, agree = measure_drafts(model, drafter, tokens, len(q["prompt"]))
                t = total.setdefault(q["mode"], [[], 0, 0, 0, 0])
                t[0] += accepted
                t[1] += first_hits
                t[2] += positions
                t[3] += agree
                t[4] += len(q["completion"])
                print(f"{'fp8' if fp8_cache else 'bf16'} {q['mode']} {q['name']}: {len(tokens)} tokens, "
                      f"{sum(accepted) / max(1, len(accepted)):.2f} accepted per round over {len(accepted)} rounds, "
                      f"top-1 {agree}/{len(q['completion'])}", flush=True)
            for mode, (accepted, first_hits, positions, agree, generated) in total.items():
                hist = [accepted.count(i) / len(accepted) for i in range(4)]
                print(f"TOTAL {'fp8' if fp8_cache else 'bf16'} cache, {mode}: {sum(accepted) / len(accepted):.3f} "
                      f"accepted per round ({len(accepted)} rounds; 0..3: {' '.join(f'{h:.0%}' for h in hist)}), "
                      f"first draft right {first_hits / positions:.1%}, tokens per round "
                      f"{1 + sum(accepted) / len(accepted):.2f}, reference top-1 {agree / generated:.2%}", flush=True)
        return
    if args.command == "dump":
        tokens = json.load(open(args.tokens))
        states, start, parts, outputs = [None] * len(model.blocks), 0, [], []
        for n in [len(tokens) - args.split] + [1] * args.split:
            part = {}
            outputs.append(model.forward(tokens[start:start + n], states, part, last_only=False).cpu())
            parts.append(part)
            start += n
        trace = {k: torch.cat([p[k] for p in parts]) for k in parts[0]}
        logits = torch.cat(outputs)
        trace["logits_last"] = logits[-1].cpu()
        trace["argmax"] = logits.argmax(-1).cpu()
        trace["tokens"] = torch.tensor(tokens)
        save_file({k: v.contiguous() for k, v in trace.items()}, args.arg[0])
        print(f"wrote {args.arg[0]}: {len(tokens)} tokens")
        return
    from mistral_common.protocol.instruct.messages import UserMessage
    from mistral_common.protocol.instruct.request import ChatCompletionRequest
    from mistral_common.tokens.tokenizers.mistral import MistralTokenizer
    tok = MistralTokenizer.from_file(f"{args.checkpoint}/tekken.json")
    for prompt in args.arg:
        request = ChatCompletionRequest(messages=[UserMessage(content=prompt)], reasoning_effort=args.effort)
        ids = tok.encode_chat_completion(request).tokens
        start = time.time()
        out = model.generate(ids, args.max_new)
        print(f"prompt ({len(ids)} tokens): {prompt!r}")
        text = tok.instruct_tokenizer.tokenizer.decode(out)
        print(f"reply ({len(out)} tokens, {time.time() - start:.0f}s): {text!r}")


if __name__ == "__main__":
    main()

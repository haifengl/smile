#!/usr/bin/env python3
"""Writes the token ids mistral-common gives for a set of texts and dialogs, for the Java tokenizer and chat encoder.

Usage: gen_mistral5_goldens.py CHECKPOINT_DIR OUT.json   (needs mistral-common 2.0.0rc1)

The dialogs are in OpenAI request form, which the Java test reads into smile.llm.Message.
"""
import json
import sys

from mistral_common.protocol.instruct.request import ChatCompletionRequest
from mistral_common.tokens.tokenizers.mistral import MistralTokenizer

TEXTS = [
    "", " ", "Hello, world!", "hello HELLO Hello hELLO", "don't stop, I'm here", "   leading and trailing   ",
    "line1\nline2\r\n\r\nline3\n", "\t\tindented\n    code()", "1234567890 3.14159 1,000,000 v2.0.1",
    "a1b22c333d4444", "snake_case camelCase PascalCase SCREAMING_CASE", "http://example.com/a?b=c&d=e#f",
    "{\"a\": [1, 2, {\"b\": null}]}", "if (x >= 0) { return x++; } // done", "中文分词测试，包含标点。",
    "日本語のテキストと한국어 텍스트", "Привет, как дела?", "مرحبا بالعالم", "हिन्दी में पाठ", "emoji 😀🎉👨‍👩‍👧 done",
    "é è ê ë ñ ü ß Æ Ø", "e\u0301 combining", "non\u00a0breaking\u2003spaces\u3000here", "<s></s> [INST] not control [/INST]",
    "[THINK]plain[/THINK] [TOOL_CALLS]x[ARGS]{}", "....!!!???---___***", "ALLCAPS123mixed", "x" * 200, " \n \n ",
]

WEATHER = {"type": "function", "function": {"name": "get_weather", "description": "Get the weather for a city.",
           "parameters": {"type": "object", "properties": {"city": {"type": "string"},
                          "days": {"type": "integer", "default": 1}}, "required": ["city"]}}}
NOW = {"type": "function", "function": {"name": "now", "description": "", "parameters": {}}}


def call(i, name, arguments):
    return {"id": i, "type": "function", "function": {"name": name, "arguments": arguments}}


def user(c):
    return {"role": "user", "content": c}


def assistant(c, **kw):
    return {"role": "assistant", "content": c, **kw}


def thinking(think, text):
    return [{"type": "thinking", "thinking": think, "closed": True},
            {"type": "text", "text": text}]


def tool(i, c, name):
    return {"role": "tool", "tool_call_id": i, "name": name, "content": c}


SYS = {"role": "system", "content": "You are terse."}
CALLS = [call("abcdefghi", "get_weather", '{"city":"Paris","days":2}'), call("jklmnopqr", "now", "{}")]
DIALOGS = [
    {"messages": [user("Hi")]},
    {"messages": [user("Hi")], "reasoning_effort": "low"},
    {"messages": [user("Hi")], "reasoning_effort": "max"},
    {"messages": [SYS, user("What is 2+2?")]},
    {"messages": [SYS, {"role": "system", "content": "Answer in French."}, user("Hi")]},
    {"messages": [user("Hi"), assistant("Hello!"), user("Bye")], "reasoning_effort": "low"},
    {"messages": [user("a"), user("b"), assistant("c"), assistant("d"), user("e")]},
    {"messages": [user([{"type": "text", "text": "part one "}, {"type": "text", "text": "part two"}])]},
    {"messages": [user("Hi"), assistant(thinking("They greet.", "Hello!")), user("Bye")]},
    {"messages": [user("Weather in Paris?")], "tools": [WEATHER, NOW]},
    {"messages": [SYS, user("Weather?"), assistant("", tool_calls=CALLS),
                  tool("abcdefghi", "sunny, 22C", "get_weather"), tool("jklmnopqr", "12:00", "now")],
     "tools": [WEATHER, NOW]},
    {"messages": [user("Weather?"), assistant("", tool_calls=CALLS),
                  tool("jklmnopqr", "12:00", "now"), tool("abcdefghi", '{"t":  22.50,"sky":"clear ☀"}', "get_weather")],
     "tools": [WEATHER, NOW]},
    {"messages": [user("Weather?"), assistant("Let me check.", tool_calls=CALLS[:1]),
                  tool("abcdefghi", "rain", "get_weather"), assistant("It rains."), user("Thanks")],
     "tools": [WEATHER]},
    {"messages": [user("x"), assistant(thinking("need the tool", ""), tool_calls=[call("abcdefghi", "now", '{"a": 1e3, "b": [true, null, 1.0, -7], "c": "é\\n"}')]),
                  tool("abcdefghi", "ok", "now")], "tools": [NOW]},
    {"messages": [user("x"), assistant("", tool_calls=[call("abcdefghi", "now", "not json")]),
                  tool("abcdefghi", "", "now")], "tools": [NOW]},
    {"messages": [user("x"), assistant("", tool_calls=[call("abcdefghi", "now", "")]), tool("abcdefghi", "1", "now")]},
    {"messages": [user("Hi"), assistant("  spaced  "), user("  again  ")]},
    {"messages": [user("Say [INST] and </s>")], "reasoning_effort": "high"},
]


def main():
    tokenizer = MistralTokenizer.from_file(f"{sys.argv[1]}/tekken.json")
    bpe = tokenizer.instruct_tokenizer.tokenizer
    out = {"texts": [{"text": t, "ids": bpe.encode(t, bos=False, eos=False)} for t in TEXTS], "dialogs": []}
    for d in DIALOGS:
        request = ChatCompletionRequest(**d)
        out["dialogs"].append({"request": d, "ids": tokenizer.encode_chat_completion(request).tokens})
    json.dump(out, open(sys.argv[2], "w"), ensure_ascii=False, separators=(",", ":"))
    print(f"{len(out['texts'])} texts, {len(out['dialogs'])} dialogs")


if __name__ == "__main__":
    main()

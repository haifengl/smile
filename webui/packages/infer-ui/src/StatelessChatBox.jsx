/*
 * Copyright (c) 2010-2026 Haifeng Li. All rights reserved.
 *
 * SMILE Serve is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 *
 * SMILE Serve is distributed in the hope that it will be useful, but
 * WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the GNU
 * Affero General Public License for more details.
 *
 * You should have received a copy of the GNU Affero General Public
 * License along with SMILE Serve. If not, see
 * <https://www.gnu.org/licenses/>.
 */
import React, { useEffect, useRef, useState } from 'react';
import { Send, Square, Trash2 } from 'lucide-react';

/**
 * Lightweight stateless LLM chat tester for the JVM flavor of {@code smile-serve}.
 * Requires zero database, zero authentication, and zero external SDK dependencies —
 * streams directly from {@code POST /v1/chat/completions} via SSE.
 */
export default function StatelessChatBox({ modelId }) {
  const [messages, setMessages] = useState([]);
  const [input, setInput] = useState('');
  const [streaming, setStreaming] = useState(false);
  const [error, setError] = useState(null);
  const abortRef = useRef(null);
  const endRef = useRef(null);

  useEffect(() => {
    endRef.current?.scrollIntoView({ behavior: 'smooth' });
  }, [messages, streaming]);

  useEffect(() => {
    return () => abortRef.current?.abort();
  }, []);

  const handleStop = () => {
    abortRef.current?.abort();
  };

  const handleClear = () => {
    abortRef.current?.abort();
    setMessages([]);
    setError(null);
    setStreaming(false);
  };

  const handleSend = async (e) => {
    e?.preventDefault();
    const prompt = input.trim();
    if (!prompt || streaming) return;

    const userMsg = { role: 'user', content: prompt };
    const nextHistory = [...messages, userMsg];
    setMessages([...nextHistory, { role: 'assistant', content: '' }]);
    setInput('');
    setError(null);
    setStreaming(true);

    const controller = new AbortController();
    abortRef.current = controller;

    try {
      const res = await fetch('/v1/chat/completions', {
        method: 'POST',
        headers: {
          'Content-Type': 'application/json',
          Accept: 'text/event-stream',
        },
        body: JSON.stringify({
          model: modelId,
          stream: true,
          messages: nextHistory,
        }),
        signal: controller.signal,
      });

      if (!res.ok) {
        const msg = await res.text();
        throw new Error(msg || `Request failed (${res.status})`);
      }

      const contentType = res.headers.get('content-type') || '';
      if (!contentType.includes('text/event-stream')) {
        const json = await res.json();
        const content = json?.choices?.[0]?.message?.content ?? '';
        setMessages([...nextHistory, { role: 'assistant', content }]);
        return;
      }

      const reader = res.body.getReader();
      const decoder = new TextDecoder();
      let buffer = '';
      let acc = '';

      while (true) {
        const { value, done } = await reader.read();
        if (done) break;
        buffer += decoder.decode(value, { stream: true });
        const lines = buffer.split(/\r?\n/);
        buffer = lines.pop() ?? '';

        for (const rawLine of lines) {
          const line = rawLine.trim();
          if (!line.startsWith('data:')) continue;
          const payload = line.slice(5).trim();
          if (!payload || payload === '[DONE]') continue;
          try {
            const chunk = JSON.parse(payload);
            const delta = chunk?.choices?.[0]?.delta?.content;
            if (typeof delta === 'string' && delta.length > 0) {
              acc += delta;
              const snapshot = acc;
              setMessages((prev) => {
                const copy = prev.slice();
                copy[copy.length - 1] = { role: 'assistant', content: snapshot };
                return copy;
              });
            }
          } catch {
            /* ignore keep-alive or partial frames */
          }
        }
      }
    } catch (err) {
      if (err.name !== 'AbortError') {
        setError(err.message || String(err));
      }
    } finally {
      setStreaming(false);
    }
  };

  return (
    <div className="flex h-full min-h-0 flex-col rounded-2xl border border-line bg-surface-elevated shadow-sm overflow-hidden">
      <div className="flex items-center justify-between border-b border-line px-4 py-3">
        <div>
          <h2 className="m-0 font-mono text-sm font-bold text-ink">{modelId}</h2>
          <p className="m-0 text-xs text-ink-muted">
            Stateless LLM inference session (browser memory only)
          </p>
        </div>
        <button
          type="button"
          onClick={handleClear}
          disabled={messages.length === 0 && !streaming}
          className="inline-flex items-center gap-1.5 rounded-lg border border-line-strong bg-surface-base px-2.5 py-1.5 text-xs font-medium text-ink hover:border-danger hover:text-danger transition-colors cursor-pointer disabled:opacity-45"
        >
          <Trash2 size={13} />
          Clear
        </button>
      </div>

      <div className="min-h-0 flex-1 overflow-y-auto p-4 space-y-3">
        {messages.length === 0 ? (
          <div className="flex h-full items-center justify-center text-sm text-ink-muted">
            Send a prompt to test stateless completions against {modelId}.
          </div>
        ) : (
          messages.map((msg, idx) => (
            <div
              key={idx}
              className={`flex ${msg.role === 'user' ? 'justify-end' : 'justify-start'}`}
            >
              <div
                className={`max-w-[85%] rounded-2xl px-4 py-2.5 text-sm leading-relaxed whitespace-pre-wrap break-words ${
                  msg.role === 'user'
                    ? 'bg-accent-soft text-ink'
                    : 'border border-line bg-surface-base text-ink'
                }`}
              >
                {msg.content || (streaming && idx === messages.length - 1 ? '…' : '')}
              </div>
            </div>
          ))
        )}
        <div ref={endRef} />
      </div>

      {error ? (
        <div className="mx-4 mb-2 rounded-lg bg-danger-soft px-3 py-2 text-xs text-danger" role="alert">
          {error}
        </div>
      ) : null}

      <form
        onSubmit={handleSend}
        className="flex items-end gap-2 border-t border-line bg-surface-base/70 p-3"
      >
        <textarea
          rows={1}
          value={input}
          onChange={(e) => setInput(e.target.value)}
          onKeyDown={(e) => {
            if (e.key === 'Enter' && !e.shiftKey) {
              e.preventDefault();
              handleSend();
            }
          }}
          disabled={streaming}
          placeholder="Type a prompt..."
          className="max-h-36 min-h-[40px] flex-1 resize-none rounded-xl border border-line-strong bg-surface-elevated px-3.5 py-2 text-sm text-ink placeholder:text-ink-muted focus:border-accent focus:outline-none"
        />
        {streaming ? (
          <button
            type="button"
            onClick={handleStop}
            className="inline-flex h-10 items-center gap-1.5 rounded-xl border border-danger bg-danger-soft px-3.5 text-sm font-semibold text-danger cursor-pointer"
          >
            <Square size={14} />
            Stop
          </button>
        ) : (
          <button
            type="submit"
            disabled={!input.trim()}
            className="smile-btn-primary inline-flex h-10 items-center gap-1.5 rounded-xl px-4 text-sm font-semibold cursor-pointer disabled:opacity-45 disabled:cursor-not-allowed"
          >
            <Send size={14} />
            Send
          </button>
        )}
      </form>
    </div>
  );
}

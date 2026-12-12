/*
 * Copyright (c) 2010-2026 Haifeng Li. All rights reserved.
 *
 * SMILE Serve is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 */
import React, { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import OpenAI from 'openai';
import Chat from './components/Chat';
import InternetIcon from './assets/internet.svg';
import LlamaIcon from './assets/llama.svg';
import { useAuth } from './auth/AuthProvider';
import { fetchConversationItems } from './api';
import {
  buildApiContent,
  buildChatHistory,
  itemsToUiMessages,
  messageText,
  partsFromAssistantText,
} from './mediaUtils';

const bot = {
  id: 'smile',
  name: 'Kirin',
  avatar: LlamaIcon,
};

const server = {
  id: 'server',
  name: 'Server',
  avatar: InternetIcon,
};

const WELCOME_TEXT =
  'Hello! How are you today? As a helpful, respectful and honest assistant, I am happy to serve you.';

const DEFAULT_SYSTEM = 'You are a helpful, respectful and honest assistant.';

const STREAM_FIRST_TOKEN_TIMEOUT_MS = 180_000;
const STREAM_IDLE_TIMEOUT_MS = 90_000;

function buildUserParts(text, attachments) {
  const parts = [];
  if (text?.trim()) {
    parts.push({ type: 'text', text: text.trim() });
  }
  for (const att of attachments ?? []) {
    parts.push({
      type: att.type,
      contentId: att.contentId,
      url: att.url,
      mime: att.mime,
      name: att.name,
      size: att.size,
      ...(att.textContent != null ? { textContent: att.textContent } : {}),
    });
  }
  return parts;
}

function errorMessage(error) {
  const msg = error?.error?.message || error?.message || String(error);
  if (msg.includes('Audio input is not supported')) {
    return 'Audio attachments are not supported by this model yet.';
  }
  if (msg.includes('Multimodal content requires')) {
    return 'Image and video require a vision-capable model (Qwen VL).';
  }
  if (msg.includes('stream timed out') || msg.includes('The operation was aborted')) {
    return 'The server took too long to respond. Please try again.';
  }
  return "Sorry, the service isn't available right now. Please try again later.";
}

async function* withStreamIdleTimeout(stream, controller, timeouts) {
  const iterator = stream[Symbol.asyncIterator]();
  let first = true;
  while (true) {
    const timeoutMs = first ? timeouts.firstMs : timeouts.idleMs;
    let timer;
    const timeoutPromise = new Promise((_, reject) => {
      timer = setTimeout(() => {
        const err = new Error(
          first
            ? `stream timed out waiting for first token (${timeoutMs} ms)`
            : `stream timed out waiting for next token (${timeoutMs} ms)`
        );
        err.name = 'TimeoutError';
        try {
          controller.abort(err);
        } catch {
          controller.abort();
        }
        reject(err);
      }, timeoutMs);
    });
    let result;
    try {
      result = await Promise.race([iterator.next(), timeoutPromise]);
    } finally {
      clearTimeout(timer);
    }
    if (result.done) return;
    first = false;
    yield result.value;
  }
}

export default function ChatApp({
  model,
  tools,
  inferenceBase = '/v1',
  conversationId,
  draftKey = 0,
  onEnsureConversation,
  onActivity,
}) {
  const { user, loggedIn } = useAuth();

  const apiBase =
    typeof inferenceBase === 'string' && inferenceBase.trim()
      ? inferenceBase.trim().replace(/\/+$/, '') || '/v1'
      : '/v1';

  const client = useMemo(
    () =>
      new OpenAI({
        baseURL: `${window.location.origin}${apiBase}`,
        apiKey: 'not-needed',
        dangerouslyAllowBrowser: true,
        fetch: (url, init) => fetch(url, { ...init, credentials: 'include' }),
      }),
    [apiBase]
  );

  const userPersona = useMemo(
    () => ({
      id: 'user',
      name: user?.display_name || 'You',
      avatar: user?.avatar_url || undefined,
    }),
    [user?.display_name, user?.avatar_url]
  );

  const systemPrompt = user?.personal_instructions?.trim() || DEFAULT_SYSTEM;

  const [messages, setMessages] = useState(() => [
    { user: bot, parts: [{ type: 'text', text: WELCOME_TEXT }], createdAt: new Date() },
  ]);
  const [showTypingIndicator, setShowTypingIndicator] = useState(false);
  const [sending, setSending] = useState(false);
  const [loadingHistory, setLoadingHistory] = useState(false);
  const sendingRef = useRef(false);
  const loadedConversationRef = useRef(null);

  useEffect(() => {
    if (!conversationId) {
      loadedConversationRef.current = null;
      setLoadingHistory(false);
      setMessages([
        { user: bot, parts: [{ type: 'text', text: WELCOME_TEXT }], createdAt: new Date() },
      ]);
      return undefined;
    }
    if (loadedConversationRef.current === conversationId) return undefined;
    loadedConversationRef.current = conversationId;

    if (!loggedIn) {
      setMessages([
        { user: bot, parts: [{ type: 'text', text: WELCOME_TEXT }], createdAt: new Date() },
      ]);
      return undefined;
    }

    let cancelled = false;
    setLoadingHistory(true);
    fetchConversationItems(conversationId)
      .then((items) => {
        if (cancelled) return;
        const mapped = itemsToUiMessages(items, userPersona, bot);
        setMessages(
          mapped.length
            ? mapped
            : [{ user: bot, parts: [{ type: 'text', text: WELCOME_TEXT }], createdAt: new Date() }]
        );
      })
      .catch(() => {
        if (cancelled) return;
        setMessages([
          { user: bot, parts: [{ type: 'text', text: WELCOME_TEXT }], createdAt: new Date() },
        ]);
      })
      .finally(() => {
        if (!cancelled) setLoadingHistory(false);
      });

    return () => {
      cancelled = true;
    };
  }, [conversationId, draftKey, loggedIn, userPersona]);

  const ensureActiveConversation = useCallback(async () => {
    if (conversationId) return conversationId;
    if (!onEnsureConversation) return null;
    const id = await onEnsureConversation();
    if (id) {
      loadedConversationRef.current = id;
    }
    return id;
  }, [conversationId, onEnsureConversation]);

  const sendMessage = useCallback(
    async (payload) => {
      const text = typeof payload === 'string' ? payload : payload?.text ?? '';
      const attachments = typeof payload === 'string' ? [] : payload?.attachments ?? [];
      const providedConversationId =
        typeof payload === 'string' ? null : payload?.conversationId ?? null;
      if ((!text.trim() && attachments.length === 0) || sendingRef.current || loadingHistory) {
        return;
      }

      const userParts = buildUserParts(text, attachments);
      const userMessage = {
        user: userPersona,
        parts: userParts,
        createdAt: new Date(),
      };
      const priorHistory = buildChatHistory(messages, userPersona.id, bot.id);
      const requestMessages = [
        { role: 'system', content: systemPrompt },
        ...priorHistory,
        { role: 'user', content: buildApiContent(userMessage) },
      ];

      sendingRef.current = true;
      setSending(true);
      setShowTypingIndicator(true);
      setMessages((prev) => [...prev, userMessage]);

      const controller = new AbortController();
      try {
        const activeConversationId =
          providedConversationId || conversationId || (await ensureActiveConversation());
        const body = {
          model: model || undefined,
          messages: requestMessages,
          stream: true,
          ...(tools?.length ? { tools } : {}),
          ...(activeConversationId ? { conversation: activeConversationId } : {}),
        };

        const stream = await client.chat.completions.create(body, {
          signal: controller.signal,
        });

        let assistantText = '';
        let assistantAdded = false;
        const toolCallMap = new Map();

        for await (const chunk of withStreamIdleTimeout(stream, controller, {
          firstMs: STREAM_FIRST_TOKEN_TIMEOUT_MS,
          idleMs: STREAM_IDLE_TIMEOUT_MS,
        })) {
          const delta = chunk?.choices?.[0]?.delta;
          if (!delta) continue;

          if (delta.reasoning_content) {
            assistantText = assistantText
              ? `${assistantText}${delta.reasoning_content}`
              : `<think>${delta.reasoning_content}`;
          }
          if (delta.content) {
            if (assistantText.startsWith('<think>') && !assistantText.includes('</think>')) {
              assistantText += '</think>';
            }
            assistantText += delta.content;
          }
          if (Array.isArray(delta.tool_calls)) {
            for (const tc of delta.tool_calls) {
              const idx = tc.index ?? 0;
              const existing = toolCallMap.get(idx) || {
                id: tc.id || `call_${idx}`,
                type: 'function',
                function: { name: '', arguments: '' },
              };
              if (tc.id) existing.id = tc.id;
              if (tc.function?.name) existing.function.name += tc.function.name;
              if (tc.function?.arguments) existing.function.arguments += tc.function.arguments;
              toolCallMap.set(idx, existing);
            }
          }

          const toolCalls = toolCallMap.size ? Array.from(toolCallMap.values()) : undefined;
          const snapshotText = assistantText;
          const snapshotMsg = {
            user: bot,
            parts: snapshotText ? [{ type: 'text', text: snapshotText }] : [],
            toolCalls,
            streaming: true,
            createdAt: new Date(),
          };

          if (!assistantAdded) {
            assistantAdded = true;
            setShowTypingIndicator(false);
            setMessages((prev) => [...prev, snapshotMsg]);
          } else {
            setMessages((prev) => {
              const copy = prev.slice();
              copy[copy.length - 1] = snapshotMsg;
              return copy;
            });
          }
        }

        if (assistantText.startsWith('<think>') && !assistantText.includes('</think>')) {
          assistantText += '</think>';
        }
        const finalToolCalls = toolCallMap.size ? Array.from(toolCallMap.values()) : undefined;
        if (assistantAdded) {
          setMessages((prev) => {
            const copy = prev.slice();
            copy[copy.length - 1] = {
              user: bot,
              parts: partsFromAssistantText(assistantText),
              toolCalls: finalToolCalls,
              streaming: false,
              createdAt: new Date(),
            };
            return copy;
          });
        }
        onActivity?.();
      } catch (err) {
        console.error('Chat completion failed:', err);
        setMessages((prev) => [
          ...prev,
          {
            user: server,
            parts: [{ type: 'text', text: errorMessage(err) }],
            createdAt: new Date(),
          },
        ]);
      } finally {
        setShowTypingIndicator(false);
        sendingRef.current = false;
        setSending(false);
      }
    },
    [
      client,
      conversationId,
      ensureActiveConversation,
      model,
      messages,
      tools,
      userPersona,
      systemPrompt,
      loadingHistory,
      onActivity,
    ]
  );

  return (
    <Chat
      userId={userPersona.id}
      messages={messages}
      onSendMessage={sendMessage}
      showTypingIndicator={showTypingIndicator}
      conversationId={conversationId}
      onEnsureConversation={ensureActiveConversation}
      disabled={sending || loadingHistory}
      placeholder={loadingHistory ? 'Loading conversation…' : 'Type prompt here'}
    />
  );
}

/*
 * Copyright (c) 2010-2026 Haifeng Li. All rights reserved.
 *
 * SMILE Serve is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 */
import React, { useCallback, useEffect, useRef, useState } from 'react';
import { X } from 'lucide-react';
import { CollapsiblePanel } from '@smile/ui';
import { AuthProvider, useAuth } from './auth/AuthProvider';
import SsoSignInGate from './auth/SsoSignInGate';
import ChatApp from './ChatApp';
import ChatHeader from './components/ChatHeader';
import ModelPickerSheet from './components/ModelPickerSheet';
import ChatNavSidebar from './nav/ChatNavSidebar';
import { createConversation } from './api';

function ChatWorkbenchInner({ defaultModel = null, tools, inferenceBase = '/v1' }) {
  const {
    loggedIn,
    agentMode,
    loading: authLoading,
    ssoRequired,
    oidcLabel,
    authError,
    loginWithOidc,
  } = useAuth();

  const [llmModels, setLlmModels] = useState([]);
  const [selectedModel, setSelectedModel] = useState(defaultModel || '');
  const [conversationId, setConversationId] = useState(null);
  const [draftKey, setDraftKey] = useState(0);
  const [refreshSignal, setRefreshSignal] = useState(0);
  const [mobileDrawerOpen, setMobileDrawerOpen] = useState(false);

  const conversationIdRef = useRef(null);
  const selectedModelRef = useRef(selectedModel);
  const creatingConversationRef = useRef(null);

  useEffect(() => {
    conversationIdRef.current = conversationId;
  }, [conversationId]);

  useEffect(() => {
    selectedModelRef.current = selectedModel;
  }, [selectedModel]);

  const blockedBySso = Boolean(!authLoading && (authError || (ssoRequired && !loggedIn)));
  const apiBase =
    typeof inferenceBase === 'string' && inferenceBase.trim()
      ? inferenceBase.trim().replace(/\/+$/, '') || '/v1'
      : null;

  useEffect(() => {
    if (authLoading || blockedBySso || !apiBase) return undefined;
    let cancelled = false;
    fetch(`${apiBase}/models`, { credentials: 'include' })
      .then((res) => (res.ok ? res.json() : { data: [] }))
      .catch(() => ({ data: [] }))
      .then((catalog) => {
        if (cancelled) return;
        const data = Array.isArray(catalog?.data) ? catalog.data : [];
        const llms = data.filter(
          (m) => m?.id && String(m.kind || 'LLM').toUpperCase() === 'LLM'
        );
        setLlmModels(llms);
        setSelectedModel((prev) => {
          if (prev && llms.some((m) => m.id === prev)) return prev;
          const params = new URLSearchParams(window.location.search);
          const q = params.get('model');
          if (q && llms.some((m) => m.id === q)) return q;
          return llms[0]?.id || defaultModel || '';
        });
      });
    return () => {
      cancelled = true;
    };
  }, [authLoading, blockedBySso, apiBase, defaultModel]);

  useEffect(() => {
    if (authLoading || blockedBySso) return;
    conversationIdRef.current = null;
    creatingConversationRef.current = null;
    setConversationId(null);
    setDraftKey((k) => k + 1);
  }, [authLoading, blockedBySso, loggedIn]);

  const ensureConversation = useCallback(async () => {
    if (conversationIdRef.current) {
      return conversationIdRef.current;
    }
    if (creatingConversationRef.current) {
      return creatingConversationRef.current;
    }
    const promise = createConversation({
      modelId: selectedModelRef.current || undefined,
      agentMode,
    })
      .then((conv) => {
        conversationIdRef.current = conv.id;
        setConversationId(conv.id);
        return conv.id;
      })
      .finally(() => {
        if (creatingConversationRef.current === promise) {
          creatingConversationRef.current = null;
        }
      });
    creatingConversationRef.current = promise;
    return promise;
  }, [agentMode]);

  const handleSelectConversation = useCallback((conversation) => {
    conversationIdRef.current = conversation.id;
    creatingConversationRef.current = null;
    setConversationId(conversation.id);
    if (conversation.model_id) {
      setSelectedModel(conversation.model_id);
    }
    setMobileDrawerOpen(false);
  }, []);

  const handleNewChat = useCallback(() => {
    setMobileDrawerOpen(false);
    conversationIdRef.current = null;
    creatingConversationRef.current = null;
    setConversationId(null);
    setDraftKey((k) => k + 1);
  }, []);

  const handleActivity = useCallback(() => {
    setRefreshSignal((n) => n + 1);
  }, []);

  if (blockedBySso) {
    return (
      <SsoSignInGate
        label={oidcLabel || 'SSO'}
        error={authError}
        onSignIn={() => loginWithOidc({ returnTo: '/chat/' })}
      />
    );
  }

  return (
    <div className="flex min-h-0 flex-1 overflow-hidden">
      <div className="flex min-h-0 min-w-0 flex-1 flex-col overflow-hidden">
        <ChatHeader onOpenHistoryDrawer={() => setMobileDrawerOpen(true)} />
        <ChatApp
          model={selectedModel || undefined}
          tools={tools}
          inferenceBase={apiBase || '/v1'}
          conversationId={conversationId}
          draftKey={draftKey}
          onEnsureConversation={ensureConversation}
          onActivity={handleActivity}
          modelPicker={
            <ModelPickerSheet
              models={llmModels}
              selectedModel={selectedModel}
              onSelect={setSelectedModel}
              agentMode={agentMode}
            />
          }
        />
      </div>

      <CollapsiblePanel
        side="right"
        storageKey="smile.chat.nav.expanded"
        defaultExpanded={true}
        width={280}
        ariaLabel="Conversations"
      >
        <ChatNavSidebar
          activeConversationId={conversationId}
          refreshSignal={refreshSignal}
          onSelectConversation={handleSelectConversation}
          onNewChat={handleNewChat}
        />
      </CollapsiblePanel>

      {mobileDrawerOpen ? (
        <div
          className="fixed inset-0 z-50 md:hidden"
          role="dialog"
          aria-modal="true"
          aria-label="Conversations"
        >
          <div
            className="absolute inset-0 bg-black/45 backdrop-blur-xs"
            onClick={() => setMobileDrawerOpen(false)}
          />
          <div className="absolute left-0 top-0 bottom-0 flex w-72 max-w-[85vw] flex-col border-r border-line bg-surface-elevated shadow-2xl">
            <div className="flex items-center justify-between border-b border-line px-4 py-3">
              <span className="text-sm font-bold text-ink">Conversations</span>
              <button
                type="button"
                className="smile-icon-btn h-7 w-7"
                onClick={() => setMobileDrawerOpen(false)}
                aria-label="Close conversations"
              >
                <X size={15} />
              </button>
            </div>
            <div className="flex min-h-0 flex-1 flex-col">
              <ChatNavSidebar
                activeConversationId={conversationId}
                refreshSignal={refreshSignal}
                onSelectConversation={handleSelectConversation}
                onNewChat={handleNewChat}
              />
            </div>
          </div>
        </div>
      ) : null}
    </div>
  );
}

export default function ChatWorkbench(props) {
  return (
    <AuthProvider>
      <ChatWorkbenchInner {...props} />
    </AuthProvider>
  );
}

/*
 * Copyright (c) 2010-2026 Haifeng Li. All rights reserved.
 *
 * SMILE Serve is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 */
import React, { useEffect, useState } from 'react';
import { LogOut, Plus, Search, Settings, Sparkles } from 'lucide-react';
import { useAuth } from '../auth/AuthProvider';
import { useConversations } from '../hooks/useConversations';
import { deleteConversation, patchConversation } from '../api';
import ConversationRow from './ConversationRow';
import SettingsPanel from './SettingsPanel';
import GoogleIcon from './GoogleIcon';
import MicrosoftIcon from './MicrosoftIcon';
import SsoIcon from './SsoIcon';

export default function ChatNavSidebar({
  activeConversationId,
  refreshSignal,
  onSelectConversation,
  onNewChat,
}) {
  const {
    user,
    loggedIn,
    agentMode,
    googleEnabled,
    microsoftEnabled,
    oidcEnabled,
    oidcLabel,
    loading,
    refresh: refreshAuth,
    loginWithOidc,
    loginWithGoogle,
    loginWithMicrosoft,
    logout,
  } = useAuth();
  const { pinned, recent, loading: listLoading, search, setSearch, refresh } =
    useConversations(loggedIn);
  const [settingsOpen, setSettingsOpen] = useState(false);

  useEffect(() => {
    if (loggedIn && refreshSignal > 0) {
      refresh();
    }
  }, [loggedIn, refreshSignal, refresh]);

  async function handlePin(conversation) {
    try {
      await patchConversation(conversation.id, { pinned: !conversation.pinned });
      refresh();
    } catch (e) {
      console.error('Failed to pin conversation', e);
    }
  }

  async function handleRename(conversation) {
    const next = window.prompt('Rename conversation', conversation.title || '');
    if (next === null) return;
    const trimmed = next.trim();
    if (!trimmed) return;
    try {
      await patchConversation(conversation.id, { title: trimmed });
      refresh();
    } catch (e) {
      console.error('Failed to rename conversation', e);
    }
  }

  async function handleDelete(conversation) {
    if (!window.confirm(`Delete "${conversation.title || 'this chat'}"?`)) return;
    try {
      await deleteConversation(conversation.id);
      if (conversation.id === activeConversationId) {
        onNewChat();
      }
      refresh();
    } catch (e) {
      console.error('Failed to delete conversation', e);
    }
  }

  if (settingsOpen) {
    return (
      <SettingsPanel
        user={user}
        onClose={() => setSettingsOpen(false)}
        onSaved={() => refreshAuth()}
      />
    );
  }

  return (
    <div className="flex h-full min-h-0 flex-1 flex-col p-3 pt-11">
      <button
        type="button"
        onClick={onNewChat}
        className="smile-btn-primary mb-3 flex w-full items-center justify-center gap-2 rounded-xl px-3 py-2 text-sm font-semibold transition-colors cursor-pointer"
      >
        <Plus size={16} />
        <span>New chat</span>
      </button>

      {loggedIn ? (
        <>
          <div className="relative mb-3">
            <Search
              size={14}
              className="pointer-events-none absolute left-2.5 top-1/2 -translate-y-1/2 text-ink-muted"
            />
            <input
              type="search"
              value={search}
              onChange={(e) => setSearch(e.target.value)}
              placeholder="Search chats..."
              aria-label="Search chats"
              className="w-full rounded-lg border border-line bg-surface-base py-1.5 pl-8 pr-2.5 text-xs text-ink placeholder:text-ink-muted focus:border-accent focus:outline-none"
            />
          </div>

          <div className="min-h-0 flex-1 space-y-4 overflow-y-auto pr-0.5">
            {pinned.length > 0 ? (
              <section className="space-y-1">
                <h3 className="m-0 px-2 text-[11px] font-bold uppercase tracking-[0.08em] text-ink-muted">
                  Pinned
                </h3>
                {pinned.map((c) => (
                  <ConversationRow
                    key={c.id}
                    conversation={c}
                    active={c.id === activeConversationId}
                    onSelect={onSelectConversation}
                    onPin={handlePin}
                    onRename={handleRename}
                    onDelete={handleDelete}
                  />
                ))}
              </section>
            ) : null}

            <section className="space-y-1">
              <h3 className="m-0 px-2 text-[11px] font-bold uppercase tracking-[0.08em] text-ink-muted">
                Recent
              </h3>
              {listLoading && recent.length === 0 ? (
                <p className="px-2 py-2 text-xs text-ink-muted">Loading…</p>
              ) : null}
              {!listLoading && recent.length === 0 && pinned.length === 0 ? (
                <p className="px-2 py-2 text-xs text-ink-muted">No conversations yet.</p>
              ) : null}
              {recent.map((c) => (
                <ConversationRow
                  key={c.id}
                  conversation={c}
                  active={c.id === activeConversationId}
                  onSelect={onSelectConversation}
                  onPin={handlePin}
                  onRename={handleRename}
                  onDelete={handleDelete}
                />
              ))}
            </section>
          </div>
        </>
      ) : (
        <div className="flex flex-1 flex-col items-center justify-center px-3 text-center">
          <p className="text-xs leading-relaxed text-ink-muted">
            Sign in to save conversation history across sessions and enable Kirin agent tools.
          </p>
        </div>
      )}

      <div className="mt-3 border-t border-line pt-3">
        {loading ? (
          <p className="m-0 text-xs text-ink-muted">Checking session…</p>
        ) : loggedIn ? (
          <div className="space-y-2.5">
            <div className="flex items-center gap-2.5">
              {user?.avatar_url ? (
                <img
                  src={user.avatar_url}
                  alt=""
                  referrerPolicy="no-referrer"
                  className="h-8 w-8 rounded-full border border-line object-cover"
                />
              ) : (
                <div className="flex h-8 w-8 items-center justify-center rounded-full bg-accent-soft text-xs font-bold text-accent">
                  {(user?.display_name || user?.email || '?')[0].toUpperCase()}
                </div>
              )}
              <div className="min-w-0 flex-1">
                <div className="flex items-center gap-1.5">
                  <span className="truncate text-xs font-semibold text-ink">
                    {user?.display_name || user?.email || 'Signed in'}
                  </span>
                  {agentMode ? (
                    <span
                      title="Server-side Kirin agent tools active"
                      className="inline-flex shrink-0 items-center gap-0.5 rounded-full bg-accent-soft px-1.5 py-0.5 text-[10px] font-bold text-accent"
                    >
                      <Sparkles size={10} />
                      Kirin
                    </span>
                  ) : null}
                </div>
                {user?.email ? (
                  <p className="m-0 truncate text-[11px] text-ink-muted">{user.email}</p>
                ) : null}
              </div>
            </div>
            <div className="flex items-center gap-1.5">
              <button
                type="button"
                onClick={() => setSettingsOpen(true)}
                className="flex flex-1 items-center justify-center gap-1.5 rounded-lg border border-line bg-surface-base px-2.5 py-1.5 text-xs font-medium text-ink hover:border-accent hover:text-accent transition-colors cursor-pointer"
              >
                <Settings size={13} />
                <span>Settings</span>
              </button>
              <button
                type="button"
                onClick={logout}
                className="flex flex-1 items-center justify-center gap-1.5 rounded-lg border border-line bg-surface-base px-2.5 py-1.5 text-xs font-medium text-ink hover:border-danger hover:text-danger transition-colors cursor-pointer"
              >
                <LogOut size={13} />
                <span>Sign out</span>
              </button>
            </div>
          </div>
        ) : (
          <div className="flex flex-col gap-2">
            {oidcEnabled ? (
              <button
                type="button"
                onClick={() => loginWithOidc()}
                className="flex w-full items-center justify-center gap-2 rounded-lg border border-line-strong bg-surface-base px-3 py-2 text-xs font-semibold text-ink hover:border-accent hover:text-accent transition-colors cursor-pointer"
              >
                <SsoIcon className="h-4 w-4" />
                <span>Sign in with {oidcLabel}</span>
              </button>
            ) : null}
            {googleEnabled ? (
              <button
                type="button"
                onClick={() => loginWithGoogle()}
                className="flex w-full items-center justify-center gap-2 rounded-lg border border-line-strong bg-surface-base px-3 py-2 text-xs font-semibold text-ink hover:border-accent transition-colors cursor-pointer"
              >
                <GoogleIcon className="h-4 w-4" />
                <span>Continue with Google</span>
              </button>
            ) : null}
            {microsoftEnabled ? (
              <button
                type="button"
                onClick={() => loginWithMicrosoft()}
                className="flex w-full items-center justify-center gap-2 rounded-lg border border-line-strong bg-surface-base px-3 py-2 text-xs font-semibold text-ink hover:border-accent transition-colors cursor-pointer"
              >
                <MicrosoftIcon className="h-4 w-4" />
                <span>Continue with Microsoft</span>
              </button>
            ) : null}
          </div>
        )}
      </div>
    </div>
  );
}

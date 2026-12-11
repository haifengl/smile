/*
 * Copyright (c) 2010-2026 Haifeng Li. All rights reserved.
 *
 * SMILE Serve is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 */
import React, { useEffect, useState } from 'react';
import { X } from 'lucide-react';
import { updateUserProfile } from '../api';

export default function SettingsPanel({ user, onClose, onSaved }) {
  const [displayName, setDisplayName] = useState(user?.display_name ?? '');
  const [avatarUrl, setAvatarUrl] = useState(user?.avatar_url ?? '');
  const [instructions, setInstructions] = useState(user?.personal_instructions ?? '');
  const [saving, setSaving] = useState(false);
  const [error, setError] = useState(null);

  useEffect(() => {
    setDisplayName(user?.display_name ?? '');
    setAvatarUrl(user?.avatar_url ?? '');
    setInstructions(user?.personal_instructions ?? '');
  }, [user]);

  async function handleSave(e) {
    e.preventDefault();
    setSaving(true);
    setError(null);
    try {
      await updateUserProfile({
        display_name: displayName,
        avatar_url: avatarUrl,
        personal_instructions: instructions,
      });
      onSaved?.();
      onClose?.();
    } catch (err) {
      setError(err.message || 'Save failed');
    } finally {
      setSaving(false);
    }
  }

  return (
    <div className="flex h-full flex-col p-4 pt-11">
      <div className="mb-4 flex items-center justify-between border-b border-line pb-3">
        <h2 className="m-0 text-sm font-bold text-ink">Settings</h2>
        <button
          type="button"
          onClick={onClose}
          aria-label="Close settings"
          className="smile-icon-btn h-7 w-7"
        >
          <X size={15} />
        </button>
      </div>

      <form className="flex flex-1 flex-col gap-4 overflow-y-auto" onSubmit={handleSave}>
        <label className="flex flex-col gap-1 text-xs font-semibold text-ink">
          <span>Display name</span>
          <input
            type="text"
            value={displayName}
            onChange={(e) => setDisplayName(e.target.value)}
            maxLength={128}
            className="rounded-lg border border-line-strong bg-surface-base px-3 py-2 text-sm font-normal text-ink focus:border-accent focus:outline-none"
          />
        </label>

        <label className="flex flex-col gap-1 text-xs font-semibold text-ink">
          <span>Avatar URL</span>
          <input
            type="url"
            value={avatarUrl}
            onChange={(e) => setAvatarUrl(e.target.value)}
            placeholder="https://..."
            className="rounded-lg border border-line-strong bg-surface-base px-3 py-2 text-sm font-normal text-ink focus:border-accent focus:outline-none"
          />
        </label>

        <label className="flex flex-col gap-1 text-xs font-semibold text-ink">
          <span>Personal instructions</span>
          <span className="text-[11px] font-normal text-ink-muted">
            Used as the system prompt for your chats.
          </span>
          <textarea
            value={instructions}
            onChange={(e) => setInstructions(e.target.value)}
            rows={5}
            placeholder="You are a helpful assistant..."
            className="resize-y rounded-lg border border-line-strong bg-surface-base px-3 py-2 text-sm font-normal text-ink focus:border-accent focus:outline-none"
          />
        </label>

        {error ? (
          <p className="m-0 rounded-lg bg-danger-soft px-3 py-2 text-xs text-danger" role="alert">
            {error}
          </p>
        ) : null}

        <button
          type="submit"
          disabled={saving}
          className="smile-btn-primary mt-auto rounded-lg px-4 py-2 text-sm font-semibold cursor-pointer disabled:opacity-50"
        >
          {saving ? 'Saving…' : 'Save'}
        </button>
      </form>
    </div>
  );
}

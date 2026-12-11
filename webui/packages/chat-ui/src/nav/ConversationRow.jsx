/*
 * Copyright (c) 2010-2026 Haifeng Li. All rights reserved.
 *
 * SMILE Serve is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 */
import React from 'react';
import { Pencil, Star, Trash2 } from 'lucide-react';

export default function ConversationRow({
  conversation,
  active,
  onSelect,
  onPin,
  onRename,
  onDelete,
}) {
  const title = conversation.title || 'Chat';

  return (
    <div
      className={`group flex items-center gap-1 rounded-lg px-2 py-1.5 transition-colors ${
        active
          ? 'bg-accent-soft text-accent'
          : 'text-ink hover:bg-surface-muted'
      }`}
    >
      <button
        type="button"
        onClick={() => onSelect(conversation)}
        title={title}
        className="min-w-0 flex-1 truncate text-left text-xs font-medium cursor-pointer bg-transparent border-0 p-0 text-inherit"
      >
        {title}
      </button>
      <div className="flex shrink-0 items-center gap-0.5 opacity-80 group-hover:opacity-100">
        <button
          type="button"
          title={conversation.pinned ? 'Unpin' : 'Pin'}
          aria-label={conversation.pinned ? 'Unpin conversation' : 'Pin conversation'}
          onClick={() => onPin(conversation)}
          className="flex h-6 w-6 items-center justify-center rounded text-ink-muted hover:bg-surface-base hover:text-accent cursor-pointer"
        >
          <Star size={13} fill={conversation.pinned ? 'currentColor' : 'none'} />
        </button>
        <button
          type="button"
          title="Rename"
          aria-label="Rename conversation"
          onClick={() => onRename(conversation)}
          className="flex h-6 w-6 items-center justify-center rounded text-ink-muted hover:bg-surface-base hover:text-ink cursor-pointer"
        >
          <Pencil size={12} />
        </button>
        <button
          type="button"
          title="Delete"
          aria-label="Delete conversation"
          onClick={() => onDelete(conversation)}
          className="flex h-6 w-6 items-center justify-center rounded text-ink-muted hover:bg-danger-soft hover:text-danger cursor-pointer"
        >
          <Trash2 size={12} />
        </button>
      </div>
    </div>
  );
}

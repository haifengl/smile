/*
 * Copyright (c) 2010-2026 Haifeng Li. All rights reserved.
 *
 * SMILE Serve is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 */
import React from 'react';
import { History } from 'lucide-react';

/**
 * Mobile-only sub-header that holds the conversation-history button. The model
 * picker lives in the prompt box (see {@code ModelPickerSheet} / {@code MessageInput}).
 */
export default function ChatHeader({ onOpenHistoryDrawer }) {
  if (!onOpenHistoryDrawer) return null;
  return (
    <div className="flex h-12 shrink-0 items-center gap-2 border-b border-line bg-surface-elevated/80 px-3 md:hidden">
      <button
        type="button"
        onClick={onOpenHistoryDrawer}
        aria-label="Open conversations"
        className="smile-icon-btn h-8 w-8"
      >
        <History size={16} />
      </button>
    </div>
  );
}

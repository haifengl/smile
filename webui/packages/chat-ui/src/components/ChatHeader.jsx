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
import ModelPickerSheet from './ModelPickerSheet';

export default function ChatHeader({
  models = [],
  selectedModel,
  onSelectModel,
  agentMode = false,
  onOpenHistoryDrawer,
}) {
  return (
    <div className="flex h-12 shrink-0 items-center justify-between gap-2 border-b border-line bg-surface-elevated/80 px-3 sm:px-5">
      <div className="flex min-w-0 items-center gap-2">
        {onOpenHistoryDrawer ? (
          <button
            type="button"
            onClick={onOpenHistoryDrawer}
            aria-label="Open conversations"
            className="smile-icon-btn h-8 w-8 md:hidden"
          >
            <History size={16} />
          </button>
        ) : null}
        <ModelPickerSheet
          models={models}
          selectedModel={selectedModel}
          onSelect={onSelectModel}
          agentMode={agentMode}
        />
      </div>
    </div>
  );
}

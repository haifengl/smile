/*
 * Copyright (c) 2010-2026 Haifeng Li. All rights reserved.
 *
 * SMILE Serve is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 */
import React, { useState } from 'react';
import { Check, ChevronDown, Sparkles, X } from 'lucide-react';

/**
 * Responsive LLM selector: compact pill selector on desktop,
 * bottom-sheet picker on narrow/mobile screens.
 */
export default function ModelPickerSheet({
  models = [],
  selectedModel,
  onSelect,
  agentMode = false,
}) {
  const [open, setOpen] = useState(false);

  if (models.length <= 1) {
    return (
      <div className="flex min-w-0 items-center gap-2">
        <span className="truncate font-mono text-xs font-semibold text-ink">
          {selectedModel || models[0]?.id || 'No LLM loaded'}
        </span>
        {agentMode ? (
          <span className="inline-flex shrink-0 items-center gap-1 rounded-full bg-accent-soft px-2 py-0.5 text-[10px] font-bold text-accent">
            <Sparkles size={10} />
            Kirin
          </span>
        ) : null}
      </div>
    );
  }

  return (
    <div className="relative flex items-center gap-2">
      <button
        type="button"
        onClick={() => setOpen((v) => !v)}
        aria-haspopup="listbox"
        aria-expanded={open}
        className="inline-flex max-w-[260px] items-center gap-1.5 rounded-lg border border-line-strong bg-surface-base px-2.5 py-1.5 font-mono text-xs font-semibold text-ink hover:border-accent transition-colors cursor-pointer"
      >
        <span className="truncate">{selectedModel || models[0]?.id}</span>
        <ChevronDown size={14} className="shrink-0 text-ink-muted" />
      </button>

      {agentMode ? (
        <span className="inline-flex shrink-0 items-center gap-1 rounded-full bg-accent-soft px-2 py-0.5 text-[10px] font-bold text-accent">
          <Sparkles size={10} />
          Kirin
        </span>
      ) : null}

      {open ? (
        <>
          <div
            className="fixed inset-0 z-40 bg-black/35 md:bg-transparent"
            onClick={() => setOpen(false)}
          />
          <div
            role="listbox"
            aria-label="Select model"
            className="fixed inset-x-0 bottom-0 z-50 max-h-[65vh] overflow-y-auto rounded-t-2xl border-t border-line bg-surface-elevated p-4 pb-[max(1rem,env(safe-area-inset-bottom))] shadow-2xl md:absolute md:inset-x-auto md:bottom-auto md:left-0 md:top-10 md:w-72 md:rounded-xl md:border md:p-1.5"
          >
            <div className="mb-3 flex items-center justify-between md:hidden">
              <span className="text-sm font-bold text-ink">Select Model</span>
              <button
                type="button"
                className="smile-icon-btn h-7 w-7"
                onClick={() => setOpen(false)}
                aria-label="Close model picker"
              >
                <X size={15} />
              </button>
            </div>
            <div className="flex flex-col gap-0.5">
              {models.map((m) => {
                const isSelected = m.id === selectedModel;
                return (
                  <button
                    key={m.id}
                    type="button"
                    role="option"
                    aria-selected={isSelected}
                    onClick={() => {
                      onSelect(m.id);
                      setOpen(false);
                    }}
                    className={`flex items-center justify-between gap-2 rounded-lg px-3 py-2 text-left font-mono text-xs transition-colors cursor-pointer ${
                      isSelected
                        ? 'bg-accent-soft font-semibold text-accent'
                        : 'text-ink hover:bg-surface-muted'
                    }`}
                  >
                    <span className="truncate">{m.id}</span>
                    {isSelected ? <Check size={14} className="shrink-0" /> : null}
                  </button>
                );
              })}
            </div>
          </div>
        </>
      ) : null}
    </div>
  );
}

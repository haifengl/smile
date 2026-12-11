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
import React, { useMemo, useState } from 'react';
import { Box, Cpu, MessageSquare, RefreshCw, Search } from 'lucide-react';

const GROUPS = [
  { key: 'chat', label: 'Chat', Icon: MessageSquare },
  { key: 'smile', label: 'SMILE', Icon: Box },
  { key: 'onnx', label: 'ONNX', Icon: Cpu },
];

export default function ModelSidebar({
  models = [],
  selectedModel,
  onSelect,
  onRefresh,
  refreshing = false,
}) {
  const [query, setQuery] = useState('');

  const filtered = useMemo(() => {
    const q = query.trim().toLowerCase();
    if (!q) return models;
    return models.filter(
      (m) =>
        m.id.toLowerCase().includes(q) ||
        (m.kind && m.kind.toLowerCase().includes(q)) ||
        (m.family && m.family.toLowerCase().includes(q))
    );
  }, [models, query]);

  return (
    <div className="flex min-h-0 flex-1 flex-col p-3 pt-11">
      <div className="mb-3 flex items-center justify-between px-1">
        <span className="text-[11px] font-bold uppercase tracking-[0.08em] text-ink-muted">
          Models ({models.length})
        </span>
        {onRefresh ? (
          <button
            type="button"
            onClick={onRefresh}
            disabled={refreshing}
            title="Refresh models"
            aria-label="Refresh models"
            className="smile-icon-btn h-6 w-6 text-ink-muted hover:text-ink disabled:opacity-50"
          >
            <RefreshCw size={13} className={refreshing ? 'animate-spin' : ''} />
          </button>
        ) : null}
      </div>

      {models.length > 5 ? (
        <div className="relative mb-3">
          <Search
            size={14}
            className="pointer-events-none absolute left-2.5 top-1/2 -translate-y-1/2 text-ink-muted"
          />
          <input
            type="search"
            value={query}
            onChange={(e) => setQuery(e.target.value)}
            placeholder="Filter models..."
            className="w-full rounded-lg border border-line bg-surface-base py-1.5 pl-8 pr-2.5 text-xs text-ink placeholder:text-ink-muted focus:border-accent focus:outline-none"
          />
        </div>
      ) : null}

      <div className="min-h-0 flex-1 overflow-y-auto space-y-4">
        {filtered.length === 0 ? (
          <p className="px-2 py-4 text-xs text-ink-muted">
            {models.length === 0 ? 'No models loaded.' : 'No matching models.'}
          </p>
        ) : (
          GROUPS.map(({ key, label, Icon }) => {
            const items = filtered.filter((m) => m.type === key);
            if (!items.length) return null;
            return (
              <div key={key} className="space-y-1">
                <div className="flex items-center gap-1.5 px-2 text-[11px] font-bold uppercase tracking-[0.08em] text-ink-muted">
                  <Icon size={12} />
                  <span>{label}</span>
                </div>
                <ul className="m-0 list-none space-y-0.5 p-0">
                  {items.map((model) => {
                    const active = selectedModel?.id === model.id;
                    return (
                      <li key={model.id}>
                        <button
                          type="button"
                          onClick={() => onSelect(model)}
                          title={model.family ? `${model.id} (${model.family})` : model.id}
                          className={`flex w-full items-center justify-between gap-2 rounded-lg px-2.5 py-2 text-left text-sm transition-colors cursor-pointer ${
                            active
                              ? 'bg-accent-soft font-semibold text-accent'
                              : 'text-ink hover:bg-surface-muted'
                          }`}
                        >
                          <span className="min-w-0 flex-1">
                            <span className="block truncate font-mono text-xs">{model.id}</span>
                            {model.family ? (
                              <span className="block truncate text-[10px] font-normal text-ink-muted">
                                {model.family}
                              </span>
                            ) : null}
                          </span>
                          {model.version ? (
                            <span className="shrink-0 rounded bg-surface-base px-1.5 py-0.5 font-mono text-[10px] text-ink-muted">
                              v{model.version}
                            </span>
                          ) : null}
                        </button>
                      </li>
                    );
                  })}
                </ul>
              </div>
            );
          })
        )}
      </div>
    </div>
  );
}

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
import React, { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import { Copy, Download, Trash2 } from 'lucide-react';
import {
  collectColumns,
  formatCell,
  formatElapsed,
  isExpandableCell,
  rowsToCsv,
} from './predictionRows';
import { extractShapMetadata } from './shap/shapUtils';
import ShapModal from './shap/ShapModal';

const ROW_HEIGHT = 34;
const OVERSCAN = 12;

export default function PredictionResults({
  rows,
  streaming = false,
  startedAt = null,
  finishedAt = null,
  featureNames = [],
  shapMethod = 'SHAP',
  onClear,
}) {
  const scrollRef = useRef(null);
  const [scrollTop, setScrollTop] = useState(0);
  const [viewportHeight, setViewportHeight] = useState(400);
  const [expandedId, setExpandedId] = useState(null);
  const [selectedShapId, setSelectedShapId] = useState(null);
  const [shapClosed, setShapClosed] = useState(false);
  const [copied, setCopied] = useState(false);
  const [now, setNow] = useState(() => Date.now());

  const columns = useMemo(() => {
    const cols = collectColumns(rows);
    return cols.length > 0 ? cols : ['result'];
  }, [rows]);

  const firstShapRow = useMemo(() => {
    for (let i = 0; i < rows.length; i++) {
      const r = rows[i];
      if (!r?.error && extractShapMetadata(r.rawPrediction || r).supported) {
        return { row: r, index: i };
      }
    }
    return null;
  }, [rows]);

  useEffect(() => {
    if (rows.length === 0) {
      setSelectedShapId(null);
      setShapClosed(false);
    }
  }, [rows.length]);

  useEffect(() => {
    if (!shapClosed && firstShapRow) {
      const currentExists =
        selectedShapId != null &&
        rows.some(
          (r) =>
            r.id === selectedShapId &&
            !r.error &&
            extractShapMetadata(r.rawPrediction || r).supported
        );
      if (!currentExists) {
        setSelectedShapId(firstShapRow.row.id);
      }
    }
  }, [firstShapRow, rows, selectedShapId, shapClosed]);

  useEffect(() => {
    if (!streaming || startedAt == null) return undefined;
    const id = window.setInterval(() => setNow(Date.now()), 200);
    return () => window.clearInterval(id);
  }, [streaming, startedAt]);

  useEffect(() => {
    const el = scrollRef.current;
    if (!el) return undefined;
    const update = () => setViewportHeight(el.clientHeight);
    update();
    const observer = new ResizeObserver(update);
    observer.observe(el);
    return () => observer.disconnect();
  }, []);

  useEffect(() => {
    if (!streaming) return;
    const el = scrollRef.current;
    if (!el) return;
    const distance = el.scrollHeight - el.scrollTop - el.clientHeight;
    if (distance < ROW_HEIGHT * 4) {
      el.scrollTop = el.scrollHeight;
    }
  }, [rows.length, streaming]);

  const elapsedMs = useMemo(() => {
    if (startedAt == null) return null;
    const end = streaming ? now : finishedAt ?? now;
    return Math.max(0, end - startedAt);
  }, [startedAt, finishedAt, streaming, now]);

  const statusText = useMemo(() => {
    if (rows.length === 0 && !streaming) {
      return 'Submit the form or run a file';
    }
    const count = `${rows.length.toLocaleString()} row${rows.length === 1 ? '' : 's'}`;
    const parts = [count];
    if (elapsedMs != null && (streaming || finishedAt != null || rows.length > 0)) {
      parts.push(formatElapsed(elapsedMs));
    }
    if (streaming) parts.push('receiving…');
    return parts.join(' · ');
  }, [rows.length, streaming, elapsedMs, finishedAt]);

  const totalHeight = rows.length * ROW_HEIGHT;
  const startIndex = Math.max(0, Math.floor(scrollTop / ROW_HEIGHT) - OVERSCAN);
  const endIndex = Math.min(
    rows.length,
    Math.ceil((scrollTop + viewportHeight) / ROW_HEIGHT) + OVERSCAN
  );
  const visible = rows.slice(startIndex, endIndex);

  const onScroll = useCallback((event) => {
    setScrollTop(event.currentTarget.scrollTop);
  }, []);

  const exportCsv = useCallback(() => rowsToCsv(columns, rows), [columns, rows]);

  const handleCopy = async () => {
    const csv = exportCsv();
    try {
      await navigator.clipboard.writeText(csv);
      setCopied(true);
      window.setTimeout(() => setCopied(false), 1500);
    } catch {
      const area = document.createElement('textarea');
      area.value = csv;
      document.body.appendChild(area);
      area.select();
      document.execCommand('copy');
      document.body.removeChild(area);
      setCopied(true);
      window.setTimeout(() => setCopied(false), 1500);
    }
  };

  const handleDownload = () => {
    const csv = exportCsv();
    const blob = new Blob([csv], { type: 'text/csv;charset=utf-8' });
    const url = URL.createObjectURL(blob);
    const anchor = document.createElement('a');
    anchor.href = url;
    anchor.download = `predictions-${Date.now()}.csv`;
    anchor.click();
    URL.revokeObjectURL(url);
  };

  const expandedRow = expandedId != null ? rows.find((r) => r.id === expandedId) : null;
  const activeShapIndex =
    selectedShapId != null && !shapClosed
      ? rows.findIndex((r) => r.id === selectedShapId)
      : -1;
  const activeShapRow = activeShapIndex >= 0 ? rows[activeShapIndex] : null;

  return (
    <aside
      aria-live="polite"
      className="flex min-h-[320px] flex-1 flex-col overflow-hidden rounded-2xl border border-line bg-surface-elevated shadow-sm"
    >
      <header className="flex flex-wrap items-center justify-between gap-2 border-b border-line px-4 py-3">
        <div>
          <h3 className="m-0 text-sm font-bold text-ink">Predictions</h3>
          <p className="m-0 text-xs text-ink-muted">{statusText}</p>
        </div>
        <div className="flex items-center gap-1.5">
          <button
            type="button"
            onClick={handleCopy}
            disabled={rows.length === 0}
            className="inline-flex items-center gap-1 rounded-lg border border-line-strong bg-surface-base px-2.5 py-1.5 text-xs font-medium text-ink hover:border-accent hover:text-accent transition-colors cursor-pointer disabled:opacity-45 disabled:cursor-not-allowed"
          >
            <Copy size={13} />
            {copied ? 'Copied' : 'Copy CSV'}
          </button>
          <button
            type="button"
            onClick={handleDownload}
            disabled={rows.length === 0}
            className="inline-flex items-center gap-1 rounded-lg border border-line-strong bg-surface-base px-2.5 py-1.5 text-xs font-medium text-ink hover:border-accent hover:text-accent transition-colors cursor-pointer disabled:opacity-45 disabled:cursor-not-allowed"
          >
            <Download size={13} />
            Download
          </button>
          <button
            type="button"
            onClick={onClear}
            disabled={rows.length === 0 || streaming}
            className="inline-flex items-center gap-1 rounded-lg border border-line-strong bg-surface-base px-2.5 py-1.5 text-xs font-medium text-ink hover:border-danger hover:text-danger transition-colors cursor-pointer disabled:opacity-45 disabled:cursor-not-allowed"
          >
            <Trash2 size={13} />
            Clear
          </button>
        </div>
      </header>

      {rows.length === 0 && !streaming ? (
        <div className="flex flex-1 items-center justify-center p-8 text-sm text-ink-muted">
          Results appear here after each prediction.
        </div>
      ) : (
        <div className="flex min-h-0 flex-1 flex-col">
          <div className="overflow-x-auto border-b border-line bg-surface-muted/50">
            <table className="w-full table-fixed border-collapse text-left text-xs">
              <colgroup>
                <col className="w-12" />
                {columns.map((col) => (
                  <col key={col} />
                ))}
              </colgroup>
              <thead>
                <tr>
                  <th scope="col" className="px-3 py-2 font-semibold text-ink-muted">#</th>
                  {columns.map((col) => (
                    <th key={col} scope="col" className="truncate px-3 py-2 font-semibold text-ink">
                      {col}
                    </th>
                  ))}
                </tr>
              </thead>
            </table>
          </div>

          <div
            ref={scrollRef}
            onScroll={onScroll}
            className="min-h-[140px] max-h-[420px] flex-1 overflow-auto"
          >
            <div style={{ height: totalHeight }} className="relative">
              <table
                className="w-full table-fixed border-collapse text-left font-mono text-xs"
                style={{ transform: `translateY(${startIndex * ROW_HEIGHT}px)` }}
              >
                <colgroup>
                  <col className="w-12" />
                  {columns.map((col) => (
                    <col key={col} />
                  ))}
                </colgroup>
                <tbody>
                  {visible.map((row, offset) => {
                    const index = startIndex + offset;
                    const hasError = Boolean(row.error);
                    const expandable = columns.some((col) =>
                      isExpandableCell(row.values?.[col])
                    );
                    const shapMeta = extractShapMetadata(row.rawPrediction || row);
                    const clickable = !hasError && (expandable || shapMeta.supported);
                    const isSelected =
                      (!shapClosed && shapMeta.supported && selectedShapId === row.id) ||
                      expandedId === row.id;

                    return (
                      <tr
                        key={row.id}
                        style={{ height: ROW_HEIGHT }}
                        onClick={() => {
                          if (hasError) return;
                          if (shapMeta.supported) {
                            setShapClosed(false);
                            setSelectedShapId(row.id);
                          }
                          if (expandable) {
                            setExpandedId((prev) => (prev === row.id ? null : row.id));
                          }
                        }}
                        className={`border-b border-line transition-colors ${
                          hasError
                            ? 'bg-danger-soft text-danger'
                            : isSelected
                              ? 'bg-accent-soft text-ink'
                              : clickable
                                ? 'cursor-pointer hover:bg-surface-muted/60 text-ink'
                                : 'text-ink'
                        }`}
                      >
                        <td className="px-3 py-1.5 text-ink-muted">{index + 1}</td>
                        {hasError ? (
                          <td colSpan={Math.max(columns.length, 1)} className="truncate px-3 py-1.5">
                            {row.error}
                          </td>
                        ) : (
                          columns.map((col) => {
                            const value = row.values?.[col];
                            const open = expandedId === row.id && isExpandableCell(value);
                            return (
                              <td
                                key={col}
                                title={formatCell(value, true)}
                                className="truncate px-3 py-1.5"
                              >
                                {formatCell(value, open)}
                              </td>
                            );
                          })
                        )}
                      </tr>
                    );
                  })}
                </tbody>
              </table>
            </div>
          </div>

          {activeShapRow && !activeShapRow.error ? (
            <ShapModal
              row={activeShapRow}
              rowNumber={activeShapIndex + 1}
              featureNames={featureNames}
              shapMethod={shapMethod}
              onClose={() => {
                setShapClosed(true);
                setSelectedShapId(null);
              }}
            />
          ) : null}

          {expandedRow && !expandedRow.error ? (
            <div className="border-t border-line bg-surface-base p-3.5">
              <div className="mb-2 flex items-center justify-between text-xs font-semibold text-ink">
                <span>Row detail</span>
                <button
                  type="button"
                  onClick={() => setExpandedId(null)}
                  className="rounded-md border border-line-strong bg-surface-elevated px-2 py-0.5 text-xs text-ink hover:border-accent cursor-pointer"
                >
                  Close
                </button>
              </div>
              <pre className="m-0 max-h-48 overflow-auto rounded-lg bg-surface-code p-3 font-mono text-xs text-ink whitespace-pre-wrap">
                {columns
                  .map((col) => `${col}: ${formatCell(expandedRow.values?.[col], true)}`)
                  .join('\n')}
              </pre>
            </div>
          ) : null}
        </div>
      )}
    </aside>
  );
}

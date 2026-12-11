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
import React, { useRef } from 'react';
import { Upload } from 'lucide-react';

function hasFieldValue(value) {
  if (value == null || value === '') return false;
  if (typeof value === 'number') return !Number.isNaN(value);
  if (typeof value === 'boolean') return true;
  if (Array.isArray(value)) return value.length > 0;
  if (typeof value === 'object') return Object.values(value).some(hasFieldValue);
  return String(value).trim().length > 0;
}

export function formHasRequiredValues(formData, schema) {
  const required = Array.isArray(schema?.required) ? schema.required : [];
  if (required.length === 0) {
    if (formData == null || typeof formData !== 'object') return false;
    return Object.values(formData).some(hasFieldValue);
  }
  if (formData == null || typeof formData !== 'object') return false;
  return required.every((key) => hasFieldValue(formData[key]));
}

export default function InferActionFooter({
  file,
  onFileChange,
  onClearFile,
  onRunFile,
  formData = null,
  schema = null,
  streaming = false,
  streamCount = 0,
  onStop,
  disabled = false,
  batchHint,
  explain = false,
  onExplainChange = null,
  shapMethod = 'SHAP',
  shapSamples = '',
  onShapSamplesChange = null,
  shapRidge = '',
  onShapRidgeChange = null,
  onlineMode = false,
  onOnlineModeChange = null,
  persistUpdate = false,
  onPersistUpdateChange = null,
}) {
  const fileMode = Boolean(file);
  const inputRef = useRef(null);
  const canSubmit = formHasRequiredValues(formData, schema);
  const isKernelShap = shapMethod === 'KernelSHAP';

  const clearFile = () => {
    if (inputRef.current) inputRef.current.value = '';
    onClearFile();
  };

  return (
    <div className="mt-4 space-y-4 border-t border-line pt-4">
      <div className="rounded-xl border border-line bg-surface-base p-3.5 space-y-2">
        <div className="flex items-center justify-between gap-2">
          <h3 className="m-0 text-xs font-bold uppercase tracking-[0.06em] text-ink-muted">
            Batch from file
          </h3>
        </div>
        <p className="m-0 text-xs leading-relaxed text-ink-muted">{batchHint}</p>
        <label className="inline-flex items-center gap-2 rounded-lg border border-line-strong bg-surface-elevated px-3 py-1.5 text-xs font-semibold text-ink hover:border-accent hover:text-accent transition-colors cursor-pointer">
          <Upload size={14} />
          <span>CSV or JSON file</span>
          <input
            ref={inputRef}
            type="file"
            className="hidden"
            accept=".csv,.json,.jsonl,text/csv,application/json"
            onChange={(e) => onFileChange(e.target.files?.[0] || null)}
            disabled={disabled || streaming}
          />
        </label>
        {file ? (
          <div className="flex flex-wrap items-center justify-between gap-2 rounded-lg border border-line bg-surface-elevated px-3 py-2 text-xs">
            <span className="font-mono text-ink truncate">
              {file.name}{' '}
              <span className="text-ink-muted">
                ({Math.max(1, Math.round(file.size / 1024))} KB)
              </span>
            </span>
            <button
              type="button"
              onClick={clearFile}
              disabled={streaming}
              className="rounded-md border border-line-strong bg-surface-base px-2.5 py-1 text-xs font-medium text-ink hover:border-accent cursor-pointer disabled:opacity-50"
            >
              Clear file
            </button>
          </div>
        ) : null}
      </div>

      <div className="flex flex-col gap-3">
        {(onExplainChange || onOnlineModeChange) ? (
          <div className="flex flex-wrap items-center gap-x-4 gap-y-2 text-xs text-ink">
            {onOnlineModeChange ? (
              <>
                <label
                  className="inline-flex items-center gap-2 font-medium cursor-pointer"
                  title="Update model online with submitted data instead of running inference"
                >
                  <input
                    type="checkbox"
                    checked={onlineMode}
                    onChange={(e) => onOnlineModeChange(e.target.checked)}
                    disabled={disabled || streaming}
                    className="h-4 w-4 accent-[var(--accent)]"
                  />
                  <span>Online Update</span>
                </label>
                {onlineMode && onPersistUpdateChange ? (
                  <label
                    className="inline-flex items-center gap-2 font-medium cursor-pointer"
                    title="Persist updated model state back to its .sml file on disk"
                  >
                    <input
                      type="checkbox"
                      checked={persistUpdate}
                      onChange={(e) => onPersistUpdateChange(e.target.checked)}
                      disabled={disabled || streaming}
                      className="h-4 w-4 accent-[var(--accent)]"
                    />
                    <span>Persist to disk</span>
                  </label>
                ) : null}
              </>
            ) : null}

            {!onlineMode && onExplainChange ? (
              <>
                <label
                  className="inline-flex items-center gap-2 font-medium cursor-pointer"
                  title={`Compute SHAP feature explanations (${shapMethod})`}
                >
                  <input
                    type="checkbox"
                    checked={explain}
                    onChange={(e) => onExplainChange(e.target.checked)}
                    disabled={disabled || streaming}
                    className="h-4 w-4 accent-[var(--accent)]"
                  />
                  <span>Explain ({shapMethod})</span>
                </label>

                {explain && isKernelShap && (onShapSamplesChange || onShapRidgeChange) ? (
                  <div className="flex flex-wrap items-center gap-3">
                    {onShapSamplesChange ? (
                      <label
                        className="inline-flex items-center gap-1.5 text-ink-muted"
                        title="Maximum number of coalitions per instance (0 or blank = auto)"
                      >
                        <span>Samples</span>
                        <input
                          type="number"
                          min="0"
                          step="1"
                          placeholder="Auto"
                          value={shapSamples}
                          onChange={(e) => onShapSamplesChange(e.target.value)}
                          disabled={disabled || streaming}
                          className="w-20 rounded-md border border-line-strong bg-surface-base px-2 py-1 text-xs text-ink"
                        />
                      </label>
                    ) : null}
                    {onShapRidgeChange ? (
                      <label
                        className="inline-flex items-center gap-1.5 text-ink-muted"
                        title="L2 ridge regularization parameter (default: 1e-8)"
                      >
                        <span>Ridge</span>
                        <input
                          type="number"
                          min="0"
                          step="any"
                          placeholder="1e-8"
                          value={shapRidge}
                          onChange={(e) => onShapRidgeChange(e.target.value)}
                          disabled={disabled || streaming}
                          className="w-24 rounded-md border border-line-strong bg-surface-base px-2 py-1 text-xs text-ink"
                        />
                      </label>
                    ) : null}
                  </div>
                ) : null}
              </>
            ) : null}
          </div>
        ) : null}

        <div className="flex items-center gap-2">
          {fileMode ? (
            <button
              type="button"
              title={`Using ${file.name}`}
              onClick={onRunFile}
              disabled={disabled || streaming}
              className="smile-btn-primary rounded-lg px-4 py-2 text-sm font-semibold transition-colors cursor-pointer disabled:opacity-50 disabled:cursor-not-allowed"
            >
              {streaming
                ? onlineMode
                  ? 'Updating…'
                  : `Streaming… (${streamCount})`
                : onlineMode
                  ? 'Update from File'
                  : 'Run'}
            </button>
          ) : (
            <button
              type="submit"
              title="Using form"
              disabled={disabled || streaming || !canSubmit}
              className="smile-btn-primary rounded-lg px-4 py-2 text-sm font-semibold transition-colors cursor-pointer disabled:opacity-50 disabled:cursor-not-allowed"
            >
              {onlineMode ? 'Update Model' : 'Submit'}
            </button>
          )}
          {streaming ? (
            <button
              type="button"
              onClick={onStop}
              className="rounded-lg border border-line-strong bg-surface-elevated px-3 py-2 text-sm font-semibold text-ink hover:border-danger hover:text-danger transition-colors cursor-pointer"
            >
              Stop
            </button>
          ) : null}
        </div>
      </div>
    </div>
  );
}

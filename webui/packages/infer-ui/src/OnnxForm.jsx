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
import React, { useEffect, useId, useMemo, useRef, useState } from 'react';
import { Image as ImageIcon } from 'lucide-react';
import Form from '@rjsf/core';
import validator from '@rjsf/validator-ajv8';
import {
  findVisionInput,
  formDataToOnnxBody,
  imageFileToTensor,
  onnxToJsonSchema,
} from './onnxUtils';
import { imagenetEnrichment, modelLooksLikeImageNet } from './imagenetTopK';
import {
  detectBatchFileKind,
  prepareCsv,
  readSseStream,
  toJsonLines,
  tryParseJson,
} from './inferStream';
import { normalizePrediction } from './predictionRows';
import PredictionResults from './PredictionResults';
import InferActionFooter from './InferActionFooter';

export default function OnnxForm({
  modelId,
  versions = [],
  defaultVersion = null,
  inferenceBase = '/v1',
}) {
  const formIdPrefix = `onnx_${useId().replace(/[^a-zA-Z0-9_-]/g, '')}`;
  const [selectedVersion, setSelectedVersion] = useState('');
  const [info, setInfo] = useState(null);
  const [mode, setMode] = useState('auto');
  const [rows, setRows] = useState([]);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState(null);
  const [submitError, setSubmitError] = useState(null);
  const [imageFiles, setImageFiles] = useState([]);
  const [previewUrls, setPreviewUrls] = useState([]);
  const [submitting, setSubmitting] = useState(false);
  const [submitProgress, setSubmitProgress] = useState(null);
  const [batchFile, setBatchFile] = useState(null);
  const [formData, setFormData] = useState({});
  const [streaming, setStreaming] = useState(false);
  const [streamCount, setStreamCount] = useState(0);
  const [startedAt, setStartedAt] = useState(null);
  const [finishedAt, setFinishedAt] = useState(null);
  const abortRef = useRef(null);
  const resultIdRef = useRef(0);
  const pendingRef = useRef([]);
  const flushRafRef = useRef(0);

  const apiBase =
    typeof inferenceBase === 'string' && inferenceBase.trim()
      ? inferenceBase.trim().replace(/\/+$/, '') || '/v1'
      : '/v1';

  const modelBasePath = selectedVersion
    ? `${apiBase}/onnx/${modelId}/versions/${encodeURIComponent(selectedVersion)}`
    : `${apiBase}/onnx/${modelId}`;

  useEffect(() => {
    setSelectedVersion('');
  }, [modelId]);

  useEffect(() => {
    if (!modelId) return undefined;
    setLoading(true);
    setError(null);
    setInfo(null);
    setRows([]);
    setImageFiles([]);
    setPreviewUrls([]);
    setBatchFile(null);
    setFormData({});
    setSubmitError(null);
    setMode('auto');
    setStartedAt(null);
    setFinishedAt(null);
    setSubmitProgress(null);

    fetch(modelBasePath, { credentials: 'include' })
      .then((res) => {
        if (!res.ok) throw new Error('Failed to fetch ONNX model info');
        return res.json();
      })
      .then((data) => {
        setInfo(data);
        setLoading(false);
      })
      .catch((err) => {
        setError(err.message);
        setLoading(false);
      });

    return () => {
      abortRef.current?.abort();
      if (flushRafRef.current) cancelAnimationFrame(flushRafRef.current);
    };
  }, [modelId, modelBasePath]);

  useEffect(() => {
    if (!imageFiles.length) {
      setPreviewUrls([]);
      return undefined;
    }
    const urls = imageFiles.map((file) => URL.createObjectURL(file));
    setPreviewUrls(urls);
    return () => urls.forEach((url) => URL.revokeObjectURL(url));
  }, [imageFiles]);

  const vision = useMemo(() => (info ? findVisionInput(info) : null), [info]);
  const effectiveMode = mode === 'auto' ? (vision ? 'image' : 'numeric') : mode;
  const numericSchema = useMemo(() => (info ? onnxToJsonSchema(info) : null), [info]);
  const inputNames = useMemo(() => (info?.inputs || []).map((i) => i.name), [info]);

  const flushPending = () => {
    flushRafRef.current = 0;
    const batch = pendingRef.current;
    if (batch.length === 0) return;
    pendingRef.current = [];
    setRows((prev) => [...prev, ...batch]);
  };

  const queueRows = (entries) => {
    pendingRef.current.push(...entries);
    if (!flushRafRef.current) {
      flushRafRef.current = requestAnimationFrame(flushPending);
    }
  };

  const appendRow = (entry) => {
    const id = ++resultIdRef.current;
    setRows((prev) => [
      ...prev,
      entry.error
        ? { id, values: {}, error: entry.error }
        : { id, ...normalizePrediction(entry.data) },
    ]);
  };

  const beginRun = () => {
    if (flushRafRef.current) {
      cancelAnimationFrame(flushRafRef.current);
      flushRafRef.current = 0;
    }
    pendingRef.current = [];
    setRows([]);
    setStartedAt(Date.now());
    setFinishedAt(null);
  };

  const endRun = () => setFinishedAt(Date.now());

  const runPredict = async (body) => {
    setSubmitting(true);
    setSubmitError(null);
    beginRun();
    try {
      const res = await fetch(modelBasePath, {
        method: 'POST',
        credentials: 'include',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify(body),
      });
      if (!res.ok) {
        const text = await res.text();
        throw new Error(text || 'Failed to make an inference');
      }
      const data = await res.json();
      appendRow({ data });
    } catch (err) {
      setSubmitError(err.message);
    } finally {
      setSubmitting(false);
      endRun();
    }
  };

  const buildImageBody = async (file) => {
    const inputMeta = info.inputs.find((i) => i.name === vision.name);
    const tensor = await imageFileToTensor(file, vision.analysis, inputMeta?.elementType);
    const body = { [vision.name]: tensor };
    for (const input of info.inputs) {
      if (input.name === vision.name) continue;
      const n = (input.shape || []).reduce((acc, d) => (d > 0 ? acc * d : acc), 1);
      body[input.name] = Array(Math.max(n, 1)).fill(0);
    }
    return body;
  };

  const handleNumericSubmit = ({ formData: submitted }) => {
    if (batchFile) return;
    try {
      const body = formDataToOnnxBody(submitted, info);
      runPredict(body);
    } catch (err) {
      setSubmitError(err.message);
    }
  };

  const handleImageSubmit = async (event) => {
    event.preventDefault();
    if (!vision || imageFiles.length === 0) {
      setSubmitError('Select one or more image files first');
      return;
    }
    setSubmitting(true);
    setSubmitError(null);
    setSubmitProgress({ done: 0, total: imageFiles.length });
    beginRun();
    try {
      for (let i = 0; i < imageFiles.length; i++) {
        const file = imageFiles[i];
        setSubmitProgress({ done: i, total: imageFiles.length });
        try {
          const body = await buildImageBody(file);
          const res = await fetch(modelBasePath, {
            method: 'POST',
            credentials: 'include',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify(body),
          });
          if (!res.ok) {
            const text = await res.text();
            throw new Error(text || 'Failed to make an inference');
          }
          const data = await res.json();
          const id = ++resultIdRef.current;
          const normalized = normalizePrediction(data);
          const imagenet = imagenetEnrichment(data);
          setRows((prev) => [
            ...prev,
            {
              id,
              values: {
                file: file.name,
                ...(imagenet ?? {}),
                ...normalized.values,
              },
            },
          ]);
        } catch (err) {
          const id = ++resultIdRef.current;
          setRows((prev) => [
            ...prev,
            {
              id,
              values: { file: file.name },
              error: err.message || String(err),
            },
          ]);
        }
        setSubmitProgress({ done: i + 1, total: imageFiles.length });
      }
    } finally {
      setSubmitting(false);
      setSubmitProgress(null);
      endRun();
    }
  };

  const handleFilePredict = async () => {
    if (!batchFile || streaming) return;
    setSubmitError(null);
    const { isCsv, isJson } = detectBatchFileKind(batchFile);
    if (!isCsv && !isJson) {
      setSubmitError('Choose a .csv, .json, or .jsonl file');
      return;
    }
    if (isCsv && inputNames.length !== 1) {
      setSubmitError(
        'CSV streaming is only for single-input ONNX models; use JSON-lines for multiple inputs'
      );
      return;
    }

    abortRef.current?.abort();
    const controller = new AbortController();
    abortRef.current = controller;
    beginRun();
    setStreaming(true);
    setStreamCount(0);

    try {
      const text = await batchFile.text();
      let body;
      let contentType;
      if (isCsv) {
        body = prepareCsv(text, inputNames);
        contentType = 'text/plain';
      } else {
        body = toJsonLines(text);
        contentType = 'application/json';
      }
      if (!body.trim()) throw new Error('File has no data rows');

      const res = await fetch(`${modelBasePath}/stream`, {
        method: 'POST',
        credentials: 'include',
        headers: { 'Content-Type': contentType },
        body,
        signal: controller.signal,
      });
      if (!res.ok) {
        const msg = await res.text();
        throw new Error(msg || `Stream failed (${res.status})`);
      }

      let n = 0;
      await readSseStream(
        res,
        (payload) => {
          n += 1;
          setStreamCount(n);
          const id = ++resultIdRef.current;
          queueRows([{ id, ...normalizePrediction(tryParseJson(payload)) }]);
        },
        controller.signal
      );
      flushPending();
    } catch (err) {
      if (err.name !== 'AbortError') {
        setSubmitError(err.message || String(err));
      }
    } finally {
      if (flushRafRef.current) {
        cancelAnimationFrame(flushRafRef.current);
        flushRafRef.current = 0;
      }
      flushPending();
      setStreaming(false);
      endRun();
    }
  };

  if (loading) {
    return (
      <div className="flex h-full items-center justify-center p-8 text-sm text-ink-muted">
        Loading form…
      </div>
    );
  }
  if (error && !info) {
    return (
      <div className="p-6">
        <div className="rounded-xl bg-danger-soft px-4 py-3 text-sm text-danger">
          Error: {error}
        </div>
      </div>
    );
  }
  if (!info) return null;

  const busy = submitting || streaming;
  const availableVersions =
    Array.isArray(info?.versions) && info.versions.length > 0 ? info.versions : versions;

  return (
    <div className="flex h-full min-h-0 flex-col gap-5 lg:flex-row">
      <section className="flex w-full flex-col overflow-y-auto rounded-2xl border border-line bg-surface-elevated p-5 shadow-sm lg:w-[440px] lg:shrink-0">
        <div className="mb-4 space-y-2 border-b border-line pb-4">
          <h2 className="m-0 font-mono text-base font-bold text-ink">{info.id}</h2>
          <p className="m-0 text-xs text-ink-muted">
            {info.graphName || 'ONNX'}
            {info.version != null ? ` · v${info.version}` : ''}
          </p>
          <div className="flex flex-wrap items-center gap-3 pt-1 text-xs text-ink-muted">
            {availableVersions.length > 1 ? (
              <label className="inline-flex items-center gap-1.5 font-medium">
                <span>Version</span>
                <select
                  value={selectedVersion}
                  onChange={(e) => setSelectedVersion(e.target.value)}
                  disabled={busy}
                  className="rounded-lg border border-line-strong bg-surface-base px-2 py-1 text-xs text-ink"
                >
                  <option value="">
                    Default{defaultVersion ? ` (v${defaultVersion})` : ''}
                  </option>
                  {availableVersions.map((v) => (
                    <option key={v} value={v}>
                      v{v}
                    </option>
                  ))}
                </select>
              </label>
            ) : null}
            <label className="inline-flex items-center gap-1.5 font-medium">
              <span>Input mode</span>
              <select
                value={mode}
                onChange={(e) => setMode(e.target.value)}
                disabled={busy}
                className="rounded-lg border border-line-strong bg-surface-base px-2 py-1 text-xs text-ink"
              >
                <option value="auto">Auto{vision ? ' (image)' : ' (numeric)'}</option>
                <option value="numeric">Numeric</option>
                <option value="image" disabled={!vision}>
                  Image{vision ? '' : ' (not detected)'}
                </option>
              </select>
            </label>
          </div>
          {vision ? (
            <p className="m-0 text-xs text-ink-muted">
              Detected image input{' '}
              <code className="rounded bg-surface-code px-1 py-0.5 font-mono text-[11px]">
                {vision.name}
              </code>{' '}
              {vision.analysis.layout.toUpperCase()} {vision.analysis.height}×
              {vision.analysis.width}×{vision.analysis.channels}
            </p>
          ) : null}
        </div>

        {effectiveMode === 'image' && vision ? (
          <form className="space-y-4" onSubmit={handleImageSubmit}>
            <label className="inline-flex items-center gap-2 rounded-lg border border-line-strong bg-surface-base px-3.5 py-2 text-xs font-semibold text-ink hover:border-accent hover:text-accent transition-colors cursor-pointer">
              <ImageIcon size={15} />
              <span>Upload images</span>
              <input
                type="file"
                accept="image/*"
                multiple
                className="hidden"
                onChange={(e) => setImageFiles(Array.from(e.target.files || []))}
                disabled={busy}
              />
            </label>

            {imageFiles.length > 0 ? (
              <p className="m-0 text-xs font-medium text-ink">
                {imageFiles.length} file{imageFiles.length === 1 ? '' : 's'} selected
              </p>
            ) : null}

            {previewUrls.length > 0 ? (
              <>
                <div className="grid grid-cols-3 gap-2">
                  {previewUrls.map((url, i) => (
                    <div
                      key={`${imageFiles[i]?.name}-${i}`}
                      className="overflow-hidden rounded-lg border border-line bg-surface-base p-1.5"
                    >
                      <img
                        src={url}
                        alt={imageFiles[i]?.name || 'Selected'}
                        className="h-20 w-full rounded object-cover"
                      />
                      <p
                        className="m-0 mt-1 truncate text-[10px] text-ink-muted"
                        title={imageFiles[i]?.name}
                      >
                        {imageFiles[i]?.name}
                      </p>
                    </div>
                  ))}
                </div>
                <p className="m-0 text-xs text-ink-muted">
                  Each image is resized to {vision.analysis.width}×{vision.analysis.height},{' '}
                  {vision.analysis.layout.toUpperCase()}, values{' '}
                  {(() => {
                    const t =
                      info.inputs.find((i) => i.name === vision.name)?.elementType || 'FLOAT';
                    return t === 'FLOAT' || t === 'DOUBLE'
                      ? '[0, 1] then ImageNet mean/std'
                      : '[0, 255]';
                  })()}
                  {modelLooksLikeImageNet(info)
                    ? '. 1000-d output → ImageNet top-5 labels assumed'
                    : ''}
                </p>
              </>
            ) : null}

            <button
              type="submit"
              disabled={imageFiles.length === 0 || busy}
              className="smile-btn-primary rounded-lg px-4 py-2 text-sm font-semibold cursor-pointer disabled:opacity-45 disabled:cursor-not-allowed"
            >
              {submitting
                ? submitProgress
                  ? `Submitting… (${submitProgress.done}/${submitProgress.total})`
                  : 'Submitting…'
                : 'Submit'}
            </button>
          </form>
        ) : (
          numericSchema && (
            <Form
              idPrefix={formIdPrefix}
              schema={numericSchema.schema}
              uiSchema={numericSchema.uiSchema}
              validator={validator}
              formData={formData}
              onChange={({ formData: next }) => setFormData(next)}
              onSubmit={handleNumericSubmit}
              disabled={busy}
            >
              <InferActionFooter
                file={batchFile}
                formData={formData}
                schema={numericSchema.schema}
                onFileChange={setBatchFile}
                onClearFile={() => setBatchFile(null)}
                onRunFile={handleFilePredict}
                streaming={streaming}
                streamCount={streamCount}
                onStop={() => abortRef.current?.abort()}
                disabled={busy}
                batchHint={
                  inputNames.length === 1 ? (
                    <>
                      CSV floats for input{' '}
                      <code className="rounded bg-surface-code px-1 py-0.5 font-mono text-[11px]">
                        {inputNames[0]}
                      </code>
                      , or JSON / JSON-lines with named tensors.
                    </>
                  ) : (
                    <>
                      Use JSON / JSON-lines with inputs{' '}
                      <code className="rounded bg-surface-code px-1 py-0.5 font-mono text-[11px]">
                        {inputNames.join(', ') || '…'}
                      </code>
                      . CSV is only for single-input models.
                    </>
                  )
                }
              />
            </Form>
          )
        )}

        {submitError ? (
          <div className="mt-3 rounded-lg bg-danger-soft px-3 py-2 text-xs text-danger" role="alert">
            {submitError}
          </div>
        ) : null}
      </section>

      <PredictionResults
        rows={rows}
        streaming={streaming}
        startedAt={startedAt}
        finishedAt={finishedAt}
        onClear={() => {
          setRows([]);
          setStartedAt(null);
          setFinishedAt(null);
        }}
      />
    </div>
  );
}

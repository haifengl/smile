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
import React, { useEffect, useId, useRef, useState } from 'react';
import Form from '@rjsf/core';
import validator from '@rjsf/validator-ajv8';
import {
  detectBatchFileKind,
  prepareCsv,
  readSseStream,
  toJsonLines,
  tryParseJson,
} from './inferStream';
import { normalizePrediction } from './predictionRows';
import {
  buildExplainUrl,
  isKernelShapAlgorithm,
  shapMethodForAlgorithm,
} from './shap/shapUtils';
import PredictionResults from './PredictionResults';
import InferActionFooter from './InferActionFooter';

function typeOf(type) {
  switch (type) {
    case 'float':
    case 'double':
      return 'number';
    case 'byte':
    case 'short':
    case 'char':
    case 'integer':
    case 'long':
      return 'integer';
    case 'bool':
      return 'boolean';
    default:
      return type;
  }
}

function toJsonSchema(model, onlineMode = false) {
  const jsonSchema = {
    title: model.id,
    type: 'object',
    required: [],
    properties: {},
  };
  for (const key in model.schema) {
    const field = model.schema[key];
    jsonSchema.properties[key] = { type: typeOf(field.type) };
    if (!field.nullable) {
      jsonSchema.required.push(key);
    }
  }
  if (onlineMode && model.response) {
    jsonSchema.properties[model.response] = {
      type: typeOf(model.responseType || 'number'),
      title: `${model.response} (target)`,
    };
    jsonSchema.required.push(model.response);
  }
  return jsonSchema;
}

function schemaKeys(model, onlineMode = false) {
  const keys = model?.schema ? Object.keys(model.schema) : [];
  if (onlineMode && model?.response && !keys.includes(model.response)) {
    return [...keys, model.response];
  }
  return keys;
}

export default function SmileForm({
  modelId,
  versions = [],
  defaultVersion = null,
  readOnlyOnlineUpdate = false,
  inferenceBase = '/v1',
}) {
  const formIdPrefix = `smile_${useId().replace(/[^a-zA-Z0-9_-]/g, '')}`;
  const [selectedVersion, setSelectedVersion] = useState('');
  const [modelMeta, setModelMeta] = useState(null);
  const [schema, setSchema] = useState(null);
  const [rows, setRows] = useState([]);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState(null);
  const [submitError, setSubmitError] = useState(null);
  const [file, setFile] = useState(null);
  const [formData, setFormData] = useState({});
  const [explain, setExplain] = useState(true);
  const [shapSamples, setShapSamples] = useState('');
  const [shapRidge, setShapRidge] = useState('');
  const [onlineMode, setOnlineMode] = useState(false);
  const [persistUpdate, setPersistUpdate] = useState(false);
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
    ? `${apiBase}/smile/${modelId}/versions/${encodeURIComponent(selectedVersion)}`
    : `${apiBase}/smile/${modelId}`;

  useEffect(() => {
    setSelectedVersion('');
  }, [modelId]);

  useEffect(() => {
    if (readOnlyOnlineUpdate && onlineMode) {
      setOnlineMode(false);
      setPersistUpdate(false);
      if (modelMeta) setSchema(toJsonSchema(modelMeta, false));
    }
  }, [readOnlyOnlineUpdate, onlineMode, modelMeta]);

  useEffect(() => {
    if (!modelId) return undefined;
    setLoading(true);
    setError(null);
    setSchema(null);
    setModelMeta(null);
    setRows([]);
    setFile(null);
    setFormData({});
    setOnlineMode(false);
    setPersistUpdate(false);
    setSubmitError(null);
    setStartedAt(null);
    setFinishedAt(null);

    fetch(modelBasePath, { credentials: 'include' })
      .then((res) => {
        if (!res.ok) throw new Error('Failed to fetch model schema');
        return res.json();
      })
      .then((data) => {
        setModelMeta(data);
        setSchema(toJsonSchema(data, false));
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

  const appendRow = (entry, inputData = null) => {
    const id = ++resultIdRef.current;
    if (entry.error) {
      setRows((prev) => [...prev, { id, values: {}, error: entry.error }]);
      return;
    }
    const normalized = normalizePrediction(entry.data);
    if (inputData && normalized.values) {
      normalized.values.input = inputData;
    }
    setRows((prev) => [...prev, { id, ...normalized }]);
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

  const handleOnlineModeChange = (nextOnline) => {
    if (readOnlyOnlineUpdate) return;
    setOnlineMode(nextOnline);
    if (modelMeta) setSchema(toJsonSchema(modelMeta, nextOnline));
  };

  const handleSubmit = ({ formData: submitted }) => {
    if (file) return;
    setSubmitError(null);
    beginRun();

    if (onlineMode && !readOnlyOnlineUpdate) {
      const updateUrl = persistUpdate
        ? `${modelBasePath}/update?persist=true`
        : `${modelBasePath}/update`;
      fetch(updateUrl, {
        method: 'POST',
        credentials: 'include',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify(submitted),
      })
        .then(async (res) => {
          if (!res.ok) {
            const msg = await res.text();
            throw new Error(msg || 'Failed to update model');
          }
          return res.json();
        })
        .then((data) => {
          appendRow({ data }, submitted);
          endRun();
        })
        .catch((err) => {
          setSubmitError(err.message);
          endRun();
        });
      return;
    }

    const shapMethod = shapMethodForAlgorithm(modelMeta?.algorithm);
    const shapOptions = isKernelShapAlgorithm(modelMeta?.algorithm)
      ? { samples: shapSamples, ridge: shapRidge }
      : null;
    const url = buildExplainUrl(modelBasePath, Boolean(shapMethod) && explain, shapOptions);

    fetch(url, {
      method: 'POST',
      credentials: 'include',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify(submitted),
    })
      .then((res) => {
        if (!res.ok) throw new Error('Failed to make an inference');
        return res.json();
      })
      .then((data) => {
        appendRow({ data }, submitted);
        endRun();
      })
      .catch((err) => {
        setSubmitError(err.message);
        endRun();
      });
  };

  const handleFilePredict = async () => {
    if (!file || streaming) return;
    setSubmitError(null);
    const keys = schemaKeys(modelMeta, onlineMode);
    const { isCsv, isJson } = detectBatchFileKind(file);

    if (!isCsv && !isJson) {
      setSubmitError('Choose a .csv, .json, or .jsonl file');
      return;
    }

    abortRef.current?.abort();
    const controller = new AbortController();
    abortRef.current = controller;

    beginRun();
    setStreaming(true);
    setStreamCount(0);

    try {
      const text = await file.text();
      let body;
      let contentType;
      if (isCsv) {
        body = prepareCsv(text, keys);
        contentType = 'text/plain';
      } else {
        body = toJsonLines(text);
        contentType = 'application/json';
      }
      if (!body.trim()) throw new Error('File has no data rows');

      if (onlineMode && !readOnlyOnlineUpdate) {
        const updateStreamUrl = persistUpdate
          ? `${modelBasePath}/update/stream?persist=true`
          : `${modelBasePath}/update/stream`;
        const res = await fetch(updateStreamUrl, {
          method: 'POST',
          credentials: 'include',
          headers: { 'Content-Type': contentType },
          body,
          signal: controller.signal,
        });
        if (!res.ok) {
          const msg = await res.text();
          throw new Error(msg || `Update failed (${res.status})`);
        }
        const data = await res.json();
        appendRow({ data });
        return;
      }

      const shapMethod = shapMethodForAlgorithm(modelMeta?.algorithm);
      const shapOptions = isKernelShapAlgorithm(modelMeta?.algorithm)
        ? { samples: shapSamples, ridge: shapRidge }
        : null;
      const streamUrl = buildExplainUrl(
        `${modelBasePath}/stream`,
        Boolean(shapMethod) && explain,
        shapOptions
      );

      const res = await fetch(streamUrl, {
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
  if (error) {
    return (
      <div className="p-6">
        <div className="rounded-xl bg-danger-soft px-4 py-3 text-sm text-danger">
          Error: {error}
        </div>
      </div>
    );
  }
  if (!schema) return null;

  const keys = schemaKeys(modelMeta, onlineMode);
  const shapMethod = shapMethodForAlgorithm(modelMeta?.algorithm);
  const availableVersions =
    Array.isArray(modelMeta?.versions) && modelMeta.versions.length > 0
      ? modelMeta.versions
      : versions;
  const allowOnline = Boolean(modelMeta?.online && !readOnlyOnlineUpdate);

  return (
    <div className="flex h-full min-h-0 flex-col gap-5 lg:flex-row">
      <section className="flex w-full flex-col overflow-y-auto rounded-2xl border border-line bg-surface-elevated p-5 shadow-sm lg:w-[440px] lg:shrink-0">
        {availableVersions.length > 1 ? (
          <div className="mb-4 flex items-center gap-2 text-xs text-ink-muted">
            <label className="inline-flex items-center gap-2 font-medium">
              <span>Version</span>
              <select
                value={selectedVersion}
                onChange={(e) => setSelectedVersion(e.target.value)}
                disabled={streaming}
                className="rounded-lg border border-line-strong bg-surface-base px-2.5 py-1 text-xs text-ink"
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
          </div>
        ) : null}

        <Form
          idPrefix={formIdPrefix}
          schema={schema}
          validator={validator}
          formData={formData}
          onChange={({ formData: next }) => setFormData(next)}
          onSubmit={handleSubmit}
          disabled={streaming}
        >
          <InferActionFooter
            file={file}
            formData={formData}
            schema={schema}
            onFileChange={setFile}
            onClearFile={() => setFile(null)}
            onRunFile={handleFilePredict}
            streaming={streaming}
            streamCount={streamCount}
            onStop={() => abortRef.current?.abort()}
            disabled={streaming}
            explain={Boolean(shapMethod) && explain}
            onExplainChange={shapMethod ? setExplain : null}
            shapMethod={shapMethod}
            shapSamples={shapSamples}
            onShapSamplesChange={setShapSamples}
            shapRidge={shapRidge}
            onShapRidgeChange={setShapRidge}
            onlineMode={onlineMode}
            onOnlineModeChange={allowOnline ? handleOnlineModeChange : null}
            persistUpdate={persistUpdate}
            onPersistUpdateChange={allowOnline ? setPersistUpdate : null}
            batchHint={
              <>
                Upload CSV (column order:{' '}
                <code className="rounded bg-surface-code px-1 py-0.5 font-mono text-[11px]">
                  {keys.join(', ') || 'schema fields'}
                </code>
                ) or JSON / JSON-lines. With a file selected, the primary button runs the batch;
                otherwise it submits the form.
              </>
            }
          />
        </Form>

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
        featureNames={keys}
        shapMethod={shapMethod}
        onClear={() => {
          setRows([]);
          setStartedAt(null);
          setFinishedAt(null);
        }}
      />
    </div>
  );
}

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
import React, { useCallback, useEffect, useRef, useState } from 'react';
import { PanelLeft, X } from 'lucide-react';
import { CollapsiblePanel } from '@smile/ui';
import ModelSidebar from './ModelSidebar';
import InferenceForm from './InferenceForm';
import StatelessChatBox from './StatelessChatBox';
import { normalizeCatalogModels, syncMountedModels } from './modelCatalog';

/**
 * Interactive prediction workbench shared across {@code apps/serve-infer},
 * {@code apps/serve-jvm}, and {@code apps/chat-app} ({@code /infer/}).
 *
 * @param {object} props
 * @param {string[]} [props.allowedKinds] Filter catalog kinds (e.g. ['SMILE', 'ONNX'] or ['SMILE', 'ONNX', 'LLM'])
 * @param {boolean} [props.statelessChat] Allow rendering StatelessChatBox for LLM models (serve-jvm only)
 * @param {boolean} [props.readOnlyOnlineUpdate] Hide Online Update / Persist toggles (Cluster Portal)
 */
export default function InferWorkbench({
  allowedKinds = ['SMILE', 'ONNX'],
  statelessChat = false,
  readOnlyOnlineUpdate = false,
  inferenceBase = '/v1',
  models: externalModels = null,
}) {
  const [models, setModels] = useState(externalModels || []);
  const [selectedModel, setSelectedModel] = useState(null);
  const [mountedModels, setMountedModels] = useState([]);
  const [mobileDrawerOpen, setMobileDrawerOpen] = useState(false);
  const [refreshing, setRefreshing] = useState(false);
  const requestIdRef = useRef(0);
  const queryModelAppliedRef = useRef(false);

  const kindsKey = allowedKinds.join(',');
  const apiBase =
    typeof inferenceBase === 'string' && inferenceBase.trim()
      ? inferenceBase.trim().replace(/\/+$/, '') || '/v1'
      : null;

  const fetchModels = useCallback(() => {
    if (!apiBase) return;
    const requestId = ++requestIdRef.current;
    const kinds = kindsKey ? kindsKey.split(',') : ['SMILE', 'ONNX'];
    setRefreshing(true);
    fetch(`${apiBase}/models`, { credentials: 'include' })
      .then((res) => (res.ok ? res.json() : { data: [] }))
      .catch(() => ({ data: [] }))
      .then((catalog) => {
        if (requestIdRef.current !== requestId) return;
        const nextModels = normalizeCatalogModels(catalog?.data, kinds);
        setModels(nextModels);
        setSelectedModel((prev) => {
          if (!prev) return null;
          return nextModels.find((m) => m.id === prev.id) || null;
        });
        setMountedModels((prev) => syncMountedModels(prev, nextModels));
      })
      .finally(() => {
        if (requestIdRef.current === requestId) {
          setRefreshing(false);
        }
      });
  }, [kindsKey, apiBase]);

  useEffect(() => {
    if (Array.isArray(externalModels)) {
      const kinds = kindsKey ? kindsKey.split(',') : ['SMILE', 'ONNX'];
      const nextModels = normalizeCatalogModels(externalModels, kinds);
      setModels(nextModels);
      setSelectedModel((prev) => {
        if (!prev) return null;
        return nextModels.find((m) => m.id === prev.id) || null;
      });
      setMountedModels((prev) => syncMountedModels(prev, nextModels));
      return undefined;
    }

    if (!apiBase) return undefined;
    fetchModels();
    return () => {
      requestIdRef.current += 1;
    };
  }, [kindsKey, externalModels, apiBase, fetchModels]);

  const selectModel = useCallback((model) => {
    setSelectedModel(model);
    setMobileDrawerOpen(false);
    if (model?.id) {
      setMountedModels((prev) =>
        prev.some((m) => m.id === model.id)
          ? prev.map((m) => (m.id === model.id ? model : m))
          : [...prev, model]
      );
    }
  }, []);

  useEffect(() => {
    if (!models.length) return;
    if (!queryModelAppliedRef.current) {
      const params = new URLSearchParams(window.location.search);
      const queryModelId = params.get('model');
      if (queryModelId) {
        const match = models.find((m) => m.id === queryModelId);
        if (match) {
          queryModelAppliedRef.current = true;
          selectModel(match);
          return;
        }
      }
    }
    if (!selectedModel && models.length === 1) {
      selectModel(models[0]);
    }
  }, [models, selectedModel, selectModel]);

  const canRefresh = !Array.isArray(externalModels);

  return (
    <div className="flex min-h-0 flex-1 overflow-hidden">
      <CollapsiblePanel
        side="left"
        storageKey="smile.infer.model-sidebar.expanded"
        defaultExpanded={true}
        width={280}
        ariaLabel="Models"
      >
        <ModelSidebar
          models={models}
          selectedModel={selectedModel}
          onSelect={selectModel}
          onRefresh={canRefresh ? fetchModels : undefined}
          refreshing={refreshing}
        />
      </CollapsiblePanel>

      {/* Mobile model picker trigger + drawer */}
      {mobileDrawerOpen ? (
        <div className="fixed inset-0 z-50 md:hidden" role="dialog" aria-modal="true" aria-label="Models">
          <div
            className="absolute inset-0 bg-black/45 backdrop-blur-xs"
            onClick={() => setMobileDrawerOpen(false)}
          />
          <div className="absolute left-0 top-0 bottom-0 flex w-72 max-w-[85vw] flex-col border-r border-line bg-surface-elevated shadow-2xl">
            <div className="flex items-center justify-between border-b border-line px-4 py-3">
              <span className="text-sm font-bold text-ink">Models</span>
              <button
                type="button"
                className="smile-icon-btn"
                onClick={() => setMobileDrawerOpen(false)}
                aria-label="Close model list"
              >
                <X size={16} />
              </button>
            </div>
            <div className="flex min-h-0 flex-1 flex-col">
              <ModelSidebar
                models={models}
                selectedModel={selectedModel}
                onSelect={selectModel}
                onRefresh={canRefresh ? fetchModels : undefined}
                refreshing={refreshing}
              />
            </div>
          </div>
        </div>
      ) : null}

      <main className="flex min-h-0 min-w-0 flex-1 flex-col overflow-hidden bg-surface-base">
        <div className="flex items-center gap-2 border-b border-line bg-surface-elevated px-3 py-2 md:hidden">
          <button
            type="button"
            onClick={() => setMobileDrawerOpen(true)}
            className="inline-flex items-center gap-1.5 rounded-lg border border-line-strong bg-surface-base px-2.5 py-1.5 text-xs font-semibold text-ink"
          >
            <PanelLeft size={14} />
            <span>Models ({models.length})</span>
          </button>
          {selectedModel ? (
            <span className="truncate font-mono text-xs text-ink-muted">
              {selectedModel.id}
            </span>
          ) : null}
        </div>

        <div className="min-h-0 flex-1 overflow-auto p-4 sm:p-5">
          {!selectedModel ? (
            <div className="flex h-full items-center justify-center text-center">
              <p className="max-w-sm rounded-2xl border border-line bg-surface-elevated px-6 py-5 text-sm text-ink-muted shadow-sm">
                {models.length === 0
                  ? 'No inference models are currently loaded.'
                  : statelessChat
                    ? 'Select a model from the sidebar to run inference or stateless chat.'
                    : 'Select a SMILE or ONNX model from the sidebar to run predictions and SHAP explanations.'}
              </p>
            </div>
          ) : null}

          {mountedModels.map((model) => {
            const active = selectedModel?.id === model.id;
            return (
              <div
                key={model.id}
                className="h-full"
                style={{ display: active ? 'block' : 'none' }}
              >
                {model.type === 'chat' && statelessChat ? (
                  <StatelessChatBox
                    modelId={model.id}
                    inferenceBase={apiBase || '/v1'}
                  />
                ) : (
                  <InferenceForm
                    model={model}
                    readOnlyOnlineUpdate={readOnlyOnlineUpdate}
                    inferenceBase={apiBase || '/v1'}
                  />
                )}
              </div>
            );
          })}
        </div>
      </main>
    </div>
  );
}

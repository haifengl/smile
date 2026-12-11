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
import React, { useEffect, useMemo, useRef, useState } from 'react';
import { Download, X } from 'lucide-react';
import { toPng } from 'html-to-image';
import WaterfallPlot from './WaterfallPlot';
import ForcePlot from './ForcePlot';
import DecisionPlot from './DecisionPlot';
import { extractShapMetadata, prepareExplanation } from './shapUtils';

export default function ShapModal({
  row,
  rowNumber,
  featureNames = [],
  shapMethod = 'SHAP',
  onClose,
}) {
  const [activeTab, setActiveTab] = useState('waterfall');
  const [targetClass, setTargetClass] = useState(0);
  const [topK, setTopK] = useState(10);
  const [plotWidth, setPlotWidth] = useState(640);
  const plotRef = useRef(null);

  const meta = useMemo(() => extractShapMetadata(row?.rawPrediction || row), [row]);

  useEffect(() => {
    if (meta.isMultiClass && row?.values?.prediction != null) {
      const pred = Number(row.values.prediction);
      if (!Number.isNaN(pred) && pred >= 0 && pred < meta.numClasses) {
        setTargetClass(pred);
      }
    }
  }, [row, meta]);

  useEffect(() => {
    const el = plotRef.current;
    if (!el) return undefined;
    const updateWidth = () => {
      const style = getComputedStyle(el);
      const padX = (parseFloat(style.paddingLeft) || 0) + (parseFloat(style.paddingRight) || 0);
      const w = el.clientWidth - padX - 2;
      if (w > 240) {
        setPlotWidth(Math.max(420, Math.floor(w)));
      }
    };
    updateWidth();
    const observer = new ResizeObserver(updateWidth);
    observer.observe(el);
    return () => observer.disconnect();
  }, [row]);

  const explanation = useMemo(() => {
    if (!row) return null;
    return prepareExplanation({
      prediction: row.rawPrediction || row,
      featureNames,
      featureValues: row.values?.input || row.values,
      targetClass,
    });
  }, [row, featureNames, targetClass]);

  if (!row || !meta.supported || !explanation?.valid) {
    return null;
  }

  const displayRowNum = rowNumber ?? row.id ?? 1;

  const handleExportPng = async () => {
    if (!plotRef.current) return;
    try {
      const bg =
        getComputedStyle(document.documentElement)
          .getPropertyValue('--bg-elevated')
          .trim() || '#ffffff';
      const dataUrl = await toPng(plotRef.current, { backgroundColor: bg });
      const link = document.createElement('a');
      link.download = `shap-${activeTab}-row-${displayRowNum}.png`;
      link.href = dataUrl;
      link.click();
    } catch (err) {
      console.error('Failed to export SHAP plot PNG', err);
    }
  };

  return (
    <div className="flex flex-col border-t border-line bg-surface-elevated">
      <div className="flex flex-wrap items-center justify-between gap-2 border-b border-line bg-surface-muted/40 px-4 py-2.5">
        <div className="text-sm font-semibold text-ink">
          Feature Explanations ({shapMethod}) - Row #{displayRowNum}
        </div>
        <div className="flex items-center gap-2">
          <button
            type="button"
            onClick={handleExportPng}
            title="Export plot as PNG"
            className="inline-flex items-center gap-1.5 rounded-lg border border-line-strong bg-surface-elevated px-2.5 py-1 text-xs font-medium text-ink hover:border-accent hover:text-accent transition-colors cursor-pointer"
          >
            <Download size={13} />
            Export PNG
          </button>
          {onClose ? (
            <button
              type="button"
              onClick={onClose}
              className="inline-flex items-center gap-1 rounded-lg border border-line-strong bg-surface-elevated px-2.5 py-1 text-xs font-medium text-ink hover:border-accent hover:text-accent transition-colors cursor-pointer"
            >
              <X size={13} />
              Close
            </button>
          ) : null}
        </div>
      </div>

      <div className="flex flex-wrap items-center justify-between gap-3 border-b border-line px-4 py-2">
        <div className="inline-flex rounded-lg border border-line bg-surface-base p-0.5">
          {['waterfall', 'force', 'decision'].map((tab) => (
            <button
              key={tab}
              type="button"
              onClick={() => setActiveTab(tab)}
              className={`rounded-md px-3 py-1 text-xs font-semibold capitalize transition-colors cursor-pointer ${
                activeTab === tab
                  ? 'bg-accent text-accent-fg'
                  : 'text-ink-muted hover:text-ink'
              }`}
            >
              {tab}
            </button>
          ))}
        </div>

        <div className="flex flex-wrap items-center gap-3 text-xs text-ink-muted">
          {meta.isMultiClass ? (
            <label className="inline-flex items-center gap-1.5">
              <span>Class:</span>
              <select
                value={targetClass}
                onChange={(e) => setTargetClass(Number(e.target.value))}
                className="rounded-md border border-line-strong bg-surface-base px-2 py-1 text-xs text-ink"
              >
                {Array.from({ length: meta.numClasses }).map((_, c) => (
                  <option key={c} value={c}>
                    Class {c}
                  </option>
                ))}
              </select>
            </label>
          ) : null}

          <label className="inline-flex items-center gap-1.5">
            <span>Top Features:</span>
            <select
              value={topK}
              onChange={(e) => setTopK(Number(e.target.value))}
              className="rounded-md border border-line-strong bg-surface-base px-2 py-1 text-xs text-ink"
            >
              <option value={5}>Top 5</option>
              <option value={10}>Top 10</option>
              <option value={15}>Top 15</option>
              <option value={20}>Top 20</option>
              <option value={100}>All</option>
            </select>
          </label>
        </div>
      </div>

      <div className="overflow-x-auto p-4" ref={plotRef}>
        {activeTab === 'waterfall' ? (
          <WaterfallPlot
            baseValue={explanation.baseValue}
            predictionValue={explanation.predictionValue}
            features={explanation.features}
            topK={topK}
            width={plotWidth}
          />
        ) : null}
        {activeTab === 'force' ? (
          <ForcePlot
            baseValue={explanation.baseValue}
            predictionValue={explanation.predictionValue}
            features={explanation.features}
            topK={topK}
            width={plotWidth}
          />
        ) : null}
        {activeTab === 'decision' ? (
          <DecisionPlot
            baseValue={explanation.baseValue}
            predictionValue={explanation.predictionValue}
            features={explanation.features}
            topK={topK}
            width={plotWidth}
          />
        ) : null}
      </div>
    </div>
  );
}

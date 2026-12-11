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
import assert from 'node:assert/strict';
import { describe, it } from 'node:test';
import {
  modelCategory,
  normalizeCatalogModels,
  panelType,
  syncMountedModels,
} from './modelCatalog.js';

describe('modelCatalog helpers', () => {
  it('normalizes model kinds strictly without guessing unknown kinds', () => {
    assert.equal(modelCategory('LLM'), 'LLM');
    assert.equal(modelCategory('llm'), 'LLM');
    assert.equal(modelCategory('ONNX'), 'ONNX');
    assert.equal(modelCategory('onnx'), 'ONNX');
    assert.equal(modelCategory('SMILE'), 'SMILE');
    assert.equal(modelCategory('smile'), 'SMILE');
    assert.equal(modelCategory('EMBEDDING'), 'EMBEDDING');
    assert.equal(modelCategory('ASR'), 'ASR');
    assert.equal(modelCategory(null), '');
  });

  it('maps supported kinds to UI panel types and rejects unsupported kinds', () => {
    assert.equal(panelType('LLM'), 'chat');
    assert.equal(panelType('llm'), 'chat');
    assert.equal(panelType('ONNX'), 'onnx');
    assert.equal(panelType('onnx'), 'onnx');
    assert.equal(panelType('SMILE'), 'smile');
    assert.equal(panelType('smile'), 'smile');
    assert.equal(panelType('EMBEDDING'), null);
    assert.equal(panelType('RERANK'), null);
    assert.equal(panelType('ASR'), null);
    assert.equal(panelType('TTS'), null);
    assert.equal(panelType('random-forest'), null);
    assert.equal(panelType(null), null);
  });

  it('filters strictly by allowedKinds, excludes future non-infer kinds, and preserves family', () => {
    const raw = [
      { id: 'iris_random_forest', kind: 'SMILE', family: 'random-forest', version: '1', versions: ['1'] },
      { id: 'iris_kmeans', kind: 'SMILE', family: 'kmeans', version: '1', versions: ['1'] },
      { id: 'squeezenet', kind: 'ONNX', family: 'squeezenet', version: '1', versions: ['1'] },
      { id: 'resnet50', kind: 'ONNX', version: '1', versions: ['1'] },
      { id: 'Qwen/Qwen3-8B', kind: 'LLM', family: 'alibaba/qwen3' },
      { id: 'bge-small-en', kind: 'EMBEDDING', family: 'bge' },
      { id: 'bge-reranker', kind: 'RERANK', family: 'bge-reranker' },
      { id: 'whisper-large-v3', kind: 'ASR', family: 'whisper' },
      { id: 'kokoro-tts', kind: 'TTS', family: 'kokoro' },
    ];

    const inferOnly = normalizeCatalogModels(raw, ['SMILE', 'ONNX']);
    assert.deepEqual(
      inferOnly.map((m) => ({ id: m.id, kind: m.kind, family: m.family, type: m.type })),
      [
        { id: 'iris_random_forest', kind: 'SMILE', family: 'random-forest', type: 'smile' },
        { id: 'iris_kmeans', kind: 'SMILE', family: 'kmeans', type: 'smile' },
        { id: 'squeezenet', kind: 'ONNX', family: 'squeezenet', type: 'onnx' },
        { id: 'resnet50', kind: 'ONNX', family: null, type: 'onnx' },
      ]
    );

    const all = normalizeCatalogModels(raw, ['SMILE', 'ONNX', 'LLM']);
    assert.equal(all.length, 5);
    assert.equal(all[4].id, 'Qwen/Qwen3-8B');
    assert.equal(all[4].kind, 'LLM');
    assert.equal(all[4].family, 'alibaba/qwen3');
    assert.equal(all[4].type, 'chat');
  });

  it('reconciles mounted models on catalog refresh by pruning removed models and updating metadata', () => {
    const mounted = [
      { id: 'iris', kind: 'SMILE', version: '1', versions: ['1'] },
      { id: 'removed', kind: 'ONNX', version: '1', versions: ['1'] },
      { id: 'resnet', kind: 'ONNX', version: '1', versions: ['1'] },
    ];
    const next = [
      { id: 'resnet', kind: 'ONNX', version: '2', versions: ['1', '2'] },
      { id: 'iris', kind: 'SMILE', version: '3', versions: ['1', '3'] },
      { id: 'new-model', kind: 'SMILE', version: '1', versions: ['1'] },
    ];

    const synced = syncMountedModels(mounted, next);
    assert.deepEqual(synced, [
      { id: 'iris', kind: 'SMILE', version: '3', versions: ['1', '3'] },
      { id: 'resnet', kind: 'ONNX', version: '2', versions: ['1', '2'] },
    ]);
  });
});

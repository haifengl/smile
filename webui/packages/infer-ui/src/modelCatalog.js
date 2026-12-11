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

/**
 * Normalizes a {@code /v1/models} entry's {@code kind} to its canonical
 * uppercase {@code ModelKind} token (e.g. {@code 'SMILE'}, {@code 'ONNX'},
 * {@code 'LLM'}, {@code 'EMBEDDING'}, {@code 'RERANK'}, {@code 'ASR'}, {@code 'TTS'}),
 * or {@code ''} when absent.
 *
 * @param {string | null | undefined} kind
 * @returns {string}
 */
export function modelCategory(kind) {
  return String(kind || '').trim().toUpperCase();
}

/**
 * Maps a {@code /v1/models} entry's {@code kind} to the workbench panel type,
 * or {@code null} when the kind has no panel in {@code InferWorkbench}.
 *
 * @param {string | null | undefined} kind
 * @returns {'chat' | 'onnx' | 'smile' | null}
 */
export function panelType(kind) {
  const category = modelCategory(kind);
  if (category === 'LLM') return 'chat';
  if (category === 'ONNX') return 'onnx';
  if (category === 'SMILE') return 'smile';
  return null;
}

/**
 * Filters and normalizes raw {@code /v1/models} entries strictly against {@code allowedKinds}.
 *
 * @param {Array<object>} data
 * @param {string[]} [allowedKinds] Canonical ModelKind names such as ['SMILE', 'ONNX'] or ['SMILE', 'ONNX', 'LLM']
 * @returns {Array<{id: string, kind: string, family: string|null, type: 'chat'|'onnx'|'smile', version: string|null, versions: string[]}>}
 */
export function normalizeCatalogModels(data, allowedKinds = ['SMILE', 'ONNX']) {
  if (!Array.isArray(data)) return [];
  const allowed = new Set(allowedKinds.map((k) => String(k).trim().toUpperCase()));
  return data
    .filter((m) => {
      if (!m?.id) return false;
      const category = modelCategory(m.kind);
      return allowed.has(category) && panelType(category) !== null;
    })
    .map((m) => {
      const kind = modelCategory(m.kind);
      const family = typeof m.family === 'string' ? m.family.trim() : '';
      return {
        id: m.id,
        kind,
        family: family || null,
        type: panelType(kind),
        version: m.version || null,
        versions: Array.isArray(m.versions) ? m.versions : [],
      };
    });
}

/**
 * Reconciles mounted workbench models against a newly refreshed model catalog:
 * drops models that are no longer loaded and replaces retained entries with
 * fresh metadata while preserving mount order.
 *
 * @param {Array<{id: string}>} mountedModels
 * @param {Array<{id: string}>} nextModels
 * @returns {Array<{id: string}>}
 */
export function syncMountedModels(mountedModels, nextModels) {
  if (!Array.isArray(mountedModels) || !Array.isArray(nextModels)) {
    return [];
  }
  const byId = new Map(nextModels.map((m) => [m.id, m]));
  return mountedModels
    .filter((m) => m?.id && byId.has(m.id))
    .map((m) => byId.get(m.id));
}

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
import React from 'react';
import SmileForm from './SmileForm';
import OnnxForm from './OnnxForm';

export default function InferenceForm({
  model,
  readOnlyOnlineUpdate = false,
  inferenceBase = '/v1',
}) {
  if (!model) {
    return (
      <div className="flex h-full items-center justify-center p-8 text-sm text-ink-muted">
        Select a model for inference…
      </div>
    );
  }
  if (model.type === 'onnx') {
    return (
      <OnnxForm
        modelId={model.id}
        versions={model.versions}
        defaultVersion={model.version}
        inferenceBase={inferenceBase}
      />
    );
  }
  return (
    <SmileForm
      modelId={model.id}
      versions={model.versions}
      defaultVersion={model.version}
      readOnlyOnlineUpdate={readOnlyOnlineUpdate}
      inferenceBase={inferenceBase}
    />
  );
}

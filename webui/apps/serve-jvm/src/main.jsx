/*
 * Copyright (c) 2010-2026 Haifeng Li. All rights reserved.
 *
 * SMILE Serve is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 */
import React from 'react';
import { createRoot } from 'react-dom/client';
import { AppHeader } from '@smile/ui';
import { InferWorkbench } from '@smile/infer-ui';
import './index.css';

function App() {
  return (
    <div className="flex h-dvh flex-col overflow-hidden bg-surface-base text-ink">
      <AppHeader productBadge="Serve" />
      <InferWorkbench allowedKinds={['SMILE', 'ONNX', 'LLM']} statelessChat={true} />
    </div>
  );
}

createRoot(document.getElementById('root')).render(
  <React.StrictMode>
    <App />
  </React.StrictMode>
);

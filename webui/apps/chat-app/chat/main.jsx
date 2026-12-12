/*
 * Copyright (c) 2010-2026 Haifeng Li. All rights reserved.
 *
 * SMILE Serve is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 */
import React, { useEffect, useState } from 'react';
import { createRoot } from 'react-dom/client';
import { AppHeader, usePortalShell } from '@smile/ui';
import { ChatWorkbench } from '@smile/chat-ui';
import '../src/index.css';

function ChatPage() {
  const portalShell = usePortalShell();
  const [hasInferModels, setHasInferModels] = useState(false);

  useEffect(() => {
    if (!portalShell.loaded || portalShell.clusterMode) return undefined;
    let cancelled = false;
    fetch('/v1/models', { credentials: 'include' })
      .then((res) => (res.ok ? res.json() : { data: [] }))
      .catch(() => ({ data: [] }))
      .then((catalog) => {
        if (cancelled) return;
        const data = Array.isArray(catalog?.data) ? catalog.data : [];
        const hasPredictive = data.some((m) => {
          if (!m?.id) return false;
          const k = String(m.kind || '').trim().toUpperCase();
          return k === 'SMILE' || k === 'ONNX';
        });
        setHasInferModels(hasPredictive);
      });
    return () => {
      cancelled = true;
    };
  }, [portalShell.loaded, portalShell.clusterMode]);

  const localTabs = hasInferModels
    ? [
        { id: 'chat', label: 'Chat', href: '/chat/' },
        { id: 'infer', label: 'Infer', href: '/infer/' },
      ]
    : [{ id: 'chat', label: 'Chat', href: '/chat/' }];

  return (
    <div className="flex h-dvh flex-col overflow-hidden bg-surface-base text-ink">
      <AppHeader
        productBadge="Serve"
        tabs={localTabs}
        activeTab="chat"
        portalShell={portalShell}
      />
      <ChatWorkbench
        inferenceBase={portalShell.loaded ? (portalShell.inferenceBase || '/v1') : null}
      />
    </div>
  );
}

createRoot(document.getElementById('root')).render(
  <React.StrictMode>
    <ChatPage />
  </React.StrictMode>
);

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
import { AppHeader, usePortalShell } from '@smile/ui';
import { InferWorkbench } from '@smile/infer-ui';
import { AuthProvider, SsoSignInGate, useAuth } from '@smile/chat-ui';
import '../src/index.css';

function InferPageInner() {
  const portalShell = usePortalShell();
  const {
    loggedIn,
    loading: authLoading,
    ssoRequired,
    oidcLabel,
    authError,
    loginWithOidc,
  } = useAuth();

  const blockedBySso = Boolean(!authLoading && (authError || (ssoRequired && !loggedIn)));

  const localTabs = [
    { id: 'chat', label: 'Chat', href: '/chat/' },
    { id: 'infer', label: 'Infer', href: '/infer/' },
  ];

  return (
    <div className="flex h-dvh flex-col overflow-hidden bg-surface-base text-ink">
      <AppHeader
        productBadge="Serve"
        tabs={localTabs}
        activeTab="infer"
        portalShell={portalShell}
      />
      {blockedBySso ? (
        <SsoSignInGate
          label={oidcLabel || 'SSO'}
          error={authError}
          onSignIn={() => loginWithOidc({ returnTo: '/infer/' })}
        />
      ) : (
        <InferWorkbench
          allowedKinds={['SMILE', 'ONNX']}
          statelessChat={false}
          readOnlyOnlineUpdate={portalShell.readOnlyOnlineUpdate}
          inferenceBase={portalShell.loaded ? (portalShell.inferenceBase || '/v1') : null}
        />
      )}
    </div>
  );
}

createRoot(document.getElementById('root')).render(
  <React.StrictMode>
    <AuthProvider>
      <InferPageInner />
    </AuthProvider>
  </React.StrictMode>
);

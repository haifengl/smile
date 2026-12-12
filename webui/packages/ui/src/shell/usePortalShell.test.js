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
import path from 'node:path';
import { after, before, describe, it } from 'node:test';
import { fileURLToPath } from 'node:url';
import React from 'react';
import { renderToStaticMarkup } from 'react-dom/server';
import react from '@vitejs/plugin-react';
import { createServer } from 'vite';
import {
  DEFAULT_SHELL,
  normalizeInferenceBase,
  normalizePortalShell,
} from './usePortalShell.js';

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const WEBUI_ROOT = path.resolve(__dirname, '../../../..');

const CANONICAL_PORTAL_SHELL = {
  clusterMode: true,
  brand: {
    name: 'SMILE',
    product: 'Cluster',
    logoUrl: '/chat/smile.png',
  },
  api: {
    inferenceBase: '/api/v1/portal/v1/',
    conversationsBase: '/api/v1/conversations',
    mediaBase: '/api/v1/media',
  },
  features: {
    kirinAgent: true,
    onlineModelUpdate: false,
    attachments: true,
  },
  nav: [
    { id: 'chat', label: 'Chat', href: '/chat/', icon: 'message-square', enabled: true },
    { id: 'infer', label: 'Infer', href: '/infer/', icon: 'flask-conical', enabled: true },
    { id: 'models', label: 'Models', href: '/models/', icon: 'box', enabled: true },
    { id: 'agents', label: 'Agents', href: '/agents/', icon: 'bot', enabled: false },
    { id: 'skills', label: 'Skills', href: '/skills/', icon: 'sparkles', enabled: false },
  ],
  auth: {
    mode: 'oidc',
    loggedIn: true,
    ssoRequired: true,
    logoutUrl: '/logout',
    user: {
      subject: 'alice-sub',
      email: 'alice@example.com',
      displayName: 'Alice Chen',
      roles: ['smile-admin'],
      isAdmin: true,
      canMutateCatalog: true,
    },
  },
};

describe('normalizePortalShell & normalizeInferenceBase', () => {
  it('parses canonical nested /api/v1/portal/shell JSON into render-safe primitives', () => {
    const shell = normalizePortalShell(CANONICAL_PORTAL_SHELL);

    assert.equal(shell.loaded, true);
    assert.equal(shell.clusterMode, true);
    assert.equal(shell.brandName, 'SMILE');
    assert.equal(shell.brandBadge, 'Cluster');
    assert.equal(typeof shell.brandBadge, 'string');
    assert.equal(shell.logoUrl, '/chat/smile.png');
    assert.equal(shell.inferenceBase, '/api/v1/portal/v1');
    assert.equal(shell.readOnlyOnlineUpdate, true);
    assert.equal(shell.logoutUrl, '/logout');

    assert.deepEqual(
      shell.tabs.map((t) => ({ id: t.id, label: t.label, href: t.href })),
      [
        { id: 'chat', label: 'Chat', href: '/chat/' },
        { id: 'infer', label: 'Infer', href: '/infer/' },
        { id: 'models', label: 'Models', href: '/models/' },
      ]
    );

    assert.equal(shell.user.subject, 'alice-sub');
    assert.equal(shell.user.email, 'alice@example.com');
    assert.equal(shell.user.displayName, 'Alice Chen');
    assert.equal(shell.user.display_name, 'Alice Chen');
    assert.equal(shell.user.isAdmin, true);
    assert.equal(shell.user.admin, true);
  });

  it('supports legacy flat portal shell payloads safely', () => {
    const shell = normalizePortalShell({
      brandBadge: 'Enterprise',
      tabs: [
        { id: 'chat', label: 'Chat', href: '/chat/' },
        { id: 'hidden', label: 'Hidden', href: '/hidden/', enabled: false },
      ],
      readOnlyOnlineUpdate: false,
      inferenceBase: '/custom/v1',
      user: {
        subject: 'bob',
        display_name: 'Bob Builder',
        admin: false,
      },
      logoutUrl: '/signout',
    });

    assert.equal(shell.clusterMode, true);
    assert.equal(shell.brandBadge, 'Enterprise');
    assert.equal(shell.inferenceBase, '/custom/v1');
    assert.equal(shell.readOnlyOnlineUpdate, false);
    assert.equal(shell.logoutUrl, '/signout');
    assert.deepEqual(
      shell.tabs.map((t) => t.id),
      ['chat']
    );
    assert.equal(shell.user.displayName, 'Bob Builder');
    assert.equal(shell.user.isAdmin, false);
  });

  it('falls back to standalone defaults on null or invalid responses', () => {
    const shell = normalizePortalShell(null);
    assert.deepEqual(shell, { ...DEFAULT_SHELL, loaded: true });
    assert.equal(normalizeInferenceBase(null), '/v1');
    assert.equal(normalizeInferenceBase('  '), '/v1');
    assert.equal(normalizeInferenceBase('/api/v1/portal/v1///'), '/api/v1/portal/v1');
  });
});

describe('AppHeader SSR rendering with portal shell payloads', () => {
  let viteServer;
  let AppHeader;

  before(async () => {
    viteServer = await createServer({
      root: WEBUI_ROOT,
      configFile: false,
      plugins: [react()],
      server: { middlewareMode: true },
      appType: 'custom',
      logLevel: 'silent',
    });
    const mod = await viteServer.ssrLoadModule(path.resolve(__dirname, 'AppHeader.jsx'));
    AppHeader = mod.default;
  });

  after(async () => {
    if (viteServer) {
      await viteServer.close();
    }
  });

  it('renders normalized nested portal shell without crashing and omits disabled nav items', () => {
    const shell = normalizePortalShell(CANONICAL_PORTAL_SHELL);
    const html = renderToStaticMarkup(
      React.createElement(AppHeader, {
        productBadge: 'Serve',
        activeTab: 'chat',
        portalShell: shell,
      })
    );

    assert.match(html, />SMILE<\/span>/);
    assert.match(html, />Cluster<\/span>/);
    assert.match(html, /src="\/chat\/smile\.png"/);
    assert.match(html, /href="\/chat\/"[^>]*aria-current="page"/);
    assert.match(html, /href="\/infer\/"/);
    assert.match(html, /href="\/models\/"/);
    assert.doesNotMatch(html, /href="\/agents\/"/);
    assert.doesNotMatch(html, /href="\/skills\/"/);
    assert.match(html, /Alice Chen/);
    assert.match(html, />Admin<\/span>/);
    assert.match(html, /href="\/logout"/);
  });

  it('defends against unnormalized object brand payloads without throwing React child errors', () => {
    const html = renderToStaticMarkup(
      React.createElement(AppHeader, {
        productBadge: 'Serve',
        activeTab: 'infer',
        portalShell: {
          clusterMode: true,
          brand: { name: 'SMILE', product: 'Cluster' },
          brandBadge: { name: 'SMILE', product: 'Cluster' },
          tabs: [
            { id: 'chat', label: 'Chat', href: '/chat/', enabled: true },
            { id: 'agents', label: 'Agents', href: '/agents/', enabled: false },
          ],
        },
      })
    );

    assert.match(html, />Cluster<\/span>/);
    assert.doesNotMatch(html, /\[object Object\]/);
    assert.doesNotMatch(html, /href="\/agents\/"/);
  });

  it('renders standalone productBadge and local tabs when not in cluster mode', () => {
    const html = renderToStaticMarkup(
      React.createElement(AppHeader, {
        productBadge: 'Serve',
        activeTab: 'chat',
        tabs: [{ id: 'chat', label: 'Chat', href: '/chat/' }],
        portalShell: normalizePortalShell(null),
      })
    );

    assert.match(html, />Serve<\/span>/);
    assert.match(html, /src="\/smile\.png"/);
    assert.match(html, /href="\/chat\/"/);
    assert.doesNotMatch(html, /href="\/logout"/);
  });
});

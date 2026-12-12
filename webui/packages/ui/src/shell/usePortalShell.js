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
import { useEffect, useState } from 'react';

export const DEFAULT_SHELL = {
  loaded: false,
  clusterMode: false,
  brandName: 'SMILE',
  brandBadge: 'Serve',
  logoUrl: '/smile.png',
  tabs: null,
  inferenceBase: '/v1',
  readOnlyOnlineUpdate: false,
  user: null,
  logoutUrl: null,
};

function nonEmptyString(value) {
  return typeof value === 'string' && value.trim().length > 0 ? value.trim() : null;
}

/**
 * Normalizes an inference API base path (stripping trailing slashes) with safe {@code '/v1'} default.
 *
 * @param {unknown} value
 * @returns {string}
 */
export function normalizeInferenceBase(value) {
  const raw = nonEmptyString(value);
  if (!raw) return '/v1';
  const stripped = raw.replace(/\/+$/, '');
  return stripped || '/v1';
}

function normalizeNavItems(items) {
  if (!Array.isArray(items)) return null;
  return items
    .filter(
      (item) =>
        item &&
        typeof item === 'object' &&
        item.enabled !== false &&
        nonEmptyString(item.id) &&
        nonEmptyString(item.label) &&
        nonEmptyString(item.href)
    )
    .map((item) => ({
      id: item.id.trim(),
      label: item.label.trim(),
      href: item.href.trim(),
      ...(nonEmptyString(item.icon) ? { icon: item.icon.trim() } : {}),
    }));
}

function normalizeUser(rawUser) {
  if (!rawUser || typeof rawUser !== 'object') return null;
  const subject = nonEmptyString(rawUser.subject) || '';
  const email = nonEmptyString(rawUser.email);
  const displayName =
    nonEmptyString(rawUser.displayName) ||
    nonEmptyString(rawUser.display_name) ||
    email ||
    subject;
  const isAdmin = Boolean(rawUser.isAdmin ?? rawUser.admin);
  return {
    ...rawUser,
    subject,
    ...(email ? { email } : {}),
    displayName,
    display_name: displayName,
    isAdmin,
    admin: isAdmin,
  };
}

/**
 * Normalizes a {@code GET /api/v1/portal/shell} response payload into a flat,
 * render-safe shell descriptor. Supports both the canonical nested schema
 * ({@code brand}, {@code nav}, {@code api}, {@code features}, {@code auth})
 * and legacy flat fields while guaranteeing primitive strings for JSX rendering.
 *
 * @param {unknown} data
 */
export function normalizePortalShell(data) {
  if (!data || typeof data !== 'object') {
    return { ...DEFAULT_SHELL, loaded: true };
  }

  const brandObj = data.brand && typeof data.brand === 'object' ? data.brand : null;
  const apiObj = data.api && typeof data.api === 'object' ? data.api : null;
  const featuresObj = data.features && typeof data.features === 'object' ? data.features : null;
  const authObj = data.auth && typeof data.auth === 'object' ? data.auth : null;

  const clusterMode = data.clusterMode !== false;
  const brandName = nonEmptyString(brandObj?.name) || nonEmptyString(data.brandName) || 'SMILE';
  const brandBadge =
    nonEmptyString(data.brandBadge) ||
    nonEmptyString(brandObj?.product) ||
    nonEmptyString(data.brand) ||
    (clusterMode ? 'Cluster' : 'Serve');
  const logoUrl = nonEmptyString(brandObj?.logoUrl) || nonEmptyString(data.logoUrl) || '/smile.png';

  const rawNav = Array.isArray(data.nav)
    ? data.nav
    : (Array.isArray(data.tabs) ? data.tabs : null);
  const tabs = normalizeNavItems(rawNav);

  const inferenceBase = normalizeInferenceBase(apiObj?.inferenceBase ?? data.inferenceBase);

  let readOnlyOnlineUpdate;
  if (typeof featuresObj?.onlineModelUpdate === 'boolean') {
    readOnlyOnlineUpdate = !featuresObj.onlineModelUpdate;
  } else if (typeof data.readOnlyOnlineUpdate === 'boolean') {
    readOnlyOnlineUpdate = data.readOnlyOnlineUpdate;
  } else {
    readOnlyOnlineUpdate = clusterMode;
  }

  const user = normalizeUser(authObj?.user ?? data.user);
  const logoutUrl = nonEmptyString(authObj?.logoutUrl) || nonEmptyString(data.logoutUrl) || '/logout';

  return {
    loaded: true,
    clusterMode,
    brandName,
    brandBadge,
    logoUrl,
    tabs,
    inferenceBase,
    readOnlyOnlineUpdate,
    user,
    logoutUrl,
  };
}

/**
 * Queries optional portal metadata from {@code GET /api/v1/portal/shell}.
 * Returns standalone defaults silently on 404 or network failure so
 * open-source {@code smile-chat} and {@code smile-serve} operate without any
 * portal plugin installed.
 *
 * @param {{ enabled?: boolean }} [options]
 */
export function usePortalShell({ enabled = true } = {}) {
  const [shell, setShell] = useState(DEFAULT_SHELL);

  useEffect(() => {
    if (!enabled) {
      setShell({ ...DEFAULT_SHELL, loaded: true });
      return undefined;
    }
    let cancelled = false;
    fetch('/api/v1/portal/shell', { credentials: 'include' })
      .then((res) => (res.ok ? res.json() : null))
      .catch(() => null)
      .then((data) => {
        if (cancelled) return;
        setShell(normalizePortalShell(data));
      });
    return () => {
      cancelled = true;
    };
  }, [enabled]);

  return shell;
}

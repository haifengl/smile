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

const DEFAULT_SHELL = {
  loaded: false,
  clusterMode: false,
  brandBadge: 'Serve',
  tabs: null,
  readOnlyOnlineUpdate: false,
  user: null,
  logoutUrl: null,
};

/**
 * Queries optional Cluster Portal metadata from {@code GET /api/v1/portal/shell}.
 * Returns standalone/Local AI defaults silently on 404 or network failure so
 * open-source {@code smile-chat} and {@code smile-serve} operate without any
 * cluster plugin installed.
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
        if (data && typeof data === 'object') {
          setShell({
            loaded: true,
            clusterMode: true,
            brandBadge: data.brandBadge || data.brand || 'Cluster',
            tabs: Array.isArray(data.tabs) ? data.tabs : null,
            readOnlyOnlineUpdate: data.readOnlyOnlineUpdate !== false,
            user: data.user || null,
            logoutUrl: data.logoutUrl || '/logout',
          });
        } else {
          setShell({ ...DEFAULT_SHELL, loaded: true });
        }
      });
    return () => {
      cancelled = true;
    };
  }, [enabled]);

  return shell;
}

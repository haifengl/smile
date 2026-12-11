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
import { useCallback, useEffect, useState } from 'react';

function readInitial(storageKey, defaultExpanded) {
  if (!storageKey) return defaultExpanded;
  try {
    const raw = localStorage.getItem(storageKey);
    if (raw === 'true') return true;
    if (raw === 'false') return false;
  } catch {
    /* ignore storage errors */
  }
  return defaultExpanded;
}

export function useCollapsibleSidebar(storageKey, defaultExpanded = true) {
  const [expanded, setExpanded] = useState(() => readInitial(storageKey, defaultExpanded));

  useEffect(() => {
    if (!storageKey) return;
    try {
      localStorage.setItem(storageKey, String(expanded));
    } catch {
      /* ignore */
    }
  }, [storageKey, expanded]);

  const toggle = useCallback(() => setExpanded((v) => !v), []);
  const expand = useCallback(() => setExpanded(true), []);
  const collapse = useCallback(() => setExpanded(false), []);

  return { expanded, setExpanded, toggle, expand, collapse };
}

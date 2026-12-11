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
import { ChevronLeft, ChevronRight } from 'lucide-react';
import { useCollapsibleSidebar } from './useCollapsibleSidebar';

export default function CollapsiblePanel({
  side = 'left',
  storageKey,
  defaultExpanded = true,
  width = 280,
  ariaLabel = 'Sidebar',
  className = '',
  children,
}) {
  const { expanded, toggle } = useCollapsibleSidebar(storageKey, defaultExpanded);
  const isLeft = side === 'left';

  const ChevronIcon = expanded
    ? (isLeft ? ChevronLeft : ChevronRight)
    : (isLeft ? ChevronRight : ChevronLeft);

  return (
    <aside
      aria-label={ariaLabel}
      style={{ width: expanded ? `${width}px` : '40px' }}
      className={`relative hidden md:flex shrink-0 flex-col bg-surface-elevated transition-[width] duration-200 ease-out ${
        isLeft ? 'border-r border-line' : 'border-l border-line'
      } ${className}`.trim()}
    >
      <button
        type="button"
        onClick={toggle}
        title={expanded ? `Collapse ${ariaLabel}` : `Expand ${ariaLabel}`}
        aria-label={expanded ? `Collapse ${ariaLabel}` : `Expand ${ariaLabel}`}
        aria-expanded={expanded}
        className={`absolute top-2.5 z-20 flex h-7 w-7 items-center justify-center rounded-md border border-line bg-surface-elevated text-ink-muted hover:border-accent hover:text-accent transition-colors cursor-pointer ${
          expanded ? (isLeft ? 'right-2' : 'left-2') : 'left-1.5'
        }`}
      >
        <ChevronIcon size={15} />
      </button>

      <div
        className={`flex min-h-0 flex-1 flex-col overflow-hidden transition-opacity duration-150 ${
          expanded ? 'opacity-100' : 'pointer-events-none opacity-0'
        }`}
        aria-hidden={!expanded}
      >
        {children}
      </div>
    </aside>
  );
}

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
import React, { useState } from 'react';
import { LogOut, Menu, X } from 'lucide-react';
import ThemeToggle from '../theme/ThemeToggle';

const DEFAULT_CLUSTER_TABS = [
  { id: 'chat', label: 'Chat', href: '/chat/' },
  { id: 'infer', label: 'Infer', href: '/infer/' },
  { id: 'models', label: 'Models', href: '/models/' },
  { id: 'agents', label: 'Agents', href: '/agents/' },
  { id: 'skills', label: 'Skills', href: '/skills/' },
];

/**
 * Unified 56px sticky application header shared across standalone {@code smile-serve},
 * Local AI {@code smile-chat}, and SMILE Serve Cluster Portal.
 */
export default function AppHeader({
  productBadge = 'Serve',
  tagline = 'Statistical Machine Intelligence & Learning Engine',
  tabs = [],
  activeTab = '',
  portalShell = null,
  leftSlot = null,
  rightSlot = null,
}) {
  const [mobileMenuOpen, setMobileMenuOpen] = useState(false);

  const rawBadge = portalShell?.clusterMode
    ? (typeof portalShell.brandBadge === 'string'
        ? portalShell.brandBadge
        : (typeof portalShell.brand?.product === 'string' ? portalShell.brand.product : 'Cluster'))
    : productBadge;
  const badgeText = typeof rawBadge === 'string' && rawBadge.trim() ? rawBadge.trim() : 'Serve';

  const brandName =
    portalShell?.clusterMode && typeof portalShell.brandName === 'string' && portalShell.brandName.trim()
      ? portalShell.brandName.trim()
      : 'SMILE';

  const logoSrc =
    portalShell?.clusterMode && typeof portalShell.logoUrl === 'string' && portalShell.logoUrl.trim()
      ? portalShell.logoUrl.trim()
      : '/smile.png';

  const rawTabs = portalShell?.clusterMode
    ? (Array.isArray(portalShell.tabs) ? portalShell.tabs : DEFAULT_CLUSTER_TABS)
    : tabs;
  const resolvedTabs = Array.isArray(rawTabs)
    ? rawTabs.filter((tab) => tab && typeof tab === 'object' && tab.enabled !== false)
    : [];

  const portalUser = portalShell?.user;
  const portalUserLabel = portalUser
    ? (portalUser.displayName || portalUser.display_name || portalUser.email || portalUser.subject)
    : '';
  const portalUserIsAdmin = Boolean(portalUser?.isAdmin ?? portalUser?.admin);

  return (
    <>
      <header className="sticky top-0 z-40 flex h-14 shrink-0 items-center justify-between gap-3 border-b border-line bg-surface-header px-3 sm:px-5 backdrop-blur-md">
        <div className="flex min-w-0 items-center gap-2.5 sm:gap-3">
          {leftSlot}
          <a
            href={resolvedTabs.length > 0 ? (resolvedTabs[0]?.href || '/') : '/'}
            className="flex items-center gap-2 text-ink no-underline hover:text-ink"
          >
            <img
              src={logoSrc}
              alt={brandName}
              width="28"
              height="28"
              className="h-7 w-7 shrink-0 rounded-md object-contain"
            />
            <span className="text-base font-bold tracking-[-0.04em] text-ink">{brandName}</span>
            <span className="rounded-full bg-accent-soft px-2 py-0.5 text-[11px] font-bold uppercase tracking-[0.06em] text-accent">
              {badgeText}
            </span>
          </a>

          {resolvedTabs.length === 0 && tagline ? (
            <span className="hidden lg:inline-block truncate border-l border-line pl-3 text-xs text-ink-muted">
              {tagline}
            </span>
          ) : null}

          {resolvedTabs.length > 0 ? (
            <nav aria-label="Primary surfaces" className="hidden md:flex items-center gap-1 ml-2">
              {resolvedTabs.map((tab) => {
                const isActive = tab.id === activeTab;
                return (
                  <a
                    key={tab.id}
                    href={tab.href}
                    aria-current={isActive ? 'page' : undefined}
                    className={`rounded-lg px-3 py-1.5 text-sm font-medium transition-colors no-underline ${
                      isActive
                        ? 'bg-accent-soft text-accent font-semibold'
                        : 'text-ink-muted hover:bg-surface-muted hover:text-ink'
                    }`}
                  >
                    {tab.label}
                  </a>
                );
              })}
            </nav>
          ) : null}
        </div>

        <div className="flex items-center gap-2">
          {rightSlot}

          {portalShell?.clusterMode && portalUser ? (
            <div className="hidden sm:flex items-center gap-2 rounded-lg border border-line bg-surface-elevated px-2.5 py-1 text-xs">
              <span className="max-w-[140px] truncate font-medium text-ink">
                {portalUserLabel}
              </span>
              {portalUserIsAdmin ? (
                <span className="rounded-full bg-accent-soft px-1.5 py-0.5 text-[10px] font-bold uppercase tracking-wider text-accent">
                  Admin
                </span>
              ) : null}
              {portalShell.logoutUrl ? (
                <a
                  href={portalShell.logoutUrl}
                  title="Sign out"
                  aria-label="Sign out"
                  className="text-ink-muted hover:text-danger transition-colors"
                >
                  <LogOut size={14} />
                </a>
              ) : null}
            </div>
          ) : null}

          <ThemeToggle />

          {resolvedTabs.length > 0 ? (
            <button
              type="button"
              className="smile-icon-btn md:hidden"
              onClick={() => setMobileMenuOpen((v) => !v)}
              aria-label={mobileMenuOpen ? 'Close navigation menu' : 'Open navigation menu'}
              aria-expanded={mobileMenuOpen}
            >
              {mobileMenuOpen ? <X size={18} /> : <Menu size={18} />}
            </button>
          ) : null}
        </div>
      </header>

      {mobileMenuOpen && resolvedTabs.length > 0 ? (
        <div
          className="fixed inset-0 z-50 md:hidden"
          role="dialog"
          aria-modal="true"
          aria-label="Navigation"
        >
          <div
            className="absolute inset-0 bg-black/45 backdrop-blur-xs"
            onClick={() => setMobileMenuOpen(false)}
          />
          <div className="absolute right-0 top-0 bottom-0 flex w-64 max-w-[80vw] flex-col border-l border-line bg-surface-elevated p-4 shadow-2xl">
            <div className="mb-4 flex items-center justify-between">
              <span className="text-sm font-bold text-ink">Navigation</span>
              <button
                type="button"
                className="smile-icon-btn"
                onClick={() => setMobileMenuOpen(false)}
                aria-label="Close navigation menu"
              >
                <X size={16} />
              </button>
            </div>
            <nav className="flex flex-col gap-1">
              {resolvedTabs.map((tab) => {
                const isActive = tab.id === activeTab;
                return (
                  <a
                    key={tab.id}
                    href={tab.href}
                    onClick={() => setMobileMenuOpen(false)}
                    aria-current={isActive ? 'page' : undefined}
                    className={`rounded-lg px-3 py-2.5 text-sm font-medium no-underline transition-colors ${
                      isActive
                        ? 'bg-accent-soft text-accent font-semibold'
                        : 'text-ink hover:bg-surface-muted'
                    }`}
                  >
                    {tab.label}
                  </a>
                );
              })}
            </nav>
            {portalShell?.clusterMode && portalShell.logoutUrl ? (
              <div className="mt-auto border-t border-line pt-3">
                <a
                  href={portalShell.logoutUrl}
                  className="flex items-center gap-2 rounded-lg px-3 py-2 text-sm text-danger hover:bg-danger-soft no-underline"
                >
                  <LogOut size={15} />
                  <span>Sign out</span>
                </a>
              </div>
            ) : null}
          </div>
        </div>
      ) : null}
    </>
  );
}

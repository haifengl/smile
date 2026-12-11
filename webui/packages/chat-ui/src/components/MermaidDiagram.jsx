/*
 * Copyright (c) 2010-2026 Haifeng Li. All rights reserved.
 *
 * SMILE Serve is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 */
import React, { memo, useCallback, useEffect, useId, useRef, useState } from 'react';
import { Download } from 'lucide-react';
import mermaid from 'mermaid';
import { useTheme } from '@smile/ui';
import { downloadMermaidDiagram } from '../mermaidExport';

let initializedTheme = null;
const svgCache = new Map();

const DOWNLOAD_FORMATS = [
  { id: 'svg', label: 'SVG' },
  { id: 'png', label: 'PNG' },
  { id: 'pdf', label: 'PDF' },
];

function ensureMermaid(mermaidTheme) {
  if (initializedTheme === mermaidTheme) return;
  mermaid.initialize({
    startOnLoad: false,
    securityLevel: 'strict',
    theme: mermaidTheme,
    fontFamily: '"IBM Plex Sans", ui-sans-serif, system-ui, sans-serif',
    suppressErrorRendering: true,
  });
  initializedTheme = mermaidTheme;
}

async function canParse(source) {
  try {
    const result = await mermaid.parse(source, { suppressErrors: true });
    return result !== false;
  } catch {
    return false;
  }
}

function MermaidDownloadMenu({ svg, diagramElement, onClose }) {
  const menuRef = useRef(null);
  const [busy, setBusy] = useState(false);
  const [exportError, setExportError] = useState('');

  useEffect(() => {
    const onKey = (e) => {
      if (e.key === 'Escape') onClose();
    };
    const onPointer = (e) => {
      if (menuRef.current && !menuRef.current.contains(e.target)) onClose();
    };
    document.addEventListener('keydown', onKey);
    document.addEventListener('mousedown', onPointer);
    return () => {
      document.removeEventListener('keydown', onKey);
      document.removeEventListener('mousedown', onPointer);
    };
  }, [onClose]);

  const onDownload = async (format) => {
    if (busy) return;
    setBusy(true);
    setExportError('');
    try {
      await downloadMermaidDiagram(svg, format, 'mermaid-diagram', diagramElement);
      onClose();
    } catch (err) {
      setExportError(err?.message || 'Download failed');
    } finally {
      setBusy(false);
    }
  };

  return (
    <div
      ref={menuRef}
      role="menu"
      aria-label="Download diagram"
      className="absolute right-0 top-9 z-20 flex min-w-[140px] flex-col rounded-xl border border-line bg-surface-elevated p-1 shadow-lg"
    >
      {DOWNLOAD_FORMATS.map((fmt) => (
        <button
          key={fmt.id}
          type="button"
          role="menuitem"
          disabled={busy}
          onClick={() => onDownload(fmt.id)}
          className="rounded-lg px-3 py-1.5 text-left text-xs font-medium text-ink hover:bg-surface-muted cursor-pointer disabled:opacity-50"
        >
          Download {fmt.label}
        </button>
      ))}
      {exportError ? (
        <div className="px-3 py-1 text-[11px] text-danger">{exportError}</div>
      ) : null}
    </div>
  );
}

function MermaidDiagram({ chart, streaming = false }) {
  const { isDark } = useTheme();
  const mermaidTheme = isDark ? 'dark' : 'neutral';
  const reactId = useId().replace(/:/g, '');
  const source = (chart ?? '').trim();
  const cacheKey = source ? `${mermaidTheme}:${source}` : '';
  const lockedKeyRef = useRef('');
  const [svg, setSvg] = useState(() => (cacheKey ? svgCache.get(cacheKey) ?? '' : ''));
  const [error, setError] = useState('');
  const [pending, setPending] = useState(false);
  const [menuOpen, setMenuOpen] = useState(false);
  const renderGen = useRef(0);
  const diagramRef = useRef(null);
  const closeMenu = useCallback(() => setMenuOpen(false), []);

  useEffect(() => {
    if (!source) {
      lockedKeyRef.current = '';
      setSvg('');
      setError('');
      setPending(false);
      return undefined;
    }

    const cached = svgCache.get(cacheKey);
    if (cached) {
      lockedKeyRef.current = cacheKey;
      setSvg(cached);
      setError('');
      setPending(false);
      return undefined;
    }
    if (lockedKeyRef.current === cacheKey) return undefined;

    ensureMermaid(mermaidTheme);
    const gen = ++renderGen.current;
    let cancelled = false;

    ;(async () => {
      if (streaming) {
        const ok = await canParse(source);
        if (cancelled || gen !== renderGen.current) return;
        if (!ok) {
          setSvg('');
          setError('');
          setPending(true);
          return;
        }
      }

      ensureMermaid(mermaidTheme);
      const renderId = `mermaid-${reactId}-${gen}`;
      try {
        const { svg: rendered } = await mermaid.render(renderId, source);
        if (cancelled || gen !== renderGen.current) return;
        svgCache.set(cacheKey, rendered);
        lockedKeyRef.current = cacheKey;
        setSvg(rendered);
        setError('');
        setPending(false);
      } catch (err) {
        if (cancelled || gen !== renderGen.current) return;
        setSvg('');
        setPending(false);
        if (streaming) {
          setError('');
          setPending(true);
        } else {
          setError(err?.message || 'Failed to render Mermaid diagram');
        }
      }
    })();

    return () => {
      cancelled = true;
    };
  }, [source, cacheKey, mermaidTheme, reactId, streaming]);

  if (pending || (streaming && !svg && !error)) {
    return (
      <div className="my-2 rounded-xl border border-line bg-surface-code p-3" data-mermaid="">
        <div className="mb-1.5 text-xs text-ink-muted">Waiting for complete diagram…</div>
        <pre className="m-0 overflow-x-auto font-mono text-xs text-ink-muted">{chart}</pre>
      </div>
    );
  }

  if (error) {
    return (
      <div className="my-2 rounded-xl border border-danger/30 bg-danger-soft p-3" data-mermaid="">
        <div className="mb-1.5 text-xs font-medium text-danger" role="alert">
          Mermaid diagram error: {error}
        </div>
        <pre className="m-0 overflow-x-auto font-mono text-xs text-ink">{chart}</pre>
      </div>
    );
  }

  if (!svg) {
    return (
      <div className="my-2 rounded-xl border border-line bg-surface-code p-3 text-xs text-ink-muted" data-mermaid="">
        Rendering diagram…
      </div>
    );
  }

  return (
    <div
      className="relative my-2 rounded-xl border border-line bg-surface-elevated p-4 overflow-x-auto"
      data-mermaid=""
    >
      <div className="absolute right-2.5 top-2.5 z-10">
        <button
          type="button"
          title="Download diagram"
          aria-label="Download diagram"
          aria-haspopup="menu"
          aria-expanded={menuOpen}
          onClick={() => setMenuOpen((open) => !open)}
          className="flex h-7 w-7 items-center justify-center rounded-lg border border-line bg-surface-elevated text-ink-muted hover:border-accent hover:text-accent cursor-pointer"
        >
          <Download size={14} />
        </button>
        {menuOpen ? (
          <MermaidDownloadMenu svg={svg} diagramElement={diagramRef.current} onClose={closeMenu} />
        ) : null}
      </div>
      <div ref={diagramRef} className="[&_svg]:max-w-full" dangerouslySetInnerHTML={{ __html: svg }} />
    </div>
  );
}

export default memo(MermaidDiagram);

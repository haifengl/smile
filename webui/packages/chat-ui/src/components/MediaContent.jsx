/*
 * Copyright (c) 2010-2026 Haifeng Li. All rights reserved.
 *
 * SMILE Serve is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 */
import React, { useCallback, useEffect, useState } from 'react';
import { createPortal } from 'react-dom';
import { Download, X } from 'lucide-react';
import { downloadMedia, isInternalMediaUrl } from '../mediaUtils';
import FileTypeIcon from './FileTypeIcon';

function ImageLightbox({ url, name, onClose }) {
  useEffect(() => {
    const onKey = (e) => {
      if (e.key === 'Escape') onClose();
    };
    document.addEventListener('keydown', onKey);
    const prev = document.body.style.overflow;
    document.body.style.overflow = 'hidden';
    return () => {
      document.removeEventListener('keydown', onKey);
      document.body.style.overflow = prev;
    };
  }, [onClose]);

  return createPortal(
    <div
      className="fixed inset-0 z-50 flex items-center justify-center bg-black/75 p-4 backdrop-blur-xs"
      role="dialog"
      aria-modal="true"
      aria-label={name || 'Full size image'}
      onClick={onClose}
    >
      <div
        className="relative max-h-[90vh] max-w-[92vw]"
        onClick={(e) => e.stopPropagation()}
      >
        <button
          type="button"
          onClick={onClose}
          aria-label="Close"
          className="absolute -right-2 -top-2 flex h-8 w-8 items-center justify-center rounded-full border border-line bg-surface-elevated text-ink shadow-lg cursor-pointer"
        >
          <X size={16} />
        </button>
        <img
          src={url}
          alt={name || ''}
          className="max-h-[86vh] max-w-[88vw] rounded-xl object-contain shadow-2xl"
        />
      </div>
    </div>,
    document.body
  );
}

function TextLightbox({ name, body, loading, error, onClose }) {
  useEffect(() => {
    const onKey = (e) => {
      if (e.key === 'Escape') onClose();
    };
    document.addEventListener('keydown', onKey);
    const prev = document.body.style.overflow;
    document.body.style.overflow = 'hidden';
    return () => {
      document.removeEventListener('keydown', onKey);
      document.body.style.overflow = prev;
    };
  }, [onClose]);

  return createPortal(
    <div
      className="fixed inset-0 z-50 flex items-center justify-center bg-black/70 p-4 backdrop-blur-xs"
      role="dialog"
      aria-modal="true"
      aria-label={name || 'Attached file'}
      onClick={onClose}
    >
      <div
        className="flex max-h-[85vh] w-full max-w-3xl flex-col overflow-hidden rounded-2xl border border-line bg-surface-elevated shadow-2xl"
        onClick={(e) => e.stopPropagation()}
      >
        <div className="flex items-center justify-between border-b border-line px-4 py-3">
          <span className="truncate font-mono text-xs font-semibold text-ink">
            {name || 'Attached file'}
          </span>
          <button
            type="button"
            onClick={onClose}
            aria-label="Close"
            className="smile-icon-btn h-7 w-7"
          >
            <X size={15} />
          </button>
        </div>
        <div className="min-h-0 flex-1 overflow-auto p-4">
          {loading ? (
            <div className="text-sm text-ink-muted">Loading…</div>
          ) : error ? (
            <div className="text-sm text-danger">{error}</div>
          ) : (
            <pre className="m-0 font-mono text-xs leading-relaxed text-ink whitespace-pre-wrap">
              {body ?? ''}
            </pre>
          )}
        </div>
      </div>
    </div>,
    document.body
  );
}

export default function MediaContent({
  type,
  url,
  name,
  mime,
  textContent,
  downloadable = false,
  expandable = true,
}) {
  const displayUrl = url;
  const downloadName = name || 'download';
  const [lightbox, setLightbox] = useState(false);
  const [fetchedText, setFetchedText] = useState(null);
  const [textLoading, setTextLoading] = useState(false);
  const [textError, setTextError] = useState('');
  const closeLightbox = useCallback(() => setLightbox(false), []);

  const openTextLightbox = useCallback(async () => {
    if (!expandable) return;
    setLightbox(true);
    setTextError('');
    if (textContent != null) {
      setFetchedText(textContent);
      return;
    }
    if (!displayUrl) {
      setTextError('File content unavailable');
      return;
    }
    if (fetchedText != null) return;
    setTextLoading(true);
    try {
      const response = await fetch(displayUrl, { credentials: 'include' });
      if (!response.ok) throw new Error(response.statusText || 'Failed to load file');
      setFetchedText(await response.text());
    } catch (err) {
      setTextError(err.message || 'Failed to load file');
    } finally {
      setTextLoading(false);
    }
  }, [expandable, textContent, displayUrl, fetchedText]);

  const downloadBtn =
    downloadable && displayUrl ? (
      <button
        type="button"
        title="Download"
        aria-label={`Download ${downloadName}`}
        onClick={(e) => {
          e.stopPropagation();
          downloadMedia(displayUrl, downloadName);
        }}
        className="absolute right-2 top-2 flex h-7 w-7 items-center justify-center rounded-lg border border-line bg-surface-elevated/90 text-ink opacity-0 shadow-sm transition-opacity group-hover:opacity-100 hover:border-accent hover:text-accent cursor-pointer"
      >
        <Download size={14} />
      </button>
    ) : null;

  if (type === 'video') {
    return (
      <div className="group relative my-2 inline-block max-w-full overflow-hidden rounded-xl border border-line">
        <video className="max-h-80 max-w-full" src={displayUrl} controls playsInline />
        {downloadBtn}
      </div>
    );
  }

  if (type === 'audio') {
    return (
      <div className="group relative my-2 inline-flex items-center gap-2 rounded-xl border border-line bg-surface-base p-2">
        <audio src={displayUrl} controls />
        {downloadBtn}
      </div>
    );
  }

  if (type === 'file' || type === 'text') {
    const fileKind = type === 'text' ? 'text' : 'file';
    const canPreview =
      expandable &&
      (type === 'text' ||
        textContent != null ||
        /\.(txt|md|csv|json)$/i.test(downloadName) ||
        (mime || '').startsWith('text/') ||
        (mime || '').includes('json'));

    return (
      <>
        <div
          role={canPreview ? 'button' : undefined}
          tabIndex={canPreview ? 0 : undefined}
          title={canPreview ? 'Click to view file' : undefined}
          onClick={() => canPreview && openTextLightbox()}
          onKeyDown={(e) => {
            if (canPreview && (e.key === 'Enter' || e.key === ' ')) {
              e.preventDefault();
              openTextLightbox();
            }
          }}
          className={`group relative inline-flex max-w-xs items-center gap-2 rounded-xl border border-line bg-surface-base px-3 py-2 text-xs text-ink ${
            canPreview ? 'cursor-pointer hover:border-accent' : ''
          }`}
        >
          <FileTypeIcon kind={fileKind} name={downloadName} mime={mime || ''} />
          <span className="truncate font-medium">{downloadName}</span>
          {downloadBtn}
        </div>
        {lightbox ? (
          <TextLightbox
            name={downloadName}
            body={textContent != null ? textContent : fetchedText}
            loading={textLoading}
            error={textError}
            onClose={closeLightbox}
          />
        ) : null}
      </>
    );
  }

  return (
    <>
      <div className="group relative my-2 inline-block max-w-full overflow-hidden rounded-xl border border-line">
        <img
          src={displayUrl}
          alt={downloadName}
          loading="lazy"
          role={expandable ? 'button' : undefined}
          tabIndex={expandable ? 0 : undefined}
          title={expandable ? 'Click to view full size' : undefined}
          onClick={() => expandable && setLightbox(true)}
          onKeyDown={(e) => {
            if (expandable && (e.key === 'Enter' || e.key === ' ')) {
              e.preventDefault();
              setLightbox(true);
            }
          }}
          className={`max-h-80 max-w-full object-contain ${expandable ? 'cursor-zoom-in' : ''}`}
        />
        {downloadBtn}
      </div>
      {lightbox ? <ImageLightbox url={displayUrl} name={downloadName} onClose={closeLightbox} /> : null}
    </>
  );
}

export function MarkdownImage({ src, alt, downloadable = true }) {
  return (
    <span className="block">
      <MediaContent type="image" url={src || ''} name={alt || 'image'} downloadable={downloadable} />
    </span>
  );
}

export function MarkdownLink({ href, children, downloadable = true }) {
  const url = href || '';
  const lower = url.toLowerCase();
  if (/\.(mp4|webm|mov)(\?|$)/.test(lower) || lower.startsWith('data:video')) {
    return <MediaContent type="video" url={url} name={String(children)} downloadable={downloadable} />;
  }
  if (/\.(mp3|wav|ogg|m4a)(\?|$)/.test(lower) || lower.startsWith('data:audio')) {
    return <MediaContent type="audio" url={url} name={String(children)} downloadable={downloadable} />;
  }
  if (isInternalMediaUrl(url) || /\.(png|jpe?g|gif|webp)(\?|$)/.test(lower)) {
    return <MediaContent type="image" url={url} name={String(children)} downloadable={downloadable} />;
  }
  return (
    <a href={url} target="_blank" rel="noopener noreferrer" className="text-accent underline hover:text-accent-hover">
      {children}
    </a>
  );
}

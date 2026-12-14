/*
 * Copyright (c) 2010-2026 Haifeng Li. All rights reserved.
 *
 * SMILE Serve is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 */
import React, { useEffect, useRef, useState } from 'react';
import { CheckCircle2, Plus, Send, X } from 'lucide-react';
import { classifyFile, sizeLimitFor, uploadMedia } from '../mediaUtils';
import FileTypeIcon from './FileTypeIcon';

const ACCEPT = 'image/*,video/*,audio/*,.txt,.md,.csv,.json,text/plain';

export default function MessageInput({
  onSendMessage,
  conversationId,
  onEnsureConversation,
  disabled = false,
  placeholder = 'Type a message…',
  modelPicker = null,
}) {
  const [text, setText] = useState('');
  const [submit, setSubmit] = useState(false);
  const [attachments, setAttachments] = useState([]);
  const [error, setError] = useState('');
  const [uploading, setUploading] = useState(false);
  const [dragOver, setDragOver] = useState(false);
  const textareaRef = useRef(null);
  const fileInputRef = useRef(null);

  const resizeTextarea = () => {
    const el = textareaRef.current;
    if (!el) return;
    el.style.height = 'auto';
    const maxHeight = parseFloat(getComputedStyle(el).maxHeight) || 180;
    el.style.height = `${Math.min(el.scrollHeight, maxHeight)}px`;
  };

  useEffect(() => {
    resizeTextarea();
  }, [text]);

  useEffect(() => {
    return () => {
      attachments.forEach((att) => {
        if (att.previewUrl) URL.revokeObjectURL(att.previewUrl);
      });
    };
  }, [attachments]);

  const canSend = !disabled && !uploading && (text.trim().length > 0 || attachments.length > 0);
  const canAttach = !disabled && !uploading;

  const openFileChooser = () => {
    if (canAttach) fileInputRef.current?.click();
  };

  const addFiles = async (fileList) => {
    if (!fileList?.length || disabled) return;
    setError('');
    const next = [...attachments];

    for (const file of fileList) {
      const kind = classifyFile(file);
      const limit = sizeLimitFor(kind);
      if (file.size > limit) {
        setError(`${file.name} exceeds ${Math.round(limit / (1024 * 1024))} MiB limit`);
        continue;
      }

      let textContent;
      if (kind === 'text') {
        try {
          textContent = await file.text();
        } catch {
          setError(`Failed to read ${file.name}`);
          continue;
        }
      }

      const previewUrl =
        kind === 'image' || kind === 'video' || kind === 'audio'
          ? URL.createObjectURL(file)
          : null;
      next.push({
        id: `${Date.now()}-${Math.random().toString(36).slice(2, 8)}-${file.name}`,
        file,
        kind,
        name: file.name,
        mime: file.type || 'application/octet-stream',
        size: file.size,
        previewUrl,
        ...(textContent != null ? { textContent } : {}),
      });
    }
    setAttachments(next);
  };

  const removeAttachment = (id) => {
    setAttachments((prev) => {
      const target = prev.find((a) => a.id === id);
      if (target?.previewUrl) URL.revokeObjectURL(target.previewUrl);
      return prev.filter((a) => a.id !== id);
    });
  };

  const handleSubmit = async () => {
    if (!canSend || submit) return;
    if (!conversationId && !onEnsureConversation) {
      setError('Conversation not ready yet');
      return;
    }

    setSubmit(true);
    setUploading(true);
    setError('');

    try {
      const activeConversationId = conversationId || (await onEnsureConversation());
      if (!activeConversationId) {
        throw new Error('Conversation not ready yet');
      }
      const uploaded = [];
      for (const att of attachments) {
        const result = await uploadMedia(activeConversationId, att.file);
        uploaded.push({
          type: att.kind,
          contentId: result.content_id,
          url: result.url,
          mime: result.mime_type || att.mime,
          name: result.filename || att.name,
          size: result.size_bytes ?? att.size,
          ...(att.textContent != null ? { textContent: att.textContent } : {}),
        });
        if (att.previewUrl) URL.revokeObjectURL(att.previewUrl);
      }

      onSendMessage?.({
        text: text.trim(),
        attachments: uploaded,
        conversationId: activeConversationId,
      });
      setText('');
      setAttachments([]);
    } catch (err) {
      setError(err.message || 'Upload failed');
    } finally {
      setUploading(false);
      setTimeout(() => setSubmit(false), 450);
    }
  };

  return (
    <div className="shrink-0 border-t border-line bg-surface-elevated/90 px-3 pt-3 pb-[max(0.75rem,env(safe-area-inset-bottom))] backdrop-blur-md sm:px-6">
      <div className="mx-auto w-full max-w-4xl">
        {attachments.length > 0 ? (
          <div className="mb-2 flex flex-wrap gap-2" aria-label="Selected files">
            {attachments.map((att) => (
              <div
                key={att.id}
                className="flex max-w-[220px] items-center gap-2 rounded-xl border border-line bg-surface-base px-2.5 py-1.5 text-xs"
              >
                {att.kind === 'image' && att.previewUrl ? (
                  <img src={att.previewUrl} alt="" className="h-7 w-7 rounded object-cover" />
                ) : (
                  <FileTypeIcon kind={att.kind} name={att.name} mime={att.mime} />
                )}
                <span className="truncate text-ink" title={att.name}>
                  {att.name}
                </span>
                <button
                  type="button"
                  onClick={() => removeAttachment(att.id)}
                  disabled={uploading}
                  title="Remove file"
                  aria-label={`Remove ${att.name}`}
                  className="text-ink-muted hover:text-danger cursor-pointer"
                >
                  <X size={13} />
                </button>
              </div>
            ))}
          </div>
        ) : null}

        {error ? (
          <div className="mb-2 rounded-lg bg-danger-soft px-3 py-1.5 text-xs text-danger" role="alert">
            {error}
          </div>
        ) : null}

        <form
          data-testid="message-form"
          onSubmit={(e) => {
            e.preventDefault();
            handleSubmit();
          }}
          onDragOver={(e) => {
            e.preventDefault();
            if (canAttach) setDragOver(true);
          }}
          onDragLeave={() => setDragOver(false)}
          onDrop={(e) => {
            e.preventDefault();
            setDragOver(false);
            if (canAttach) addFiles(e.dataTransfer.files);
          }}
          className={`flex items-end gap-2 rounded-2xl border bg-surface-base p-2 transition-colors ${
            dragOver ? 'border-accent ring-2 ring-accent-soft' : 'border-line-strong focus-within:border-accent'
          }`}
        >
          <input
            ref={fileInputRef}
            type="file"
            multiple
            accept={ACCEPT}
            className="hidden"
            tabIndex={-1}
            aria-hidden="true"
            onChange={(e) => {
              addFiles(e.target.files);
              e.target.value = '';
            }}
          />

          <button
            type="button"
            onClick={openFileChooser}
            disabled={!canAttach}
            title="Upload files"
            aria-label="Upload files"
            className="flex h-9 w-9 shrink-0 items-center justify-center rounded-xl text-ink-muted hover:bg-surface-muted hover:text-accent transition-colors cursor-pointer disabled:opacity-45"
          >
            <Plus size={19} />
          </button>

          <textarea
            ref={textareaRef}
            data-testid="message-input"
            rows={1}
            value={text}
            disabled={disabled || uploading}
            placeholder={uploading ? 'Uploading…' : placeholder}
            onChange={(e) => setText(e.target.value)}
            onKeyDown={(e) => {
              if (e.key === 'Enter' && !e.shiftKey) {
                e.preventDefault();
                handleSubmit();
              }
            }}
            className="max-h-44 min-h-[36px] flex-1 resize-none border-0 bg-transparent py-1.5 text-sm text-ink placeholder:text-ink-muted focus:outline-none"
          />

          {modelPicker}

          <button
            type="submit"
            disabled={!canSend}
            aria-label="Send message"
            className={`flex h-9 w-9 shrink-0 items-center justify-center rounded-xl transition-colors ${
              canSend
                ? 'smile-btn-primary cursor-pointer'
                : 'bg-surface-muted text-ink-muted opacity-50 cursor-not-allowed'
            }`}
          >
            {submit ? <CheckCircle2 size={18} /> : <Send size={16} />}
          </button>
        </form>
      </div>
    </div>
  );
}

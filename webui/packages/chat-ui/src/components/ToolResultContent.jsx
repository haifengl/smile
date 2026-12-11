/*
 * Copyright (c) 2010-2026 Haifeng Li. All rights reserved.
 *
 * SMILE Serve is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 */
import React from 'react';

export default function ToolResultContent({ toolCallId, content }) {
  return (
    <div className="overflow-hidden rounded-xl border border-line bg-surface-code">
      {toolCallId ? (
        <div className="border-b border-line px-3 py-1 font-mono text-[11px] text-ink-muted">
          {toolCallId}
        </div>
      ) : null}
      <pre className="m-0 max-h-60 overflow-auto p-3 font-mono text-xs text-ink whitespace-pre-wrap">
        {content ?? ''}
      </pre>
    </div>
  );
}

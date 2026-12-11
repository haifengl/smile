/*
 * Copyright (c) 2010-2026 Haifeng Li. All rights reserved.
 *
 * SMILE Serve is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 */
import React from 'react';
import { Wrench } from 'lucide-react';

function formatArgs(argumentsJson) {
  if (!argumentsJson) return '{}';
  try {
    return JSON.stringify(JSON.parse(argumentsJson), null, 2);
  } catch {
    return String(argumentsJson);
  }
}

export default function ToolCallContent({ toolCalls }) {
  if (!toolCalls?.length) return null;
  return (
    <div className="my-2 flex flex-col gap-2">
      {toolCalls.map((call, idx) => (
        <div
          key={call.id || `${call.function?.name || 'fn'}-${idx}`}
          className="overflow-hidden rounded-xl border border-line bg-surface-code"
        >
          <div className="flex items-center gap-1.5 border-b border-line bg-surface-muted/40 px-3 py-1.5 font-mono text-xs font-semibold text-accent">
            <Wrench size={13} />
            <span>{call.function?.name || 'function'}</span>
          </div>
          <pre className="m-0 overflow-x-auto p-3 font-mono text-xs text-ink">
            {formatArgs(call.function?.arguments)}
          </pre>
        </div>
      ))}
    </div>
  );
}

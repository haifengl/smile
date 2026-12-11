/*
 * Copyright (c) 2010-2026 Haifeng Li. All rights reserved.
 *
 * SMILE Serve is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 */
import React from 'react';

export default function TypingIndicator({ content }) {
  return (
    <div className="flex items-center gap-2.5 px-3 py-2 text-xs text-accent">
      <div className="flex items-center gap-1" aria-hidden="true">
        <span
          className="h-2 w-2 rounded-full bg-accent"
          style={{ animation: 'smile-bounce 1.2s infinite ease-in-out 0ms' }}
        />
        <span
          className="h-2 w-2 rounded-full bg-accent"
          style={{ animation: 'smile-bounce 1.2s infinite ease-in-out 160ms' }}
        />
        <span
          className="h-2 w-2 rounded-full bg-accent"
          style={{ animation: 'smile-bounce 1.2s infinite ease-in-out 320ms' }}
        />
      </div>
      {content ? <span>{content}</span> : null}
    </div>
  );
}

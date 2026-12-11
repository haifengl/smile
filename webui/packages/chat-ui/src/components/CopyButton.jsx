/*
 * Copyright (c) 2010-2026 Haifeng Li. All rights reserved.
 *
 * SMILE Serve is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 */
import React, { useState } from 'react';
import { Check, Copy } from 'lucide-react';

export default function CopyButton({ children }) {
  const [clicked, setClicked] = useState(false);

  const handleClick = () => {
    if (!clicked && navigator.clipboard) {
      const text = children?.props?.children ?? '';
      navigator.clipboard.writeText(String(text));
      setClicked(true);
      setTimeout(() => setClicked(false), 1200);
    }
  };

  if (typeof navigator === 'undefined' || !navigator.clipboard) return null;

  return (
    <button
      type="button"
      onClick={handleClick}
      title={clicked ? 'Copied' : 'Copy code'}
      aria-label={clicked ? 'Copied' : 'Copy code'}
      className="absolute right-2.5 top-2.5 z-10 flex h-7 w-7 items-center justify-center rounded-md border border-line bg-surface-elevated/90 text-ink-muted hover:border-accent hover:text-accent transition-colors cursor-pointer"
    >
      {clicked ? <Check size={14} className="text-ok" /> : <Copy size={14} />}
    </button>
  );
}

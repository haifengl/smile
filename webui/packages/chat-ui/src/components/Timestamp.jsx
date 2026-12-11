/*
 * Copyright (c) 2010-2026 Haifeng Li. All rights reserved.
 *
 * SMILE Serve is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 */
import React, { useEffect, useState } from 'react';

function calculateTimeAgo(date) {
  try {
    const d = date instanceof Date ? date : new Date(date);
    const diffMs = Date.now() - d.getTime();
    const minutesAgo = Math.floor(diffMs / 60_000);
    if (minutesAgo < 1) return 'just now';
    if (minutesAgo < 60) return `${minutesAgo}m`;
    const hoursAgo = Math.floor(minutesAgo / 60);
    if (hoursAgo < 24) return `${hoursAgo}h`;
    return `${Math.floor(hoursAgo / 24)}d`;
  } catch {
    return '';
  }
}

export default function Timestamp({ date }) {
  const [label, setLabel] = useState(() => (date ? calculateTimeAgo(date) : ''));

  useEffect(() => {
    if (!date) return undefined;
    const update = () => setLabel(calculateTimeAgo(date));
    update();
    const id = setInterval(update, 60_000);
    return () => clearInterval(id);
  }, [date]);

  if (!label) return null;
  return <span className="text-[11px] text-ink-muted">{label}</span>;
}

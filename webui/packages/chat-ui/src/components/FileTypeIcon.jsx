/*
 * Copyright (c) 2010-2026 Haifeng Li. All rights reserved.
 *
 * SMILE Serve is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 */
import React from 'react';
import {
  File,
  FileAudio,
  FileCode2,
  FileImage,
  FileSpreadsheet,
  FileText,
  FileVideo,
} from 'lucide-react';

export default function FileTypeIcon({ kind = 'file', name = '', mime = '', className = '' }) {
  const lower = name.toLowerCase();
  let Icon = File;
  if (kind === 'image' || mime.startsWith('image/')) Icon = FileImage;
  else if (kind === 'video' || mime.startsWith('video/')) Icon = FileVideo;
  else if (kind === 'audio' || mime.startsWith('audio/')) Icon = FileAudio;
  else if (/\.json$/i.test(lower) || mime.includes('json')) Icon = FileCode2;
  else if (/\.csv$/i.test(lower) || mime.includes('csv')) Icon = FileSpreadsheet;
  else if (kind === 'text' || mime.startsWith('text/') || /\.md$/i.test(lower)) Icon = FileText;

  return (
    <span className={`inline-flex items-center justify-center text-ink-muted ${className}`.trim()} aria-hidden="true">
      <Icon size={16} />
    </span>
  );
}

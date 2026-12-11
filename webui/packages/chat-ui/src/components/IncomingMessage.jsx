/*
 * Copyright (c) 2010-2026 Haifeng Li. All rights reserved.
 *
 * SMILE Serve is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 */
import React, { useEffect, useState } from 'react';
import ProfileIcon from '../assets/profile.svg';
import MessageParts from './MessageParts';
import Timestamp from './Timestamp';

export default function IncomingMessage({
  user,
  parts,
  text,
  timestamp,
  streaming = false,
  toolCalls,
  toolCallId,
  role,
}) {
  const [avatar, setAvatar] = useState(ProfileIcon);

  useEffect(() => {
    if (user?.avatar && user.avatar.trim().length > 0) {
      setAvatar(user.avatar);
    } else {
      setAvatar(ProfileIcon);
    }
  }, [user]);

  return (
    <div data-testid="incoming-message" className="flex w-full justify-start">
      <div className="flex max-w-[92%] sm:max-w-[82%] flex-col gap-1.5">
        <div className="flex items-center gap-2 px-1">
          <img
            src={avatar}
            alt=""
            referrerPolicy="no-referrer"
            onError={() => setAvatar(ProfileIcon)}
            className="h-6 w-6 rounded-full border border-line bg-surface-elevated object-cover p-0.5"
          />
          <span className="text-xs font-semibold text-ink">{user?.name}</span>
          <Timestamp date={timestamp} />
        </div>
        <div className="rounded-2xl rounded-tl-sm border border-line bg-surface-elevated px-4 py-3 shadow-xs">
          <MessageParts
            parts={parts}
            text={text}
            downloadable
            streaming={streaming}
            toolCalls={toolCalls}
            toolCallId={toolCallId}
            role={role}
          />
        </div>
      </div>
    </div>
  );
}

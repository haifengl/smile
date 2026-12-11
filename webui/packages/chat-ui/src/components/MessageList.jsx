/*
 * Copyright (c) 2010-2026 Haifeng Li. All rights reserved.
 *
 * SMILE Serve is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 */
import React, { useEffect, useRef } from 'react';
import IncomingMessage from './IncomingMessage';
import OutgoingMessage from './OutgoingMessage';
import TypingIndicator from './TypingIndicator';

export default function MessageList({
  messages,
  userId,
  showTypingIndicator,
  typingIndicatorContent,
}) {
  const bottomRef = useRef(null);

  useEffect(() => {
    bottomRef.current?.scrollIntoView({ behavior: 'smooth', block: 'end' });
  }, [messages, showTypingIndicator]);

  return (
    <div className="min-h-0 flex-1 overflow-y-auto px-3 py-4 sm:px-6">
      <div className="mx-auto flex w-full max-w-4xl flex-col gap-5">
        {messages &&
          messages.map((msg, index) => {
            const { user, parts, text, createdAt, streaming, toolCalls, toolCallId, role } = msg;
            if (user?.id === (userId && userId.toLowerCase())) {
              return (
                <OutgoingMessage
                  key={index}
                  user={user}
                  parts={parts}
                  text={text}
                  timestamp={createdAt}
                />
              );
            }
            return (
              <IncomingMessage
                key={index}
                user={user}
                parts={parts}
                text={text}
                timestamp={createdAt}
                streaming={Boolean(streaming)}
                toolCalls={toolCalls}
                toolCallId={toolCallId}
                role={role}
              />
            );
          })}

        {showTypingIndicator ? <TypingIndicator content={typingIndicatorContent} /> : null}
        <div ref={bottomRef} className="h-2" />
      </div>
    </div>
  );
}

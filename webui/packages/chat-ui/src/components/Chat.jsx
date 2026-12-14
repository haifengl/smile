/*
 * Copyright (c) 2010-2026 Haifeng Li. All rights reserved.
 *
 * SMILE Serve is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 */
import React from 'react';
import MessageList from './MessageList';
import MessageInput from './MessageInput';

export default function Chat({
  userId,
  messages,
  onSendMessage,
  showTypingIndicator,
  typingIndicatorContent,
  conversationId,
  onEnsureConversation,
  disabled = false,
  placeholder = 'Type prompt here',
  modelPicker = null,
}) {
  return (
    <div className="flex min-h-0 flex-1 flex-col bg-surface-base">
      <MessageList
        messages={messages}
        userId={userId}
        showTypingIndicator={showTypingIndicator}
        typingIndicatorContent={typingIndicatorContent}
      />
      <MessageInput
        onSendMessage={onSendMessage}
        conversationId={conversationId}
        onEnsureConversation={onEnsureConversation}
        disabled={disabled}
        placeholder={placeholder}
        modelPicker={modelPicker}
      />
    </div>
  );
}

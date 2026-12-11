/*
 * Copyright (c) 2010-2026 Haifeng Li. All rights reserved.
 *
 * SMILE Serve is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 *
 * SMILE Serve is distributed in the hope that it will be useful, but
 * WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the GNU
 * Affero General Public License for more details.
 *
 * You should have received a copy of the GNU Affero General Public
 * License along with SMILE Serve. If not, see
 * <https://www.gnu.org/licenses/>.
 */
import assert from 'node:assert/strict';
import { describe, it } from 'node:test';
import { parseChatCompletionDelta, readSseStream } from './inferStream.js';

function fakeSseResponse(chunks) {
  const encoder = new TextEncoder();
  const stream = new ReadableStream({
    start(controller) {
      for (const chunk of chunks) {
        controller.enqueue(typeof chunk === 'string' ? encoder.encode(chunk) : chunk);
      }
      controller.close();
    },
  });
  return { body: stream };
}

describe('inferStream SSE helpers', () => {
  it('reads SSE payloads including a final frame without trailing newline and skips [DONE]', async () => {
    const received = [];
    const res = fakeSseResponse([
      'data: {"choices":[{"delta":{"reasoning_content":"step 1"}}]}\n\n',
      'data: {"choices":[{"delta":{"content":"Hello"}}]}',
    ]);
    await readSseStream(res, (payload) => received.push(payload));
    assert.equal(received.length, 2);
    assert.deepEqual(parseChatCompletionDelta(received[0]), {
      content: '',
      reasoning: 'step 1',
    });
    assert.deepEqual(parseChatCompletionDelta(received[1]), {
      content: 'Hello',
      reasoning: '',
    });
  });

  it('skips [DONE] sentinel and ignores malformed or empty deltas', async () => {
    const received = [];
    const res = fakeSseResponse([
      'data: {"choices":[{"delta":{"content":"ok"}}]}\n',
      'data: [DONE]\n',
    ]);
    await readSseStream(res, (payload) => received.push(payload));
    assert.deepEqual(received, ['{"choices":[{"delta":{"content":"ok"}}]}']);
    assert.equal(parseChatCompletionDelta('not json'), null);
    assert.equal(parseChatCompletionDelta('{"choices":[{"delta":{}}]}'), null);
  });
});

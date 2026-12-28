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
import assert from 'node:assert/strict'
import { describe, it } from 'node:test'
import { extractMarkdownMedia } from './mediaUtils.js'

describe('extractMarkdownMedia', () => {
  it('Given a markdown image, When extracting, Then it yields the URL as an image', () => {
    const media = extractMarkdownMedia('![a chart](https://example.com/chart.png)')
    assert.deepEqual(media, [{ url: 'https://example.com/chart.png', kind: 'image' }])
  })

  it('Given a markdown media link, When extracting, Then it yields kind by extension', () => {
    const media = extractMarkdownMedia(
      'See [clip](https://example.com/clip.mp4) and [song](https://example.com/song.mp3) and [pic](https://example.com/pic.webp)',
    )
    assert.deepEqual(media, [
      { url: 'https://example.com/clip.mp4', kind: 'video' },
      { url: 'https://example.com/song.mp3', kind: 'audio' },
      { url: 'https://example.com/pic.webp', kind: 'image' },
    ])
  })

  it('Given a data-URI image and a querystring media link, When extracting, Then both are found', () => {
    const media = extractMarkdownMedia(
      '![inline](data:image/png;base64,AAAA) and (https://example.com/v.webm?start=3)',
    )
    assert.deepEqual(media, [
      { url: 'data:image/png;base64,AAAA', kind: 'image' },
      { url: 'https://example.com/v.webm?start=3', kind: 'video' },
    ])
  })

  it('Given duplicate URLs, When extracting, Then duplicates are dropped', () => {
    const media = extractMarkdownMedia(
      '![a](https://x.test/a.png) ![b](https://x.test/a.png)',
    )
    assert.equal(media.length, 1)
  })

  it('Given text without media, When extracting, Then nothing is found', () => {
    assert.deepEqual(extractMarkdownMedia('plain text, no media'), [])
    assert.deepEqual(extractMarkdownMedia(''), [])
    assert.deepEqual(extractMarkdownMedia(null), [])
  })

  it('Given text over the size guard, When extracting, Then scanning is skipped', () => {
    const big = '![x](https://x.test/a.png)'.repeat(20_000) // > 200_000 chars
    assert.ok(big.length > 200_000)
    assert.deepEqual(extractMarkdownMedia(big), [])
  })

  it('Given URLs over the URL bound, When extracting, Then they are not matched', () => {
    const longPath = 'a'.repeat(3000)
    assert.deepEqual(
      extractMarkdownMedia(`![big](https://x.test/${longPath}.png)`),
      [],
    )
    assert.deepEqual(
      extractMarkdownMedia(`(https://x.test/${longPath}.mp4)`),
      [],
    )
  })

  it('Given ReDoS-style nested image markers, When extracting, Then it completes quickly', () => {
    const adversarial = '!['.repeat(50_000) + '](' + 'a'.repeat(50_000)
    const started = performance.now()
    assert.deepEqual(extractMarkdownMedia(adversarial), [])
    const elapsed = performance.now() - started
    // Bounded quantifiers + size guard: must stay far below the old
    // quadratic blowup on this ~250KB worst-case-shaped input.
    assert.ok(elapsed < 2000, `extractMarkdownMedia took ${elapsed}ms`)
  })

  it('Given ReDoS-style unterminated link runs, When extracting, Then it completes quickly', () => {
    const adversarial = '('.repeat(30_000) + 'a.'.repeat(30_000)
    const started = performance.now()
    assert.deepEqual(extractMarkdownMedia(adversarial), [])
    const elapsed = performance.now() - started
    assert.ok(elapsed < 2000, `extractMarkdownMedia took ${elapsed}ms`)
  })

  it('Given quotes around a URL, When extracting, Then surrounding quotes are trimmed', () => {
    const media = extractMarkdownMedia('![q]("https://x.test/a.png")')
    assert.deepEqual(media, [{ url: 'https://x.test/a.png', kind: 'image' }])
  })
})

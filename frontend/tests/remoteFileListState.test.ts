import test from 'node:test';
import assert from 'node:assert/strict';
import {
  computeVirtualWindow,
  formatModTimeFast,
  hasSelectedParent,
  isEffectivelySelected,
  longestRemoteRuleMatch,
  normalizeRemotePath,
} from '../src/remoteFileListState.js';

test('nested selections and exclusions resolve by longest ancestor rule', () => {
  const selected = new Set(['/photos', '/photos/raw/keep.dng']);
  const excluded = new Set(['/photos/raw']);

  assert.equal(isEffectivelySelected('/photos/a.jpg', selected, excluded), true);
  assert.equal(isEffectivelySelected('/photos/raw/skip.dng', selected, excluded), false);
  assert.equal(isEffectivelySelected('/photos/raw/keep.dng', selected, excluded), true);
  assert.equal(isEffectivelySelected('/photos2/a.jpg', selected, excluded), false);
  assert.equal(hasSelectedParent('/photos/a.jpg', selected), true);
  assert.equal(hasSelectedParent('/photos2/a.jpg', selected), false);
});

test('root rule selects everything unless excluded', () => {
  const selected = new Set(['/']);
  const excluded = new Set(['/secret']);

  assert.equal(isEffectivelySelected('/readme.txt', selected, excluded), true);
  assert.equal(isEffectivelySelected('/docs/a.pdf', selected, excluded), true);
  assert.equal(isEffectivelySelected('/secret', selected, excluded), false);
  assert.equal(isEffectivelySelected('/secret/key.txt', selected, excluded), false);
  assert.equal(longestRemoteRuleMatch('/docs/a.pdf', selected), 0);
});

test('5000 selected paths evaluate in O(depth) time', () => {
  const selected = new Set<string>();
  const excluded = new Set<string>();
  const paths: string[] = [];
  for (let i = 0; i < 5000; i += 1) {
    const p = normalizeRemotePath(`/camera/IMG_${i}.jpg`);
    paths.push(p);
    selected.add(p);
  }
  const start = performance.now();
  let matched = 0;
  for (const p of paths) {
    if (isEffectivelySelected(p, selected, excluded)) {
      matched += 1;
    }
  }
  const elapsedMs = performance.now() - start;
  assert.equal(matched, 5000);
  assert.ok(elapsedMs < 300, `expected <300ms, got ${elapsedMs.toFixed(1)}ms`);
});

test('computeVirtualWindow bounds rendered slice and spacers accurately', () => {
  const top = computeVirtualWindow(5000, 0, 380, 38, 10);
  assert.equal(top.startIndex, 0);
  assert.equal(top.endIndex, 20);
  assert.equal(top.topSpacerHeight, 0);
  assert.equal(top.bottomSpacerHeight, 4980 * 38);

  const mid = computeVirtualWindow(5000, 1000 * 38, 380, 38, 10);
  assert.equal(mid.startIndex, 990);
  assert.equal(mid.endIndex, 1020);
  assert.equal(mid.topSpacerHeight, 990 * 38);
  assert.equal(mid.bottomSpacerHeight, 3980 * 38);
  assert.equal(
    mid.topSpacerHeight + (mid.endIndex - mid.startIndex) * 38 + mid.bottomSpacerHeight,
    5000 * 38,
  );

  const empty = computeVirtualWindow(0, 100, 380, 38, 10);
  assert.deepEqual(empty, {startIndex: 0, endIndex: 0, topSpacerHeight: 0, bottomSpacerHeight: 0});
});

test('computeVirtualWindow stays inside a list that shrank below the scroll offset', () => {
  const shrunk = computeVirtualWindow(200, 150000, 340, 38, 12);
  assert.equal(shrunk.endIndex, 200);
  assert.ok(shrunk.startIndex <= 191, 'the last visible page must be rendered');
  assert.equal(shrunk.bottomSpacerHeight, 0);
  assert.equal(shrunk.topSpacerHeight + (shrunk.endIndex - shrunk.startIndex) * 38, 200 * 38);

  const shorterThanViewport = computeVirtualWindow(3, 150000, 340, 38, 12);
  assert.deepEqual(shorterThanViewport, {startIndex: 0, endIndex: 3, topSpacerHeight: 0, bottomSpacerHeight: 0});
});

test('formatModTimeFast handles empty, invalid, and valid ISO timestamps', () => {
  assert.equal(formatModTimeFast(''), '-');
  assert.equal(formatModTimeFast('not-a-date'), '-');
  const formatted = formatModTimeFast('2026-12-25T08:30:00Z');
  assert.notEqual(formatted, '-');
  assert.ok(formatted.length >= 10);
});

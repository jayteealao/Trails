import assert from 'node:assert/strict';
import { resolve } from 'node:path';
import process from 'node:process';
import test from 'node:test';

import { markdownPath, parseTagBackfillArgs } from '../tag-backfill.js';

const NOW = new Date('2026-11-30T01:02:03.456Z');

function withoutUserEnv(fn: () => void): void {
  const saved = process.env['BACKFILL_USER_ID'];
  delete process.env['BACKFILL_USER_ID'];
  try {
    fn();
  } finally {
    if (saved !== undefined) process.env['BACKFILL_USER_ID'] = saved;
  }
}

test('parseTagBackfillArgs: refuses to start without a user', () => {
  withoutUserEnv(() => {
    assert.throws(() => parseTagBackfillArgs(['--apply'], NOW), /--user/);
  });
});

test('parseTagBackfillArgs: defaults to a dry run, concurrency 2, page size 250 and a stamped report under tmp/', () => {
  const args = parseTagBackfillArgs(['--user', 'u1'], NOW);
  assert.equal(args.user, 'u1');
  assert.equal(args.apply, false);
  assert.equal(args.concurrency, 2);
  assert.equal(args.pageSize, 250);
  assert.equal(args.limit, Number.POSITIVE_INFINITY);
  assert.equal(args.reportPath, resolve(process.cwd(), 'tmp', 'tag-backfill-20261130T010203Z.json'));
  assert.equal(markdownPath(args.reportPath), resolve(process.cwd(), 'tmp', 'tag-backfill-20261130T010203Z.md'));
});

test('parseTagBackfillArgs: reads every flag', () => {
  const args = parseTagBackfillArgs(
    ['--user', 'u1', '--apply', '--limit', '50', '--yes', '--concurrency', '8', '--page-size', '100', '--report', 'out/r.json'],
    NOW
  );
  assert.deepEqual(
    { apply: args.apply, limit: args.limit, yes: args.yes, concurrency: args.concurrency, pageSize: args.pageSize },
    { apply: true, limit: 50, yes: true, concurrency: 8, pageSize: 100 }
  );
  assert.equal(args.reportPath, resolve(process.cwd(), 'out/r.json'));
});

test('parseTagBackfillArgs: refuses a concurrency outside 1 to 8, or a flag with no value', () => {
  for (const bad of ['0', '9', '2.5', 'many']) {
    assert.throws(() => parseTagBackfillArgs(['--user', 'u1', '--concurrency', bad], NOW), /--concurrency/);
  }
  assert.throws(() => parseTagBackfillArgs(['--user', 'u1', '--report'], NOW), /--report needs a value/);
  assert.throws(() => parseTagBackfillArgs(['--user', 'u1', '--page-size', '--apply'], NOW), /--page-size needs a value/);
});

test('markdownPath: puts .md in place of .json, or after any other name', () => {
  assert.equal(markdownPath('a/report.json'), 'a/report.md');
  assert.equal(markdownPath('a/report'), 'a/report.md');
});

import assert from 'node:assert/strict';
import { resolve } from 'node:path';
import process from 'node:process';
import test from 'node:test';

import { exitCode, markdownPath, parseTagBackfillArgs, reportLine, type BackfillResult } from '../tag-backfill.js';
import { skipRow, summarize, type ArticleRow, type TagBackfillReport } from '../tag-backfill-report.js';

const NOW = new Date('2026-11-30T01:02:03.456Z');

const BARS = { suggestThreshold: 0.5, applyThreshold: 0.7, newTagThreshold: 0.9 };

function report(rows: ArticleRow[]): TagBackfillReport {
  return {
    mode: 'dry-run',
    user: 'user-label',
    at: NOW.toISOString(),
    config: { ...BARS, model: 'jev', geminiModel: 'gemini' },
    summary: summarize({ rows, descriptions: [], bars: BARS }),
    descriptions: [],
    rows,
  };
}

function result(rows: ArticleRow[], overrides: Partial<BackfillResult> = {}): BackfillResult {
  return { report: report(rows), exhausted: 0, stoppedBeforeTagging: false, ...overrides };
}

const failedRow = (itemId: string): ArticleRow => ({
  ...skipRow({ itemId, title: '', manualTags: [], skip: 'deleted' }),
  outcome: 'failed',
  reason: 'jev_unavailable',
});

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

test('reportLine: the stdout line names the report event and carries its totals, not the rows', () => {
  const rows = [skipRow({ itemId: 'a1', title: 'Secret title', manualTags: ['rust'], skip: 'deleted' })];
  const line = reportLine(report(rows));
  assert.equal(line['event'], 'tagging_backfill_report');
  assert.equal(line['mode'], 'dry-run');
  assert.equal(line['user'], 'user-label');
  assert.equal(line['articles'], 1);
  assert.equal(line['articles_run'], 0);
  assert.deepEqual(line['outcomes'], { skipped: 1 });
  assert.equal(line['cost_usd'], 0);
  assert.equal(line['projected_cost_usd'], null);
  assert.equal(JSON.stringify(line).includes('Secret title'), false);
});

test('exitCode: 0 when done, 1 when an article failed or ran out of rounds, 2 when apply stopped before tagging', () => {
  const done = skipRow({ itemId: 'a1', title: '', manualTags: [], skip: 'deleted' });
  assert.equal(exitCode(result([done])), 0);
  assert.equal(exitCode(result([done, failedRow('a2')])), 1);
  assert.equal(exitCode(result([done], { exhausted: 1 })), 1);
  assert.equal(exitCode(result([], { stoppedBeforeTagging: true })), 2);
});

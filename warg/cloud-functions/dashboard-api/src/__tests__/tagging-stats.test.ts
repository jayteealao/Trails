import test from 'node:test';
import assert from 'node:assert/strict';
import { EventEmitter } from 'node:events';
import type { Request, Response } from 'express';
import { TAGGING_WINDOW_MS, TOP_FAILURE_REASONS, handleTaggingStats } from '../tagging-stats.js';
import { dashboardApi } from '../index.js';
import { makeFakeDb } from './fake-firestore.js';

const NOW = new Date('2026-11-30T12:00:00Z');
const SINCE_MS = NOW.getTime() - TAGGING_WINDOW_MS;
const IN_WINDOW = NOW.getTime() - 60 * 60 * 1000;

const statusPath = (uid: string, itemId: string) => `users/${uid}/articles/${itemId}/tagging/status`;

function captureResponse() {
  const captured: { status: number; body?: unknown } = { status: 200 };
  const res = {
    status(code: number) {
      captured.status = code;
      return this;
    },
    json(body: unknown) {
      captured.body = body;
      return this;
    },
  } as unknown as Response; // Only the methods the handler calls.
  return { res, captured };
}

async function stats(taggingStatuses: Record<string, Record<string, unknown>>) {
  const { db, log } = makeFakeDb({ taggingStatuses });
  const { res, captured } = captureResponse();
  await handleTaggingStats({} as Request, res, { db, userId: 'u', now: () => NOW });
  return { captured, log };
}

test('the counts per status and the top failure reasons match the fixture', async () => {
  const { captured } = await stats({
    [statusPath('u', 't1')]: { status: 'tagged', at: IN_WINDOW },
    [statusPath('u', 't2')]: { status: 'tagged', at: IN_WINDOW },
    // Exactly at the window start: the boundary is inclusive.
    [statusPath('u', 't3')]: { status: 'tagged', at: SINCE_MS },
    [statusPath('u', 'f1')]: { status: 'failed', reason: 'jev_unavailable', at: IN_WINDOW },
    [statusPath('u', 'f2')]: { status: 'failed', reason: 'jev_unavailable', at: IN_WINDOW },
    [statusPath('u', 'f3')]: { status: 'failed', reason: 'gemini_rejected', at: IN_WINDOW },
    [statusPath('u', 'f4')]: { status: 'failed', at: IN_WINDOW },
    [statusPath('u', 's1')]: { status: 'skipped', reason: 'disabled', at: IN_WINDOW },
    [statusPath('u', 's2')]: { status: 'skipped', reason: 'disabled', at: IN_WINDOW },
    // Not counted: older than the window, another reader, a reader whose uid
    // `u` prefixes, a status outside the contract, a doc that is not the status doc.
    [statusPath('u', 'old')]: { status: 'failed', reason: 'jev_unavailable', at: SINCE_MS - 1 },
    [statusPath('u2', 'x1')]: { status: 'failed', reason: 'jev_unavailable', at: IN_WINDOW },
    [statusPath('ux', 'x2')]: { status: 'tagged', at: IN_WINDOW },
    [statusPath('u', 'w1')]: { status: 'weird', at: IN_WINDOW },
    'users/u/articles/a/tagging/other': { status: 'failed', reason: 'jev_unavailable', at: IN_WINDOW },
  });

  assert.equal(captured.status, 200);
  assert.deepEqual(captured.body, {
    since: new Date(SINCE_MS).toISOString(),
    windowHours: 24,
    counts: { tagged: 3, failed: 4, skipped: 2 },
    topFailureReasons: [
      { reason: 'jev_unavailable', count: 2 },
      { reason: 'gemini_rejected', count: 1 },
      { reason: 'unknown', count: 1 },
    ],
  });
});

test('one collection-group query asks for the statuses of the last 24 hours', async () => {
  const { captured, log } = await stats({});
  assert.deepEqual(log.queries, [{ group: 'tagging', field: 'at', op: '>=', value: NOW.getTime() - 24 * 60 * 60 * 1000 }]);
  assert.equal((captured.body as { since: string }).since, '2026-11-29T12:00:00.000Z');
});

test('a window with no statuses gives zeros and no reasons', async () => {
  const { captured } = await stats({});
  assert.deepEqual(captured.body, {
    since: '2026-11-29T12:00:00.000Z',
    windowHours: 24,
    counts: { tagged: 0, failed: 0, skipped: 0 },
    topFailureReasons: [],
  });
});

test('only the top five failure reasons are listed, by count then by name', async () => {
  const perReason: Array<[string, number]> = [
    ['retry_exhausted', 1],
    ['config_invalid', 1],
    ['text_unavailable', 2],
    ['jev_rejected', 1],
    ['gemini_unavailable', 3],
    ['jev_unavailable', 1],
    ['gemini_rejected', 1],
  ];
  const seed: Record<string, Record<string, unknown>> = {};
  for (const [reason, count] of perReason) {
    for (let i = 0; i < count; i += 1) seed[statusPath('u', `${reason}-${i}`)] = { status: 'failed', reason, at: IN_WINDOW };
  }
  const { captured } = await stats(seed);
  const body = captured.body as { counts: { failed: number }; topFailureReasons: unknown[] };
  assert.equal(body.counts.failed, 10);
  assert.equal(TOP_FAILURE_REASONS, 5);
  assert.deepEqual(body.topFailureReasons, [
    { reason: 'gemini_unavailable', count: 3 },
    { reason: 'text_unavailable', count: 2 },
    { reason: 'config_invalid', count: 1 },
    { reason: 'gemini_rejected', count: 1 },
    { reason: 'jev_rejected', count: 1 },
  ]);
});

const KEY_NAMES = ['DASHBOARD_API_KEY', 'INTERNAL_API_KEY', 'KEY_ROTATION_DUAL_ACCEPT'];

function withEnv(values: Record<string, string>, fn: () => Promise<void>) {
  return async () => {
    const saved = new Map(KEY_NAMES.map((n) => [n, process.env[n]]));
    try {
      for (const n of KEY_NAMES) Reflect.deleteProperty(process.env, n);
      Object.assign(process.env, values);
      await fn();
    } finally {
      for (const [k, v] of saved) {
        if (v === undefined) Reflect.deleteProperty(process.env, k);
        else process.env[k] = v;
      }
    }
  };
}

/** Calls the deployed function in-process with a minimal request and response. */
async function callDashboardApi(headers: Record<string, string>) {
  const captured: { status: number; body?: unknown } = { status: 200 };
  const sent: Record<string, unknown> = {};
  const res = Object.assign(new EventEmitter(), {
    headersSent: false,
    statusCode: 200,
    setHeader(name: string, value: unknown) {
      sent[name.toLowerCase()] = value;
    },
    getHeader(name: string) {
      return sent[name.toLowerCase()];
    },
    status(code: number) {
      captured.status = code;
      return res;
    },
    json(body: unknown) {
      captured.body = body;
      res.headersSent = true;
      res.emit('finish');
      return res;
    },
    end() {
      res.headersSent = true;
      res.emit('finish');
      return res;
    },
  });
  const req = { method: 'GET', path: '/stats/tagging', url: '/stats/tagging', headers };
  const finished = new Promise((resolve) => res.once('finish', resolve));
  type Args = Parameters<typeof dashboardApi>;
  await dashboardApi(req as unknown as Args[0], res as unknown as Args[1]);
  await finished;
  return captured;
}

test('the tagging counts need the API key', withEnv({ DASHBOARD_API_KEY: 'dash-k' }, async () => {
  assert.deepEqual(await callDashboardApi({}), { status: 401, body: { error: 'Unauthorized' } });
  assert.deepEqual(
    await callDashboardApi({ 'x-internal-api-key': 'wrong-k' }),
    { status: 401, body: { error: 'Unauthorized' } }
  );
}));

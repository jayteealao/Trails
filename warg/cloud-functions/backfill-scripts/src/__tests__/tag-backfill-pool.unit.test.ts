import assert from 'node:assert/strict';
import test from 'node:test';

import { backoffMs, runPool, type PoolOptions } from '../tag-backfill-pool.js';

const base = { maxRounds: 4, baseBackoffMs: 30_000, maxBackoffMs: 600_000 };

/** A sleep that records each pause and resolves on the next microtask. */
function recordingSleep(): { sleep: PoolOptions['sleep']; pauses: number[] } {
  const pauses: number[] = [];
  return { pauses, sleep: async (ms) => void pauses.push(ms) };
}

test('backoffMs: doubles from the base with each retryable result in a row, up to the cap', () => {
  assert.deepEqual([1, 2, 3, 4, 5, 6].map((n) => backoffMs(n, base)), [30_000, 60_000, 120_000, 240_000, 480_000, 600_000]);
});

test('runPool: never runs more than the concurrency at once, and keeps the order of the items', async () => {
  const { sleep } = recordingSleep();
  let running = 0;
  let peak = 0;
  const results = await runPool(
    [1, 2, 3, 4, 5, 6, 7],
    async (n) => {
      running++;
      peak = Math.max(peak, running);
      await new Promise((done) => setTimeout(done, 1));
      running--;
      return { retryable: false, n };
    },
    { ...base, concurrency: 3, sleep }
  );
  assert.equal(peak, 3);
  assert.deepEqual(results.map((r) => r.result.n), [1, 2, 3, 4, 5, 6, 7]);
  assert.ok(results.every((r) => r.rounds === 1 && !r.exhausted));
});

test('runPool: a retryable result pauses every worker and retries the item, which then succeeds', async () => {
  const events: string[] = [];
  let releasePause: () => void = () => {};
  const pauses: number[] = [];
  const sleep: PoolOptions['sleep'] = (ms) => {
    pauses.push(ms);
    events.push('pause');
    return new Promise((done) => {
      releasePause = () => {
        events.push('resume');
        done();
      };
    });
  };
  const tries = new Map<string, number>();
  const pool = runPool(
    ['busy', 'b', 'c'],
    async (item, round) => {
      tries.set(item, round);
      events.push(`${item}#${round}`);
      return { retryable: item === 'busy' && round === 1 };
    },
    { ...base, concurrency: 1, sleep }
  );
  await new Promise((done) => setTimeout(done, 5));
  assert.deepEqual(events, ['busy#1', 'pause']);
  releasePause();
  const results = await pool;

  assert.deepEqual(events, ['busy#1', 'pause', 'resume', 'b#1', 'c#1', 'busy#2']);
  assert.deepEqual(pauses, [30_000]);
  assert.deepEqual(results.map((r) => [r.rounds, r.exhausted]), [[2, false], [1, false], [1, false]]);
});

test('runPool: the backoff resets after a success', async () => {
  const { sleep, pauses } = recordingSleep();
  const answers = [true, true, false, true, false];
  await runPool(
    answers.map((_, i) => i),
    async (i, round) => ({ retryable: round === 1 && answers[i] === true }),
    { ...base, concurrency: 1, sleep }
  );
  // Items 0 and 1 are busy in a row (30 s, 60 s); item 2 succeeds and resets; item 3 is busy again (30 s).
  assert.deepEqual(pauses, [30_000, 60_000, 30_000]);
});

test('runPool: an item still retryable after the last round ends exhausted with its last result', async () => {
  const { sleep, pauses } = recordingSleep();
  const results = await runPool(['always'], async () => ({ retryable: true }), { ...base, concurrency: 2, sleep });
  assert.deepEqual(results, [{ result: { retryable: true }, rounds: 4, exhausted: true }]);
  assert.deepEqual(pauses, [30_000, 60_000, 120_000, 240_000]);
});

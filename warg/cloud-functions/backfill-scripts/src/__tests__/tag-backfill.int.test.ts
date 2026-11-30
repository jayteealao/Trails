import type { Firestore } from 'firebase-admin/firestore';
import { afterAll, afterEach, beforeAll, beforeEach, describe, expect, it } from 'vitest';

import { backfillTags, type BackfillOptions, type BackfillResult } from '../tag-backfill.js';
import type { PoolOptions } from '../tag-backfill-pool.js';
import type { ArticleRow } from '../tag-backfill-report.js';
import { clearEmulator, createTestDb, destroyTestDb } from './emulator.js';
import type { TestDb } from './emulator.js';
import { AT, CONFIG, POOL, USER, dumpTree, fakeModels, seedLibrary, type FakeModels } from './tag-backfill-fixtures.js';

let testDb: TestDb;
let db: Firestore;

beforeAll(() => {
  testDb = createTestDb();
  db = testDb.db;
});

afterAll(async () => {
  await destroyTestDb(testDb);
});

beforeEach(async () => {
  await seedLibrary(db);
});

afterEach(async () => {
  await clearEmulator();
});

function options(apply: boolean, pool: PoolOptions = POOL): BackfillOptions {
  return { uid: USER, apply, limit: Number.POSITIVE_INFINITY, pageSize: 7, pool, config: CONFIG, nowMs: () => AT };
}

const run = (apply: boolean, models: FakeModels, pool?: PoolOptions): Promise<BackfillResult> =>
  backfillTags(db, options(apply, pool), models.deps);

function row(result: BackfillResult, itemId: string): ArticleRow {
  const found = result.report.rows.find((r) => r.itemId === itemId);
  if (!found) throw new Error(`no row for ${itemId}`);
  return found;
}

const decisionOf = (r: ArticleRow, tag: string) => r.scores.find((s) => s.tag === tag)?.decision;

async function docData(path: string): Promise<Record<string, unknown> | undefined> {
  return (await db.doc(path).get()).data();
}

describe('tag backfill (emulator)', () => {
  it('AC-10: a dry run writes nothing and reports every article, the totals and the cost', async () => {
    const before = await dumpTree(db);

    const result = await run(false, fakeModels());

    expect(await dumpTree(db)).toEqual(before);
    expect(result.stoppedBeforeTagging).toBe(false);
    expect(result.exhausted).toBe(0);
    const { report } = result;
    expect(report.mode).toBe('dry-run');
    expect(report.user).not.toContain(USER);
    expect(report.rows.map((r) => r.itemId)).toEqual(Array.from({ length: 20 }, (_, i) => `art${String(i + 1).padStart(2, '0')}`));
    for (const r of report.rows) {
      expect(Object.keys(r)).toEqual(expect.arrayContaining(['itemId', 'title', 'outcome', 'ran', 'manualTags', 'scores', 'writes', 'tokens', 'costUsd']));
    }

    expect(row(result, 'art06')).toMatchObject({ outcome: 'skipped', reason: 'deleted', ran: false });
    expect(row(result, 'art07')).toMatchObject({ outcome: 'skipped', reason: 'unlinked', ran: false });
    expect(row(result, 'art08')).toMatchObject({ outcome: 'skipped', reason: 'no_readability_text', ran: true });
    expect(row(result, 'art09')).toMatchObject({ outcome: 'skipped', reason: 'already_tagged', ran: false });

    expect(decisionOf(row(result, 'art03'), 'gardening')).toBe('tombstoned');
    expect(decisionOf(row(result, 'art03'), 'rust')).toBe('applied');
    expect(decisionOf(row(result, 'art04'), 'databases')).toBe('unchanged');
    expect(decisionOf(row(result, 'art05'), 'webassembly')).toBe('suggested');
    expect(row(result, 'art10').proposal).toEqual({ outcome: 'written', name: 'zig', probability: 0.95 });
    expect(row(result, 'art11').proposal).toEqual({ outcome: 'below_bar', name: 'haskell', probability: 0.6 });
    expect(row(result, 'art15').proposal).toMatchObject({ outcome: 'duplicate', name: 'gardening' });
    expect(row(result, 'art10').writes.map((w) => (w.kind === 'tag' ? `tag ${w.doc.tag}` : `vocabulary ${w.name}`))).toEqual([
      'tag zig',
      'vocabulary zig',
    ]);

    const { summary } = report;
    expect(summary.articles).toBe(20);
    expect(summary.articlesRun).toBe(17);
    expect(summary.origins.manual).toBe(8);
    expect(summary.origins.gemini).toEqual({ written: 1, below_bar: 1, duplicate: 1, rejected: 0 });
    expect(summary.origins.auto.tombstoned).toBe(1);
    expect(summary.calibration.scored).toBe(7);
    expect(summary.descriptions).toEqual({ built: 2, no_sources: 1 });
    expect(report.descriptions.find((d) => d.tag === 'rust')?.description).toBe('Articles about rust.');
    expect(summary.tokens.jevInput).toBeGreaterThan(0);
    expect(summary.tokens.geminiPrompt).toBeGreaterThan(0);
    expect(summary.costUsd.total).toBeGreaterThan(0);
    expect(summary.projection).toBeUndefined();
  });

  it('AC-10b: apply builds every description before tagging, scores with them, and writes what the dry run said', async () => {
    const dry = await run(false, fakeModels());
    const models = fakeModels();

    const applied = await run(true, models);

    const firstJev = models.calls.findIndex((c) => c.startsWith('jev:'));
    const describes = models.calls.flatMap((c, i) => (c.startsWith('describe:') ? [i] : []));
    expect(describes).toHaveLength(2);
    expect(describes.every((i) => i < firstJev)).toBe(true);
    const criteria = models.jevRequests.flatMap((r) => Object.values(r.questions).map((q) => q.criteria.true));
    expect(criteria).toContain('Articles about rust.');
    expect(criteria).toContain('Articles about databases.');
    expect((await docData(`users/${USER}/tagVocabulary/rust`))?.['description']).toBe('Articles about rust.');
    expect((await docData(`users/${USER}/tagVocabulary/cooking`))?.['description']).toBeUndefined();

    expect(applied.report.mode).toBe('apply');
    for (const dryRow of dry.report.rows) {
      expect(row(applied, dryRow.itemId).writes).toEqual(dryRow.writes);
    }
    for (const r of applied.report.rows) {
      for (const w of r.writes) {
        const path = w.kind === 'tag' ? `users/${USER}/articles/${r.itemId}/tags/${w.docId}` : `users/${USER}/tagVocabulary/${w.name}`;
        expect(await docData(path)).toEqual(w.doc);
      }
      if (r.outcome === 'tagged') {
        expect(await docData(`users/${USER}/articles/${r.itemId}/tagging/status`)).toMatchObject({ status: 'tagged', at: AT });
      }
    }
  });

  it('a busy Jev pauses the pool, the article is tagged once, and a second apply makes no Jev call', async () => {
    const pauses: number[] = [];
    const pool: PoolOptions = { ...POOL, sleep: async (ms) => void pauses.push(ms) };
    const models = fakeModels({ id: 'art02', times: 2 });

    const result = await run(true, models, pool);

    expect(pauses).toHaveLength(2);
    expect(pauses.every((ms) => ms >= POOL.baseBackoffMs)).toBe(true);
    expect(result.exhausted).toBe(0);
    expect(row(result, 'art02')).toMatchObject({ outcome: 'tagged' });
    expect(await docData(`users/${USER}/articles/art02/tagging/status`)).toMatchObject({ status: 'tagged' });
    const jevCalls = (id: string) => models.calls.filter((c) => c === `jev:${id}`).length;
    expect(jevCalls('art02')).toBe(3);
    expect(models.jevRequests.filter((r) => JSON.stringify(r.state).includes('Title art02'))).toHaveLength(1);
    for (const r of result.report.rows) {
      if (r.itemId === 'art02') continue;
      const expected = !r.ran || r.outcome === 'skipped' ? 0 : r.itemId === 'art10' || r.itemId === 'art11' ? 2 : 1;
      expect(jevCalls(r.itemId), r.itemId).toBe(expected);
    }
    expect((await docData(`users/${USER}/articles/art03/tags/art03_gardening`))?.['state']).toBe('removed');

    const again = fakeModels();
    const second = await run(true, again);
    expect(again.calls.filter((c) => c.startsWith('jev:'))).toEqual([]);
    expect(second.report.summary.outcomes['tagged'] ?? 0).toBe(0);
  });
});

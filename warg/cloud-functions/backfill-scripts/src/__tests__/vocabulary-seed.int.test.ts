import { mkdtemp, readFile, rm } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import process from 'node:process';

import type { Firestore } from 'firebase-admin/firestore';
import { afterAll, afterEach, beforeAll, describe, expect, it } from 'vitest';

import { userArticlesCollection } from '../articles.js';
import { userLabel } from '../report.js';
import { parseSeedArgs, runVocabularySeed } from '../vocabulary-seed.js';
import { clearEmulator, createTestDb, destroyTestDb } from './emulator.js';
import type { TestDb } from './emulator.js';

// Synthetic user, ids and tags only.
const USER = 'TEST_SEED_USER';
const NOW = 1_764_460_800_000;

let testDb: TestDb;
let db: Firestore;
let reportDir: string;

beforeAll(async () => {
  testDb = createTestDb();
  db = testDb.db;
  reportDir = await mkdtemp(join(tmpdir(), 'vocabulary-seed-'));
});

afterAll(async () => {
  await destroyTestDb(testDb);
  await rm(reportDir, { recursive: true, force: true });
});

afterEach(async () => {
  await clearEmulator();
});

async function seedTags(itemId: string, tags: string[]): Promise<void> {
  const article = userArticlesCollection(db, USER).doc(itemId);
  await article.set({ url: `https://example.com/${itemId}` });
  for (const tag of tags) {
    await article.collection('tags').doc(`${itemId}_${tag}`).set({ itemId, tag, state: 'applied', origin: 'manual', updatedAt: 1 });
  }
}

const vocabularyNames = async () =>
  (await db.collection('users').doc(USER).collection('tagVocabulary').get()).docs.map((doc) => doc.id).sort();

function args(extra: string[] = [], report = 'report.json') {
  return parseSeedArgs(['--user', USER, '--report', join(reportDir, report), ...extra]);
}

describe('seed-vocabulary script (emulator)', () => {
  it('a dry run writes no doc and writes the report with the user only as a label', async () => {
    await seedTags('a1', ['rust', 'databases']);

    const result = await runVocabularySeed(db, args([], 'dry.json'), { nowMs: () => NOW });

    expect(result.mode).toBe('dry-run');
    expect(result.wouldCreate).toEqual(['databases', 'rust']);
    expect(await vocabularyNames()).toEqual([]);
    const text = await readFile(join(reportDir, 'dry.json'), 'utf8');
    expect(text).not.toContain(USER);
    expect(JSON.parse(text)).toMatchObject({
      mode: 'dry-run',
      user: userLabel(USER),
      result: { articlesScanned: 1, distinctNames: 2, wouldCreate: ['databases', 'rust'], created: [] },
    });
  });

  it('--apply creates the entries and a second --apply creates none', async () => {
    await seedTags('a1', ['rust']);
    await seedTags('a2', ['databases', 'rust']);

    const first = await runVocabularySeed(db, args(['--apply']), { nowMs: () => NOW });
    expect(first.created).toEqual(['databases', 'rust']);
    expect(await vocabularyNames()).toEqual(['databases', 'rust']);

    const second = await runVocabularySeed(db, args(['--apply']), { nowMs: () => NOW });
    expect(second.created).toHaveLength(0);
    expect(second.kept.approved).toBe(2);
  });

  it('--limit 1 scans one article', async () => {
    await seedTags('a1', ['rust']);
    await seedTags('a2', ['databases']);

    const result = await runVocabularySeed(db, args(['--limit', '1']), { nowMs: () => NOW });

    expect(result.articlesScanned).toBe(1);
    expect(result.wouldCreate).toEqual(['rust']);
  });

  it('refuses to start without a user', () => {
    const saved = process.env['BACKFILL_USER_ID'];
    delete process.env['BACKFILL_USER_ID'];
    try {
      expect(() => parseSeedArgs(['--apply'])).toThrow(/--user/);
      expect(() => parseSeedArgs(['--user', USER, '--report'])).toThrow(/--report/);
    } finally {
      if (saved !== undefined) process.env['BACKFILL_USER_ID'] = saved;
    }
  });
});

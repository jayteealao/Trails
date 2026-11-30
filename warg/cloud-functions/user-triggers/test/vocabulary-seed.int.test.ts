import type { DocumentSnapshot, Firestore } from 'firebase-admin/firestore';
import { afterAll, afterEach, beforeAll, describe, expect, it } from 'vitest';

import { handleArticleTagWritten, handleSharedArticleReadable } from '../src/tagging/triggers.js';
import { seedVocabulary } from '../src/tagging/vocabulary-seed.js';
import { clearEmulator, createTestDb, destroyTestDb } from './emulator.js';
import type { TestDb } from './emulator.js';
import { fakeGemini, fakeJev, fakeText, testConfig } from './tagging-fakes.js';

// Synthetic users, ids and tags only. Reader U1 has live articles tagged
// rust (a legacy doc), databases (applied by hand), cooking (applied on one
// article and removed on another), ethics (removed only), zig (suggested
// only), two names that cannot be a doc id, and a deleted article. U2 has
// rust. The Jev reply is fixtures/jev-mixed-response.json (rust 0.92,
// databases 0.61, cooking 0.2).
const U1 = 'userSeedOne';
const U2 = 'userSeedTwo';
const SHARED = 'sharedSEED01';
const READ_ITEM = 'itemSEED0009';
const GCS_PATH = 'gs://test-bucket/archives/sharedSEED01/readability/output.md.gz';
const NOW = 1_764_460_800_000;

let testDb: TestDb;
let db: Firestore;

beforeAll(() => {
  testDb = createTestDb();
  db = testDb.db;
});

afterAll(async () => {
  await destroyTestDb(testDb);
});

afterEach(async () => {
  await clearEmulator();
});

type Doc = Record<string, unknown>;

const userArticle = (uid: string, itemId: string) => db.collection('users').doc(uid).collection('articles').doc(itemId);
const vocabulary = (uid: string) => db.collection('users').doc(uid).collection('tagVocabulary');

async function tagArticle(uid: string, itemId: string, article: Doc, tags: Doc[]): Promise<void> {
  await userArticle(uid, itemId).set(article);
  for (const tag of tags) {
    await userArticle(uid, itemId).collection('tags').doc(`${itemId}_${String(tag['tag'])}`).set({ itemId, updatedAt: 1, ...tag });
  }
}

async function seedLibrary(): Promise<void> {
  const live = { url: 'https://example.com/a' };
  await tagArticle(U1, 'itemSEED0001', live, [
    { tag: 'rust', sortId: null, type: null },
    { tag: 'cooking', state: 'applied', origin: 'manual' },
  ]);
  await tagArticle(U1, 'itemSEED0002', live, [
    { tag: 'databases', state: 'applied', origin: 'manual' },
    { tag: 'cooking', state: 'removed', origin: 'manual' },
    { tag: 'ethics', state: 'removed', origin: 'auto', probability: 0.8 },
  ]);
  await tagArticle(U1, 'itemSEED0003', live, [
    { tag: 'zig', state: 'suggested', origin: 'gemini', probability: 0.93 },
    { tag: '__x__', state: 'applied', origin: 'manual' },
    { tag: ' ', state: 'applied', origin: 'manual' },
  ]);
  await tagArticle(U1, 'itemSEED0004', { ...live, deletedAt: 5 }, [{ tag: 'deleted-only', state: 'applied', origin: 'manual' }]);
  await tagArticle(U2, 'itemSEED0005', live, [{ tag: 'rust', state: 'applied', origin: 'manual' }]);
}

/** Every doc under users/ (the collections a seed could touch) with its update time. */
async function dumpUsers(): Promise<Record<string, { data: Doc | undefined; updateTime: string | undefined }>> {
  const dump: Record<string, { data: Doc | undefined; updateTime: string | undefined }> = {};
  for (const group of ['articles', 'tags', 'tagVocabulary', 'tagging']) {
    for (const doc of (await db.collectionGroup(group).get()).docs) {
      if (!doc.ref.path.startsWith('users/')) continue;
      dump[doc.ref.path] = { data: doc.data(), updateTime: doc.updateTime?.toDate().toISOString() };
    }
  }
  return dump;
}

async function entries(uid: string): Promise<Record<string, Doc>> {
  const snap = await vocabulary(uid).get();
  return Object.fromEntries(snap.docs.map((doc) => [doc.id, doc.data()]));
}

function sameDoc(a: DocumentSnapshot, b: DocumentSnapshot): void {
  expect(b.data()).toEqual(a.data());
  expect(a.updateTime && b.updateTime && a.updateTime.isEqual(b.updateTime)).toBe(true);
}

const approved = (name: string) => ({ name, state: 'approved', origin: 'manual', createdAt: NOW, updatedAt: NOW });

describe('vocabulary seed on the emulator', () => {
  it('AC 1 and 3: a dry run writes nothing; apply creates one approved entry per applied name', async () => {
    await seedLibrary();
    const before = await dumpUsers();

    const plan = await seedVocabulary(db, U1, { apply: false, nowMs: () => NOW });

    expect(await dumpUsers()).toEqual(before);
    expect(plan).toMatchObject({
      mode: 'dry-run',
      articlesScanned: 4,
      articlesDeleted: 1,
      distinctNames: 3,
      wouldCreate: ['cooking', 'databases', 'rust'],
      created: [],
      unusable: 2,
      tombstoneOnly: 1,
      suggestedOnly: 1,
    });

    const applied = await seedVocabulary(db, U1, { apply: true, nowMs: () => NOW });

    expect(applied.created).toEqual(['cooking', 'databases', 'rust']);
    expect(await entries(U1)).toEqual({ cooking: approved('cooking'), databases: approved('databases'), rust: approved('rust') });
    expect(await entries(U2)).toEqual({});
  });

  it('AC 2: a second run changes no document', async () => {
    await seedLibrary();
    await seedVocabulary(db, U1, { apply: true, nowMs: () => NOW });
    const before = await dumpUsers();

    const again = await seedVocabulary(db, U1, { apply: true, nowMs: () => NOW + 1 });

    expect(again.created).toEqual([]);
    expect(again.wouldCreate).toEqual([]);
    expect(again.kept).toEqual({ approved: 3, pending: 0, other: 0 });
    expect(await dumpUsers()).toEqual(before);
  });

  it('AC 2: an existing pending or described entry keeps its state and description', async () => {
    await seedLibrary();
    await vocabulary(U1).doc('rust').set({ name: 'rust', state: 'pending', origin: 'gemini', description: 'Rust the language', createdAt: 1, updatedAt: 1 });
    await vocabulary(U1).doc('databases').set({ name: 'databases', state: 'approved', origin: 'manual', description: 'Data stores', createdAt: 2, updatedAt: 2 });
    const rustBefore = await vocabulary(U1).doc('rust').get();
    const databasesBefore = await vocabulary(U1).doc('databases').get();

    const result = await seedVocabulary(db, U1, { apply: true, nowMs: () => NOW });

    expect(result.created).toEqual(['cooking']);
    expect(result.kept).toEqual({ approved: 1, pending: 1, other: 0 });
    sameDoc(rustBefore, await vocabulary(U1).doc('rust').get());
    sameDoc(databasesBefore, await vocabulary(U1).doc('databases').get());
  });

  it('AC 3: no entry for a tombstone-only, suggested-only or deleted-article name', async () => {
    await seedLibrary();
    await seedVocabulary(db, U1, { apply: true, nowMs: () => NOW });

    const names = Object.keys(await entries(U1));
    for (const name of ['ethics', 'zig', 'deleted-only', '__x__', ' ']) expect(names).not.toContain(name);
  });

  it('AC 4: after the seed, a tagging run scores the seeded tags with no Gemini fallback', async () => {
    await seedLibrary();
    await seedVocabulary(db, U1, { apply: true, nowMs: () => NOW });
    const shared = {
      item_id: SHARED,
      url: 'https://example.com/borrow-checker',
      status: 'complete',
      metadata: { title: 'Notes on the borrow checker' },
      archives: { rendered: { status: 'success' }, readability: { status: 'success', gcs_path: GCS_PATH } },
    };
    await db.collection('articles').doc(SHARED).set(shared);
    await userArticle(U1, READ_ITEM).set({ url: 'https://example.com/borrow-checker', canonicalId: SHARED });
    const jev = fakeJev({ anyFit: 0.9 });
    const gemini = fakeGemini();

    const runs = await handleSharedArticleReadable(
      { db, articleId: SHARED, before: { archives: { readability: { status: 'pending' } } }, after: shared, eventTimeMs: Date.now() },
      { config: () => testConfig(), askJev: jev.askJev, askGemini: gemini.askGemini, loadText: fakeText().loadText }
    );

    expect(runs).toHaveLength(1);
    expect((await userArticle(U1, READ_ITEM).collection('tagging').doc('status').get()).data()).toMatchObject({ status: 'tagged' });
    expect(jev.requests).toHaveLength(1);
    const asked = Object.values(jev.requests[0]?.questions ?? {})
      .map((question) => /^Does the tag "(.*)" fit `article`\?$/.exec(question.instructions)?.[1])
      .filter((name) => name !== undefined)
      .sort();
    expect(asked).toEqual(['cooking', 'databases', 'rust']);
    const tags = Object.fromEntries((await userArticle(U1, READ_ITEM).collection('tags').get()).docs.map((doc) => [doc.data()['tag'], doc.data()]));
    expect(tags['rust']).toMatchObject({ state: 'applied', origin: 'auto', probability: 0.92 });
    expect(tags['databases']).toMatchObject({ state: 'suggested', origin: 'auto', probability: 0.61 });
    expect(tags['cooking']).toBeUndefined();
    expect(gemini.fetches()).toBe(0);
  });

  it('AC 5: a new manual tag gets an approved entry, and an existing entry is never written', async () => {
    const item = 'itemSEED0010';
    const write = (after: Doc | undefined, before?: Doc) =>
      handleArticleTagWritten({ db, userId: U1, itemId: item, before, after, eventTimeMs: Date.now() }, { nowMs: () => NOW });
    await vocabulary(U1).doc('rust').set({ name: 'rust', state: 'pending', origin: 'gemini', createdAt: 1, updatedAt: 1 });
    const rustBefore = await vocabulary(U1).doc('rust').get();

    expect(await write({ itemId: item, tag: 'go', state: 'applied', origin: 'manual', updatedAt: 1 })).toBe('created');
    expect((await vocabulary(U1).doc('go').get()).data()).toEqual(approved('go'));
    const goBefore = await vocabulary(U1).doc('go').get();

    expect(await write({ itemId: item, tag: 'rust', state: 'applied', origin: 'manual', updatedAt: 1 })).toBe('kept');
    sameDoc(rustBefore, await vocabulary(U1).doc('rust').get());

    expect(await write({ itemId: item, tag: 'kotlin', state: 'applied', origin: 'auto', probability: 0.9, updatedAt: 1 })).toBeUndefined();
    expect(await write({ itemId: item, tag: 'swift', state: 'suggested', origin: 'auto', probability: 0.6, updatedAt: 1 })).toBeUndefined();
    expect((await vocabulary(U1).doc('kotlin').get()).exists).toBe(false);
    expect((await vocabulary(U1).doc('swift').get()).exists).toBe(false);

    // The same event delivered again finds the entry and writes nothing.
    expect(await write({ itemId: item, tag: 'go', state: 'applied', origin: 'manual', updatedAt: 1 })).toBe('kept');
    sameDoc(goBefore, await vocabulary(U1).doc('go').get());
    expect(Object.keys(await entries(U1)).sort()).toEqual(['go', 'rust']);
  });
});

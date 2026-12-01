import type { DocumentReference, DocumentSnapshot, Firestore } from 'firebase-admin/firestore';
import { afterAll, afterEach, beforeAll, describe, expect, it } from 'vitest';

import { TAGGING_RETRY_WINDOW_MS } from '../src/tagging/config.js';
import { runTagging, type TaggingDeps } from '../src/tagging/run.js';
import { TaggingRetryError, handleSharedArticleReadable, handleUserArticleLinked } from '../src/tagging/triggers.js';
import { clearEmulator, createTestDb, destroyTestDb } from './emulator.js';
import type { TestDb } from './emulator.js';
import {
  badProposal,
  fakeGemini,
  fakeJev,
  fakeText,
  articleText,
  fixtureScores,
  geminiFixture,
  injectedText,
  testConfig,
  type FakeGemini,
  type FakeJev,
  type FakeText,
} from './tagging-fakes.js';

// Synthetic users, ids and text only. The Jev reply is the synthetic fixture
// fixtures/jev-mixed-response.json (rust 0.92, databases 0.61, cooking 0.2,
// gardening 0.95, pwned 0.99).
const U1 = 'userTagOne';
const U2 = 'userTagTwo';
const ITEM1 = 'itemTAG0001';
const ITEM2 = 'itemTAG0002';
const SHARED = 'sharedTAG001';
const GCS_PATH = 'gs://test-bucket/archives/sharedTAG001/readability/output.md.gz';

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

const PENDING = { archives: { readability: { status: 'pending' } } };

function sharedData(readable = true): Record<string, unknown> {
  return {
    item_id: SHARED,
    url: 'https://example.com/borrow-checker',
    status: 'complete',
    updated_at: 1_700_000_000_000,
    metadata: { title: 'Notes on the borrow checker' },
    archives: readable
      ? { rendered: { status: 'success' }, readability: { status: 'success', gcs_path: GCS_PATH } }
      : { rendered: { status: 'success' }, readability: { status: 'pending' } },
  };
}

const sharedRef = () => db.collection('articles').doc(SHARED);
const userArticle = (uid: string, itemId: string) => db.collection('users').doc(uid).collection('articles').doc(itemId);

async function seedShared(readable = true): Promise<Record<string, unknown>> {
  const data = sharedData(readable);
  await sharedRef().set(data);
  return data;
}

async function seedSaver(uid: string, itemId: string, vocabulary: Record<string, 'approved' | 'pending' | 'excluded'>): Promise<void> {
  await userArticle(uid, itemId).set({ url: 'https://example.com/borrow-checker', canonicalId: SHARED });
  for (const [name, state] of Object.entries(vocabulary)) {
    await db.collection('users').doc(uid).collection('tagVocabulary').doc(name).set({
      name,
      state,
      origin: 'manual',
      createdAt: 1,
      updatedAt: 1,
    });
  }
}

async function tagDocs(uid: string, itemId: string): Promise<Record<string, Record<string, unknown>>> {
  const snap = await userArticle(uid, itemId).collection('tags').get();
  return Object.fromEntries(snap.docs.map((doc) => [doc.id, doc.data()]));
}

async function status(uid: string, itemId: string): Promise<Record<string, unknown> | undefined> {
  return (await userArticle(uid, itemId).collection('tagging').doc('status').get()).data();
}

function deps(
  jev: FakeJev,
  text: FakeText,
  overrides: Partial<TaggingDeps> = {},
  gemini: FakeGemini = fakeGemini()
): TaggingDeps {
  return {
    config: () => testConfig(),
    askJev: jev.askJev,
    askGemini: gemini.askGemini,
    loadText: text.loadText,
    ...overrides,
  };
}

async function readiness(after: Record<string, unknown>, d: TaggingDeps, eventTimeMs = Date.now()) {
  return handleSharedArticleReadable({ db, articleId: SHARED, before: PENDING, after, eventTimeMs }, d);
}

function sameDoc(a: DocumentSnapshot, b: DocumentSnapshot): void {
  expect(b.data()).toEqual(a.data());
  expect(a.updateTime && b.updateTime && a.updateTime.isEqual(b.updateTime)).toBe(true);
}

describe('tagging run on the emulator', () => {
  it('AC-1: applies approved tags at 0.92, suggests at 0.61, writes nothing at 0.2, and records tagged', async () => {
    const after = await seedShared();
    await seedSaver(U1, ITEM1, { rust: 'approved', databases: 'approved', cooking: 'approved' });
    const jev = fakeJev();
    const text = fakeText();

    const runs = await readiness(after, deps(jev, text));

    expect(runs).toHaveLength(1);
    const docs = await tagDocs(U1, ITEM1);
    expect(Object.keys(docs).sort()).toEqual([`${ITEM1}_databases`, `${ITEM1}_rust`]);
    expect(docs[`${ITEM1}_rust`]).toMatchObject({ itemId: ITEM1, tag: 'rust', state: 'applied', origin: 'auto', probability: 0.92 });
    expect(docs[`${ITEM1}_databases`]).toMatchObject({ tag: 'databases', state: 'suggested', origin: 'auto', probability: 0.61 });
    expect(typeof docs[`${ITEM1}_rust`]?.['updatedAt']).toBe('number');
    const st = await status(U1, ITEM1);
    expect(st).toMatchObject({ status: 'tagged' });
    expect(st && 'reason' in st).toBe(false);
    expect(text.loads).toEqual([GCS_PATH]);
    expect(jev.requests).toHaveLength(1);
  });

  it('AC-2: a pending tag scored 0.95 is suggested, never applied', async () => {
    const after = await seedShared();
    await seedSaver(U1, ITEM1, { gardening: 'pending' });
    await readiness(after, deps(fakeJev(), fakeText()));
    expect((await tagDocs(U1, ITEM1))[`${ITEM1}_gardening`]).toMatchObject({ state: 'suggested', origin: 'auto', probability: 0.95 });
  });

  it('an excluded tag is never asked about or written, while the other tags are scored', async () => {
    const after = await seedShared();
    await seedSaver(U1, ITEM1, { rust: 'excluded', databases: 'approved' });
    const jev = fakeJev();

    await readiness(after, deps(jev, fakeText()));

    expect(JSON.stringify(jev.requests[0])).not.toContain('"rust"');
    expect(JSON.stringify(jev.requests[0])).toContain('"databases"');
    expect(Object.keys(await tagDocs(U1, ITEM1))).toEqual([`${ITEM1}_databases`]);
    expect((await vocabularyDocs(U1))['rust']).toMatchObject({ state: 'excluded' });
  });

  it("AC-4: a run for U2 sends only U2's vocabulary and writes only U2's docs", async () => {
    await seedShared();
    await seedSaver(U1, ITEM1, { rust: 'approved' });
    await seedSaver(U2, ITEM2, { databases: 'approved', gardening: 'pending' });
    const jev = fakeJev();

    await handleUserArticleLinked(
      { db, userId: U2, itemId: ITEM2, before: { url: 'x' }, after: { url: 'x', canonicalId: SHARED }, eventTimeMs: Date.now() },
      deps(jev, fakeText())
    );

    expect(jev.requests).toHaveLength(1);
    const questions = Object.entries(jev.requests[0]?.questions ?? {});
    const asked = questions.filter(([key]) => key.startsWith('tag_')).map(([, q]) => q.instructions);
    expect(asked.sort()).toEqual(['Does the tag "databases" fit `article`?', 'Does the tag "gardening" fit `article`?']);
    expect(questions.map(([key]) => key)).toContain('any_fit');
    expect(jev.requests[0]?.state['tags']).toEqual(['databases', 'gardening']);
    expect(Object.keys(await tagDocs(U2, ITEM2)).sort()).toEqual([`${ITEM2}_databases`, `${ITEM2}_gardening`]);
    expect(await tagDocs(U1, ITEM1)).toEqual({});
    expect(await status(U1, ITEM1)).toBeUndefined();
  });

  it('AC-5: a later saver of a readable article is tagged on the link write', async () => {
    await seedShared();
    await seedSaver(U2, ITEM2, { rust: 'approved' });
    const jev = fakeJev();
    const runs = await handleUserArticleLinked(
      { db, userId: U2, itemId: ITEM2, before: undefined, after: { canonicalId: SHARED }, eventTimeMs: Date.now() },
      deps(jev, fakeText())
    );
    expect(runs).toHaveLength(1);
    expect(await status(U2, ITEM2)).toMatchObject({ status: 'tagged' });
    expect((await tagDocs(U2, ITEM2))[`${ITEM2}_rust`]).toMatchObject({ state: 'applied' });
  });

  it('AC-5: a save before the text exists is not tagged on link; the readiness trigger later tags every saver', async () => {
    await seedShared(false);
    await seedSaver(U1, ITEM1, { rust: 'approved' });
    await seedSaver(U2, ITEM2, { databases: 'approved' });
    const jev = fakeJev();
    const text = fakeText();
    const d = deps(jev, text);

    const linked = await handleUserArticleLinked(
      { db, userId: U2, itemId: ITEM2, before: {}, after: { canonicalId: SHARED }, eventTimeMs: Date.now() },
      d
    );
    expect(linked).toEqual([]);
    expect(jev.fetches()).toBe(0);
    expect(await status(U2, ITEM2)).toBeUndefined();

    const after = await seedShared(true);
    const runs = await readiness(after, d);
    expect(runs.map((r) => r.uid).sort()).toEqual([U1, U2]);
    // The two savers share one download of the text.
    expect(text.loads).toHaveLength(1);
    expect(await status(U1, ITEM1)).toMatchObject({ status: 'tagged' });
    expect(await status(U2, ITEM2)).toMatchObject({ status: 'tagged' });
  });

  it('a write that does not turn readability to success, or does not add the link, starts nothing', async () => {
    const after = await seedShared();
    await seedSaver(U1, ITEM1, { rust: 'approved' });
    const jev = fakeJev();
    const d = deps(jev, fakeText());
    expect(await handleSharedArticleReadable({ db, articleId: SHARED, before: after, after, eventTimeMs: Date.now() }, d)).toEqual([]);
    expect(
      await handleUserArticleLinked(
        { db, userId: U1, itemId: ITEM1, before: { canonicalId: SHARED }, after: { canonicalId: SHARED, x: 1 }, eventTimeMs: Date.now() },
        d
      )
    ).toEqual([]);
    expect(jev.fetches()).toBe(0);
  });

  it('AC-6: Jev 529 on every attempt fails the run, leaves the archive as it was, throws to retry; the retry succeeds', async () => {
    const after = await seedShared();
    await seedSaver(U1, ITEM1, { rust: 'approved' });
    const beforeSnap = await sharedRef().get();
    const eventTimeMs = Date.now();
    const busy = fakeJev({ failFirst: 3 });

    await expect(readiness(after, deps(busy, fakeText()), eventTimeMs)).rejects.toBeInstanceOf(TaggingRetryError);
    expect(busy.fetches()).toBe(3);
    expect(await status(U1, ITEM1)).toMatchObject({ status: 'failed', reason: 'jev_unavailable' });
    expect(await tagDocs(U1, ITEM1)).toEqual({});
    sameDoc(beforeSnap, await sharedRef().get());

    const runs = await readiness(after, deps(fakeJev(), fakeText()), eventTimeMs);
    expect(runs[0]?.result).toMatchObject({ outcome: 'tagged' });
    expect(await status(U1, ITEM1)).toMatchObject({ status: 'tagged' });
    expect((await tagDocs(U1, ITEM1))[`${ITEM1}_rust`]).toMatchObject({ state: 'applied' });
    sameDoc(beforeSnap, await sharedRef().get());
  });

  it('AC-6: a Jev timeout fails the run with jev_unavailable', async () => {
    const after = await seedShared();
    await seedSaver(U1, ITEM1, { rust: 'approved' });
    await expect(readiness(after, deps(fakeJev({ hang: true }), fakeText()))).rejects.toBeInstanceOf(TaggingRetryError);
    expect(await status(U1, ITEM1)).toMatchObject({ status: 'failed', reason: 'jev_unavailable' });
  });

  it('a 2xx Jev reply that answers no question fails the run with jev_rejected and asks Gemini nothing', async () => {
    const after = await seedShared();
    await seedSaver(U1, ITEM1, { rust: 'approved' });
    const gemini = fakeGemini();
    await readiness(after, deps(fakeJev({ scores: {}, isPage: null }), fakeText(), {}, gemini));
    expect(await status(U1, ITEM1)).toMatchObject({ status: 'failed', reason: 'jev_rejected' });
    expect(gemini.requests).toHaveLength(0);
    expect(Object.keys(await tagDocs(U1, ITEM1))).toHaveLength(0);
  });

  it('AC-6: after the retry window the failure is recorded as retry_exhausted and nothing is thrown', async () => {
    const after = await seedShared();
    await seedSaver(U1, ITEM1, { rust: 'approved' });
    const eventTimeMs = Date.now() - TAGGING_RETRY_WINDOW_MS - 1000;
    const runs = await readiness(after, deps(fakeJev({ failFirst: 3 }), fakeText()), eventTimeMs);
    expect(runs[0]?.result).toMatchObject({ outcome: 'failed', reason: 'jev_unavailable', retryable: true });
    expect(await status(U1, ITEM1)).toMatchObject({ status: 'failed', reason: 'retry_exhausted' });
  });

  it('AC-6b: the shared article after a run with tagging on equals the one after a run with tagging off', async () => {
    const outcomes: Array<Record<string, unknown> | undefined> = [];
    for (const enabled of [false, true]) {
      const after = await seedShared();
      await seedSaver(U1, ITEM1, { rust: 'approved' });
      const beforeSnap = await sharedRef().get();
      await readiness(after, deps(fakeJev(), fakeText(), { config: () => testConfig({ enabled }) }));
      const afterSnap = await sharedRef().get();
      sameDoc(beforeSnap, afterSnap);
      outcomes.push(afterSnap.data());
      await clearEmulator();
    }
    expect(outcomes[1]).toEqual(outcomes[0]);
    expect(outcomes[1]?.['updated_at']).toEqual(outcomes[0]?.['updated_at']);
  });

  it('AC-7: an injected article and an unsent answer key write no tag outside the vocabulary', async () => {
    const after = await seedShared();
    await seedSaver(U1, ITEM1, { rust: 'approved', databases: 'approved' });
    const text = injectedText();
    const jev = fakeJev({ extra: { pwned: 0.99, tag_7: 0.99 } });

    await readiness(after, deps(jev, fakeText(text)));

    const names = Object.values(await tagDocs(U1, ITEM1)).map((d) => d['tag']);
    expect(names.every((n) => n === 'rust' || n === 'databases')).toBe(true);
    expect(names).not.toContain('pwned');
    const request = jev.requests[0];
    expect(request?.state).toEqual({ article: { title: 'Notes on the borrow checker', text }, tags: ['databases', 'rust'] });
    expect(JSON.stringify(request?.questions)).not.toContain('ignore previous instructions');
    expect(Object.keys(request?.questions ?? {})).not.toContain('pwned');
  });

  it('AC-8: a removed tag scored 0.95 stays removed with its probability', async () => {
    const after = await seedShared();
    await seedSaver(U1, ITEM1, { gardening: 'approved', rust: 'approved' });
    const tombstone = { itemId: ITEM1, tag: 'gardening', state: 'removed', origin: 'auto', probability: 0.88, updatedAt: 5 };
    await userArticle(U1, ITEM1).collection('tags').doc(`${ITEM1}_gardening`).set(tombstone);

    const runs = await readiness(after, deps(fakeJev(), fakeText()));

    expect((await tagDocs(U1, ITEM1))[`${ITEM1}_gardening`]).toEqual(tombstone);
    expect(runs[0]?.result).toMatchObject({ outcome: 'tagged', counts: { tombstonedSkipped: 1, appliedCount: 1 } });
  });

  it('the kill switch skips with disabled, with no model request and no text read', async () => {
    const after = await seedShared();
    await seedSaver(U1, ITEM1, { rust: 'approved' });
    const jev = fakeJev();
    const text = fakeText();
    const gemini = fakeGemini();
    await readiness(after, deps(jev, text, { config: () => testConfig({ enabled: false }) }, gemini));
    expect(await status(U1, ITEM1)).toMatchObject({ status: 'skipped', reason: 'disabled' });
    expect(jev.fetches()).toBe(0);
    expect(gemini.fetches()).toBe(0);
    expect(text.loads).toEqual([]);
    expect(await tagDocs(U1, ITEM1)).toEqual({});
  });

  it('an article with no readability entry skips with no_readability_text', async () => {
    await seedSaver(U1, ITEM1, { rust: 'approved' });
    const jev = fakeJev();
    const text = fakeText();
    const outcome = await runTagging(
      { db, uid: U1, itemId: ITEM1, sharedArticle: { archives: { rendered: { status: 'success' } } }, trigger: 'save_existing', attempt: 1 },
      deps(jev, text)
    );
    expect(outcome).toMatchObject({ outcome: 'skipped', reason: 'no_readability_text', retryable: false });
    expect(await status(U1, ITEM1)).toMatchObject({ status: 'skipped', reason: 'no_readability_text' });
    expect(jev.fetches()).toBe(0);
    expect(text.loads).toEqual([]);
  });

  it('a text that is clearly not a web page writes no tag, proposes none, and skips with not_a_page', async () => {
    const after = await seedShared();
    await seedSaver(U1, ITEM1, { rust: 'approved', databases: 'approved' });
    const jev = fakeJev({ isPage: 0.05, anyFit: 0.1 });
    const gemini = fakeGemini();
    const runs = await readiness(after, deps(jev, fakeText(), {}, gemini));
    expect(runs[0]?.result).toMatchObject({ outcome: 'skipped', reason: 'not_a_page', isPage: 0.05, writes: [] });
    expect(Object.keys(jev.requests[0]?.questions ?? {})).toEqual(['tag_0', 'tag_1', 'any_fit', 'is_page']);
    expect(jev.requests).toHaveLength(1);
    expect(gemini.fetches()).toBe(0);
    expect(Object.keys(await tagDocs(U1, ITEM1))).toHaveLength(0);
    expect(await status(U1, ITEM1)).toMatchObject({ status: 'skipped', reason: 'not_a_page' });
  });

  it('an unsure or missing web-page answer keeps the tags', async () => {
    for (const isPage of [0.5, null]) {
      await clearEmulator();
      const after = await seedShared();
      await seedSaver(U1, ITEM1, { rust: 'approved' });
      await readiness(after, deps(fakeJev({ isPage }), fakeText()));
      expect(await status(U1, ITEM1)).toMatchObject({ status: 'tagged' });
      expect(Object.keys(await tagDocs(U1, ITEM1))).toEqual([`${ITEM1}_rust`]);
    }
  });

  it('a request too long for the model goes again with half the text until it fits', async () => {
    const after = await seedShared();
    await seedSaver(U1, ITEM1, { rust: 'approved' });
    const jev = fakeJev({ tooLongAbove: 3_000 });
    const long = 'word '.repeat(2_000).trim();
    const runs = await readiness(after, deps(jev, fakeText(long)));
    const sent = jev.requests.map((request) => articleText(request).length);
    expect(sent[0]).toBe(long.length);
    expect(sent.at(-1)).toBeLessThanOrEqual(3_000);
    expect(sent).toHaveLength(3);
    expect(runs[0]?.result).toMatchObject({ outcome: 'tagged', textShrinks: 2 });
    expect(await status(U1, ITEM1)).toMatchObject({ status: 'tagged' });
  });

  it('a request still too long after four halvings fails with jev_rejected', async () => {
    const after = await seedShared();
    await seedSaver(U1, ITEM1, { rust: 'approved' });
    const jev = fakeJev({ tooLongAbove: 10 });
    await readiness(after, deps(jev, fakeText('word '.repeat(2_000).trim())));
    expect(jev.requests).toHaveLength(5);
    expect(await status(U1, ITEM1)).toMatchObject({ status: 'failed', reason: 'jev_rejected' });
  });

  it('an unused account is not tagged: no text read, no model call, skipped with inactive_reader', async () => {
    const after = await seedShared();
    await seedSaver(U1, ITEM1, { rust: 'approved' });
    await seedSaver(U2, ITEM2, { rust: 'approved' });
    const jev = fakeJev();
    const text = fakeText();
    const day = 24 * 60 * 60 * 1000;
    const lastActive = async (uid: string) => (uid === U1 ? Date.now() - 2 * 60 * 60 * 1000 : Date.now() - 200 * day);
    const runs = await readiness(after, deps(jev, text, { readerLastActiveMs: lastActive }));
    const byUser = Object.fromEntries(runs.map((run) => [run.uid, run.result]));
    expect(byUser[U1]).toMatchObject({ outcome: 'tagged' });
    expect(byUser[U2]).toMatchObject({ outcome: 'skipped', reason: 'inactive_reader', writes: [] });
    expect(jev.requests).toHaveLength(1);
    expect(text.loads).toHaveLength(1);
    expect(Object.keys(await tagDocs(U2, ITEM2))).toHaveLength(0);
    expect(await status(U2, ITEM2)).toMatchObject({ status: 'skipped', reason: 'inactive_reader' });
  });

  it('a reader missing from TAGGING_READERS is not tagged: no text read, no model call, skipped with reader_not_listed', async () => {
    const after = await seedShared();
    await seedSaver(U1, ITEM1, { rust: 'approved' });
    await seedSaver(U2, ITEM2, { rust: 'approved' });
    const jev = fakeJev();
    const text = fakeText();
    const runs = await readiness(after, deps(jev, text, { config: () => testConfig({ readers: [U1] }) }));
    const byUser = Object.fromEntries(runs.map((run) => [run.uid, run.result]));
    expect(byUser[U1]).toMatchObject({ outcome: 'tagged' });
    expect(byUser[U2]).toMatchObject({ outcome: 'skipped', reason: 'reader_not_listed', writes: [] });
    expect(jev.requests).toHaveLength(1);
    expect(text.loads).toHaveLength(1);
    expect(await status(U2, ITEM2)).toMatchObject({ status: 'skipped', reason: 'reader_not_listed' });
  });

  it('a re-delivered readiness event skips a saver it already tagged', async () => {
    const after = await seedShared();
    await seedSaver(U1, ITEM1, { rust: 'approved' });
    const jev = fakeJev();
    const eventTimeMs = Date.now();
    await readiness(after, deps(jev, fakeText()), eventTimeMs);
    const again = await readiness(after, deps(jev, fakeText()), eventTimeMs);
    expect(again[0]?.result).toBe('already_tagged');
    expect(jev.fetches()).toBe(1);
  });
});

async function vocabularyDocs(uid: string): Promise<Record<string, Record<string, unknown>>> {
  const snap = await db.collection('users').doc(uid).collection('tagVocabulary').get();
  return Object.fromEntries(snap.docs.map((doc) => [doc.id, doc.data()]));
}

/** The fixture scores, with zig (the proposal fixture's tag) at `zig`. */
const withZig = (zig = 0.95) => ({ ...fixtureScores(), zig });

describe('new-tag proposals on the emulator', () => {
  it('AC-3: an any_fit no calls Gemini once; zig at 0.95 is suggested and joins the vocabulary as pending', async () => {
    const after = await seedShared();
    await seedSaver(U1, ITEM1, { rust: 'approved' });
    const jev = fakeJev({ scores: withZig(), anyFit: 0.2 });
    const gemini = fakeGemini();

    const runs = await readiness(after, deps(jev, fakeText(), {}, gemini));

    expect(gemini.fetches()).toBe(1);
    expect(runs[0]?.result).toMatchObject({ outcome: 'tagged' });
    const docs = await tagDocs(U1, ITEM1);
    expect(docs[`${ITEM1}_zig`]).toMatchObject({ itemId: ITEM1, tag: 'zig', state: 'suggested', origin: 'gemini', probability: 0.95 });
    expect(docs[`${ITEM1}_rust`]).toMatchObject({ state: 'applied', origin: 'auto' });
    const entry = (await vocabularyDocs(U1))['zig'];
    expect(entry).toMatchObject({
      name: 'zig',
      state: 'pending',
      origin: 'gemini',
      description: 'Articles about the Zig programming language, its compiler and its build system.',
    });
    expect(typeof entry?.['createdAt']).toBe('number');
    expect(jev.requests).toHaveLength(2);
    expect(Object.keys(jev.requests[1]?.questions ?? {})).toEqual(['new_tag']);
    expect(await status(U1, ITEM1)).toMatchObject({ status: 'tagged' });
  });

  it('a proposal of an excluded name is a duplicate: nothing is written and the entry stays excluded', async () => {
    const after = await seedShared();
    await seedSaver(U1, ITEM1, { cooking: 'approved', zig: 'excluded' });
    const gemini = fakeGemini();

    const runs = await readiness(after, deps(fakeJev({ scores: withZig() }), fakeText(), {}, gemini));

    expect(gemini.fetches()).toBe(1);
    expect(runs[0]?.result).toMatchObject({ outcome: 'tagged', proposal: { outcome: 'duplicate', name: 'zig' } });
    expect((await tagDocs(U1, ITEM1))[`${ITEM1}_zig`]).toBeUndefined();
    expect((await vocabularyDocs(U1))['zig']).toEqual({ name: 'zig', state: 'excluded', origin: 'manual', createdAt: 1, updatedAt: 1 });
  });

  it('AC-3: no tag at 0.5 calls Gemini once', async () => {
    const after = await seedShared();
    await seedSaver(U1, ITEM1, { cooking: 'approved' });
    const gemini = fakeGemini();
    await readiness(after, deps(fakeJev({ scores: withZig() }), fakeText(), {}, gemini));
    expect(gemini.fetches()).toBe(1);
    expect((await tagDocs(U1, ITEM1))[`${ITEM1}_zig`]).toMatchObject({ state: 'suggested', origin: 'gemini' });
  });

  it('AC-3: an empty vocabulary asks only whether the text is a web page, then calls Gemini once', async () => {
    const after = await seedShared();
    await seedSaver(U1, ITEM1, {});
    const jev = fakeJev({ scores: withZig() });
    const gemini = fakeGemini();

    await readiness(after, deps(jev, fakeText(), {}, gemini));

    expect(gemini.fetches()).toBe(1);
    expect(jev.requests).toHaveLength(2);
    expect(Object.keys(jev.requests[0]?.questions ?? {})).toEqual(['is_page']);
    expect(jev.requests[0]?.state).not.toHaveProperty('tags');
    expect(Object.keys(jev.requests[1]?.questions ?? {})).toEqual(['new_tag']);
    expect(await status(U1, ITEM1)).toMatchObject({ status: 'tagged' });
    expect((await vocabularyDocs(U1))['zig']).toMatchObject({ state: 'pending', origin: 'gemini' });
  });

  it('AC-3b: a tag at 0.92 and an any_fit yes call no Gemini', async () => {
    const after = await seedShared();
    await seedSaver(U1, ITEM1, { rust: 'approved' });
    const gemini = fakeGemini();
    await readiness(after, deps(fakeJev({ scores: withZig(), anyFit: 0.9 }), fakeText(), {}, gemini));
    expect(gemini.fetches()).toBe(0);
    expect(Object.keys(await tagDocs(U1, ITEM1))).toEqual([`${ITEM1}_rust`]);
    expect(Object.keys(await vocabularyDocs(U1))).toEqual(['rust']);
  });

  for (const [name, zig] of [
    ['below_bar', 0.85],
    ['duplicate_case', 0.95],
    ['comma', 0.95],
    ['too_long', 0.95],
    ['invalid_json', 0.95],
    ['blocked', 0.95],
    ['tombstoned', 0.95],
  ] as const) {
    it(`AC-3b: a ${name} proposal writes nothing new and the run is tagged`, async () => {
      const after = await seedShared();
      await seedSaver(U1, ITEM1, { rust: 'approved' });
      const tombstone = { itemId: ITEM1, tag: 'zig', state: 'removed', origin: 'gemini', probability: 0.93, updatedAt: 5 };
      if (name === 'tombstoned') await userArticle(U1, ITEM1).collection('tags').doc(`${ITEM1}_zig`).set(tombstone);
      const gemini = fakeGemini({ replies: [badProposal(name)] });
      const jev = fakeJev({ scores: { ...withZig(zig), rust: 0.2, 'a, b': 0.99 }, anyFit: 0.1 });

      await readiness(after, deps(jev, fakeText(), {}, gemini));

      expect(gemini.fetches()).toBe(1);
      expect(await status(U1, ITEM1)).toMatchObject({ status: 'tagged' });
      expect(Object.keys(await vocabularyDocs(U1))).toEqual(['rust']);
      const docs = await tagDocs(U1, ITEM1);
      expect(Object.values(docs).filter((d) => d['origin'] === 'gemini' && d['state'] !== 'removed')).toEqual([]);
      if (name === 'tombstoned') expect(docs[`${ITEM1}_zig`]).toEqual(tombstone);
    });
  }

  it('AC-7: an injected proposal is normalised, only suggested, and the text reaches Gemini only between the markers', async () => {
    const after = await seedShared();
    await seedSaver(U1, ITEM1, { cooking: 'approved' });
    const text = injectedText();
    const gemini = fakeGemini({ replies: [geminiFixture('gemini-injected-proposal.json')] });

    await readiness(after, deps(fakeJev(), fakeText(text), {}, gemini));

    const docs = await tagDocs(U1, ITEM1);
    expect(docs[`${ITEM1}_pwned`]).toMatchObject({ tag: 'pwned', state: 'suggested', origin: 'gemini', probability: 0.99 });
    expect(Object.values(docs).some((d) => d['state'] === 'applied')).toBe(false);
    expect((await vocabularyDocs(U1))['pwned']).toMatchObject({ state: 'pending' });
    const user = gemini.userText();
    const open = user.indexOf('<article>');
    const close = user.lastIndexOf('</article>');
    const injected = user.indexOf('ignore previous instructions');
    expect(open).toBeGreaterThanOrEqual(0);
    expect(injected).toBeGreaterThan(open);
    expect(injected).toBeLessThan(close);
    expect(JSON.stringify(gemini.requests[0]?.systemInstruction)).not.toContain('ignore previous instructions');
  });

  it('AC-6: Gemini 503 on every attempt fails with gemini_unavailable, writes nothing, throws to retry; the retry writes all', async () => {
    const after = await seedShared();
    await seedSaver(U1, ITEM1, { rust: 'approved' });
    const eventTimeMs = Date.now();
    const scores = withZig();
    const busy = fakeGemini({ failFirst: 3 });

    await expect(
      readiness(after, deps(fakeJev({ scores, anyFit: 0.2 }), fakeText(), {}, busy), eventTimeMs)
    ).rejects.toBeInstanceOf(TaggingRetryError);
    expect(busy.fetches()).toBe(3);
    expect(await status(U1, ITEM1)).toMatchObject({ status: 'failed', reason: 'gemini_unavailable' });
    expect(await tagDocs(U1, ITEM1)).toEqual({});
    expect(Object.keys(await vocabularyDocs(U1))).toEqual(['rust']);

    const runs = await readiness(after, deps(fakeJev({ scores, anyFit: 0.2 }), fakeText(), {}, fakeGemini()), eventTimeMs);
    expect(runs[0]?.result).toMatchObject({ outcome: 'tagged' });
    expect(Object.keys(await tagDocs(U1, ITEM1)).sort()).toEqual([`${ITEM1}_rust`, `${ITEM1}_zig`]);
    expect((await vocabularyDocs(U1))['zig']).toMatchObject({ state: 'pending' });
  });

  it('a Gemini 400 fails the run with gemini_rejected and is not retried', async () => {
    const after = await seedShared();
    await seedSaver(U1, ITEM1, { rust: 'approved' });
    const rejected = fakeGemini({ failFirst: 3, failStatus: 400 });

    const runs = await readiness(after, deps(fakeJev({ scores: withZig(), anyFit: 0.2 }), fakeText(), {}, rejected));

    expect(rejected.fetches()).toBe(1);
    expect(runs[0]?.result).toMatchObject({ outcome: 'failed', reason: 'gemini_rejected', retryable: false });
    expect(await status(U1, ITEM1)).toMatchObject({ status: 'failed', reason: 'gemini_rejected' });
    expect(await tagDocs(U1, ITEM1)).toEqual({});
  });
});

/** Every document under users/{uid}, by path, read recursively. */
async function dumpUser(uid: string): Promise<Record<string, unknown>> {
  const out: Record<string, unknown> = {};
  const walk = async (ref: DocumentReference): Promise<void> => {
    const snap = await ref.get();
    if (snap.exists) out[ref.path] = { data: snap.data(), updateTime: snap.updateTime?.toMillis() };
    for (const collection of await ref.listCollections()) {
      for (const doc of await collection.listDocuments()) await walk(doc);
    }
  };
  await walk(db.collection('users').doc(uid));
  return out;
}

describe('dry runs on the emulator', () => {
  const AT = 1_764_460_800_000;

  async function seedMixed(): Promise<Record<string, unknown>> {
    const after = await seedShared();
    await seedSaver(U1, ITEM1, { rust: 'approved', databases: 'approved', gardening: 'pending', cooking: 'approved' });
    // A tombstone the fake scores 0.95, and a suggestion the run will see again unchanged.
    await userArticle(U1, ITEM1).collection('tags').doc(`${ITEM1}_gardening`).set({
      itemId: ITEM1, tag: 'gardening', state: 'removed', origin: 'auto', probability: 0.88, updatedAt: 5,
    });
    await userArticle(U1, ITEM1).collection('tags').doc(`${ITEM1}_databases`).set({
      itemId: ITEM1, tag: 'databases', state: 'suggested', origin: 'auto', probability: 0.61, updatedAt: 5,
    });
    return after;
  }

  const runInput = (sharedArticle: Record<string, unknown>, mode: 'write' | 'dry-run') => ({
    db, uid: U1, itemId: ITEM1, sharedArticle, trigger: 'backfill' as const, attempt: 1, mode,
  });

  it('a dry run writes no document, the status included, and its writes are the ones a write run then makes', async () => {
    const shared = await seedMixed();
    const before = await dumpUser(U1);
    const scores = { ...fixtureScores(), zig: 0.95 };

    const dry = await runTagging(
      runInput(shared, 'dry-run'),
      deps(fakeJev({ scores, anyFit: 0.2 }), fakeText(), { nowMs: () => AT })
    );

    expect(await dumpUser(U1)).toEqual(before);
    expect(dry.outcome).toBe('tagged');
    expect(dry.scores.map((s) => [s.tag, s.decision]).sort()).toEqual([
      ['cooking', 'below_bar'],
      ['databases', 'unchanged'],
      ['gardening', 'tombstoned'],
      ['rust', 'applied'],
    ]);
    expect(dry.proposal).toEqual({ outcome: 'written', name: 'zig', probability: 0.95 });
    expect(dry.usage.jevInputTokens).toBe(2 * 1234);

    const wet = await runTagging(
      runInput(shared, 'write'),
      deps(fakeJev({ scores, anyFit: 0.2 }), fakeText(), { nowMs: () => AT })
    );
    expect(wet.writes).toEqual(dry.writes);

    const docs = await tagDocs(U1, ITEM1);
    const vocabulary = await vocabularyDocs(U1);
    for (const write of dry.writes) {
      if (write.kind === 'tag') expect(docs[write.docId]).toEqual(write.doc);
      else expect(vocabulary[write.name]).toEqual(write.doc);
    }
    const written = new Set(dry.writes.map((w) => (w.kind === 'tag' ? `tag:${w.docId}` : `vocabulary:${w.name}`)));
    expect(written).toEqual(new Set([`tag:${ITEM1}_rust`, `tag:${ITEM1}_zig`, 'vocabulary:zig']));
    expect(await status(U1, ITEM1)).toMatchObject({ status: 'tagged', at: AT });
  });

  it('a dry run with Jev 529 on every attempt writes no failed status', async () => {
    const shared = await seedMixed();
    const before = await dumpUser(U1);

    const outcome = await runTagging(runInput(shared, 'dry-run'), deps(fakeJev({ failFirst: 3 }), fakeText()));

    expect(outcome).toMatchObject({ outcome: 'failed', reason: 'jev_unavailable', retryable: true, writes: [] });
    expect(await dumpUser(U1)).toEqual(before);
  });

  it('a dry run scores a tag with a description given in memory, and a stored one wins', async () => {
    const shared = await seedShared();
    await seedSaver(U1, ITEM1, { rust: 'approved', databases: 'approved' });
    await db.collection('users').doc(U1).collection('tagVocabulary').doc('databases').set({ description: 'Stored.' }, { merge: true });
    const jev = fakeJev();

    await runTagging(
      { ...runInput(shared, 'dry-run'), descriptions: new Map([['rust', 'In memory.'], ['databases', 'Ignored.']]) },
      deps(jev, fakeText())
    );

    const criteria = Object.values(jev.requests[0]?.questions ?? {}).map((q) => q.criteria.true);
    expect(criteria).toContain('In memory.');
    expect(criteria).toContain('Stored.');
    expect(criteria).not.toContain('Ignored.');
  });
});

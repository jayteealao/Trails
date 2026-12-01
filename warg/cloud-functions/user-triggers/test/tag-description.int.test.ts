import type { Firestore } from 'firebase-admin/firestore';
import { afterAll, afterEach, beforeAll, describe, expect, it } from 'vitest';

import { TAGGING_RETRY_WINDOW_MS } from '../src/tagging/config.js';
import {
  buildTagDescription,
  findDescriptionSources,
  handleVocabularyWritten,
  type DescriptionDeps,
} from '../src/tagging/description.js';
import { TaggingRetryError } from '../src/tagging/triggers.js';
import { clearEmulator, createTestDb, destroyTestDb } from './emulator.js';
import type { TestDb } from './emulator.js';
import { fakeGemini, geminiFixture, testConfig, type FakeGemini } from './tagging-fakes.js';

// Synthetic users, ids and text only. U1X is a uid that U1 prefixes, so a
// bound that compared plain strings would let its articles in.
const U1 = 'u1';
const U1X = 'u1x';
const U2 = 'u2';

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

const userArticle = (uid: string, itemId: string) => db.collection('users').doc(uid).collection('articles').doc(itemId);

/** A user article with its title, URL and excerpt, carrying `tag` in `state`. */
async function seedTagged(
  uid: string,
  itemId: string,
  tag: string,
  state: 'applied' | 'suggested' | 'removed' = 'applied'
): Promise<void> {
  await userArticle(uid, itemId).set({
    title: `Title of ${uid}/${itemId}`,
    url: `https://example.com/${uid}/${itemId}`,
    excerpt: `Excerpt of ${uid}/${itemId}.`,
  });
  await userArticle(uid, itemId)
    .collection('tags')
    .doc(`${itemId}_${tag}`)
    .set({ itemId, tag, state, origin: 'manual', updatedAt: 1 });
}

describe('the sources of a tag description', () => {
  it("returns only the reader's own articles that carry the tag", async () => {
    await seedTagged(U1, 'a1', 'rust');
    await seedTagged(U1, 'a2', 'rust');
    await seedTagged(U1, 'a3', 'cooking');
    await seedTagged(U1X, 'b1', 'rust');
    await seedTagged(U2, 'c1', 'rust');

    const sources = await findDescriptionSources(db, U1, 'rust', 5);

    expect(sources.map((s) => s.itemId).sort()).toEqual(['a1', 'a2']);
    expect(sources.find((s) => s.itemId === 'a1')).toEqual({
      itemId: 'a1',
      title: 'Title of u1/a1',
      url: 'https://example.com/u1/a1',
      excerpt: 'Excerpt of u1/a1.',
    });
  });

  it('leaves out a removed or a suggested tag', async () => {
    await seedTagged(U1, 'a1', 'rust');
    await seedTagged(U1, 'a2', 'rust', 'removed');
    await seedTagged(U1, 'a3', 'rust', 'suggested');

    const sources = await findDescriptionSources(db, U1, 'rust', 5);

    expect(sources.map((s) => s.itemId)).toEqual(['a1']);
  });

  it('returns at most the limit', async () => {
    for (const id of ['a1', 'a2', 'a3', 'a4']) await seedTagged(U1, id, 'rust');

    const sources = await findDescriptionSources(db, U1, 'rust', 3);

    expect(sources).toHaveLength(3);
  });

  it('returns nothing for a tag no article carries', async () => {
    await seedTagged(U1, 'a1', 'rust');

    expect(await findDescriptionSources(db, U1, 'zig', 5)).toEqual([]);
  });
});

const vocabularyRef = (uid: string, name: string) => db.collection('users').doc(uid).collection('tagVocabulary').doc(name);

async function seedEntry(uid: string, name: string, extra: Record<string, unknown> = {}): Promise<Record<string, unknown>> {
  const data = { name, state: 'approved', origin: 'manual', createdAt: 1, updatedAt: 1, ...extra };
  await vocabularyRef(uid, name).set(data);
  return data;
}

const RUST_DESCRIPTION = 'Articles about the Rust programming language: ownership, the borrow checker and its tooling.';

function descriptionDeps(gemini: FakeGemini, enabled = true): DescriptionDeps {
  return { config: () => testConfig({ enabled }), askGemini: gemini.askGemini };
}

async function written(after: Record<string, unknown> | undefined, d: DescriptionDeps, eventTimeMs = Date.now()) {
  return handleVocabularyWritten({ db, userId: U1, name: 'rust', after, eventTimeMs }, d);
}

describe('tag descriptions', () => {
  it('an excluded entry gets no description and costs no Gemini call', async () => {
    for (const id of ['a1', 'a2']) await seedTagged(U1, id, 'rust');
    const after = await seedEntry(U1, 'rust', { state: 'excluded' });
    const gemini = fakeGemini({ replies: [geminiFixture('gemini-description-response.json')] });

    expect(await written(after, descriptionDeps(gemini))).toBeUndefined();
    expect(gemini.fetches()).toBe(0);
    expect((await vocabularyRef(U1, 'rust').get()).data()).toEqual(after);
  });

  it("AC-9: a new entry gets one description built from only the reader's articles, never rebuilt", async () => {
    for (const id of ['a1', 'a2', 'a3']) await seedTagged(U1, id, 'rust');
    await seedTagged(U2, 'c1', 'rust');
    const after = await seedEntry(U1, 'rust');
    const gemini = fakeGemini({ replies: [geminiFixture('gemini-description-response.json')] });

    const result = await written(after, descriptionDeps(gemini));

    expect(result).toEqual({
      outcome: 'built',
      retryable: false,
      usage: {
        jevInputTokens: 0,
        geminiPromptTokens: 812,
        geminiOutputTokens: 31,
        unmeasuredChars: { jevInput: 0, geminiPrompt: 0, geminiOutput: 0 },
      },
    });
    expect(gemini.fetches()).toBe(1);
    const user = gemini.userText();
    for (const id of ['a1', 'a2', 'a3']) {
      expect(user).toContain(`Title of u1/${id}`);
      expect(user).toContain(`https://example.com/u1/${id}`);
    }
    expect(user).not.toContain('u2');
    const stored = (await vocabularyRef(U1, 'rust').get()).data();
    expect(stored).toMatchObject({ name: 'rust', state: 'approved', description: RUST_DESCRIPTION });

    // The description write itself, and a later approval, fire the trigger again.
    expect(await written(stored, descriptionDeps(gemini))).toBeUndefined();
    await vocabularyRef(U1, 'rust').set({ state: 'approved', updatedAt: 9 }, { merge: true });
    expect(await written((await vocabularyRef(U1, 'rust').get()).data(), descriptionDeps(gemini))).toBeUndefined();
    expect(await buildTagDescription({ db, uid: U1, name: 'rust' }, descriptionDeps(gemini))).toEqual({
      outcome: 'already_described',
      retryable: false,
    });
    expect(gemini.fetches()).toBe(1);
    expect((await vocabularyRef(U1, 'rust').get()).data()?.['description']).toBe(RUST_DESCRIPTION);
  });

  it("a reader over the day's description limit gets no call until the next day", async () => {
    await seedTagged(U1, 'a1', 'rust');
    const after = await seedEntry(U1, 'rust');
    const day = Date.UTC(2026, 10, 30, 12);
    await db.collection('users').doc(U1).collection('tagging').doc('descriptionBudget').set({ day: '2026-11-30', count: 2 });
    const gemini = fakeGemini({ replies: [geminiFixture('gemini-description-response.json')] });
    const limited = (nowMs: number): DescriptionDeps => ({
      config: () => testConfig({ descriptionDailyLimit: 2 }),
      askGemini: gemini.askGemini,
      nowMs: () => nowMs,
    });

    expect(await written(after, limited(day), day)).toEqual({ outcome: 'over_budget', retryable: false });
    expect(gemini.fetches()).toBe(0);

    const nextDay = day + 24 * 60 * 60 * 1000;
    expect(await written(after, limited(nextDay), nextDay)).toMatchObject({ outcome: 'built' });
    expect((await db.collection('users').doc(U1).collection('tagging').doc('descriptionBudget').get()).data()).toEqual({
      day: '2026-12-01',
      count: 1,
    });
  });

  it('an entry that already has a description makes no call', async () => {
    await seedTagged(U1, 'a1', 'rust');
    const after = await seedEntry(U1, 'rust', { description: 'Hand-written.' });
    const gemini = fakeGemini();
    expect(await written(after, descriptionDeps(gemini))).toBeUndefined();
    expect(gemini.fetches()).toBe(0);
  });

  it('a tag that no article carries makes no call and writes nothing', async () => {
    const after = await seedEntry(U1, 'rust');
    const before = await vocabularyRef(U1, 'rust').get();
    const gemini = fakeGemini();

    expect(await written(after, descriptionDeps(gemini))).toEqual({ outcome: 'no_sources', retryable: false });

    expect(gemini.fetches()).toBe(0);
    const now = await vocabularyRef(U1, 'rust').get();
    expect(now.data()).toEqual(before.data());
    expect(now.updateTime?.isEqual(before.updateTime ?? now.updateTime)).toBe(true);
  });

  it('a passing Gemini failure throws to retry inside the window and writes nothing', async () => {
    await seedTagged(U1, 'a1', 'rust');
    const after = await seedEntry(U1, 'rust');
    const busy = fakeGemini({ failFirst: 3 });

    await expect(written(after, descriptionDeps(busy))).rejects.toBeInstanceOf(TaggingRetryError);

    expect(busy.fetches()).toBe(3);
    expect((await vocabularyRef(U1, 'rust').get()).data()?.['description']).toBeUndefined();
  });

  it('after the window a passing failure is recorded as failed and not thrown', async () => {
    await seedTagged(U1, 'a1', 'rust');
    const after = await seedEntry(U1, 'rust');
    const eventTimeMs = Date.now() - TAGGING_RETRY_WINDOW_MS - 1000;
    expect(await written(after, descriptionDeps(fakeGemini({ failFirst: 3 })), eventTimeMs)).toEqual({
      outcome: 'failed',
      retryable: true,
    });
  });

  it('a dry run returns the description it built and leaves the entry without one', async () => {
    await seedTagged(U1, 'a1', 'rust');
    await seedEntry(U1, 'rust');
    const before = await vocabularyRef(U1, 'rust').get();
    const gemini = fakeGemini({ replies: [geminiFixture('gemini-description-response.json')] });

    const result = await buildTagDescription({ db, uid: U1, name: 'rust', dryRun: true }, descriptionDeps(gemini));

    expect(result).toMatchObject({ outcome: 'built', retryable: false, description: RUST_DESCRIPTION });
    expect(gemini.fetches()).toBe(1);
    const now = await vocabularyRef(U1, 'rust').get();
    expect(now.data()).toEqual(before.data());
    expect(now.data()?.['description']).toBeUndefined();
    expect(now.updateTime?.isEqual(before.updateTime ?? now.updateTime)).toBe(true);
  });

  it('the kill switch makes no call', async () => {
    await seedTagged(U1, 'a1', 'rust');
    const after = await seedEntry(U1, 'rust');
    const gemini = fakeGemini();
    expect(await written(after, descriptionDeps(gemini, false))).toBeUndefined();
    expect(gemini.fetches()).toBe(0);
  });
});

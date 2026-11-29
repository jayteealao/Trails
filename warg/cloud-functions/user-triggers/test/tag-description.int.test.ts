import type { Firestore } from 'firebase-admin/firestore';
import { afterAll, afterEach, beforeAll, describe, expect, it } from 'vitest';

import { findDescriptionSources } from '../src/tagging/description.js';
import { clearEmulator, createTestDb, destroyTestDb } from './emulator.js';
import type { TestDb } from './emulator.js';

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

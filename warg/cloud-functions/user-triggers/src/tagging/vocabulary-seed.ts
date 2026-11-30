import { FieldPath, type Firestore } from 'firebase-admin/firestore';
import {
  TAGS_COLLECTION,
  TAG_VOCABULARY_COLLECTION,
  isUsableTagName,
  readTagOrigin,
  readTagState,
  seedableTagNames,
  type StoredDoc,
  type TagVocabularyDoc,
} from '@warg/shared/tag-contract';

/**
 * Keeps a reader's tag vocabulary equal to the tags they already use. A
 * tagging run scores only the names of users/{uid}/tagVocabulary, so a reader
 * whose tags never reached that store would never be scored against them.
 *
 * - `seedVocabulary` reads every tag of the reader's live articles once and
 *   creates an approved entry for each applied name that has none (the
 *   operator script; a dry run by default).
 * - `manualTagApplied` and `ensureApprovedEntries` do the same for one tag as
 *   the reader adds it (the tag trigger).
 *
 * An existing entry is never written: a pending proposal stays pending and a
 * description stays as it is. Each new entry gets its description from the
 * vocabulary trigger, like any other new entry.
 *
 * This module imports only Firestore and the tag contract, so the operator
 * scripts can load it from the link build without the deploy params.
 */

/** The names one transaction reads and creates at most. */
const ENTRIES_PER_TRANSACTION = 100;
/** User articles read in one page. */
const ARTICLE_PAGE_SIZE = 250;
/** Tag subcollections read at once. */
const TAG_READS_AT_ONCE = 20;

function vocabularyCollection(db: Firestore, uid: string) {
  return db.collection('users').doc(uid).collection(TAG_VOCABULARY_COLLECTION);
}

function approvedEntry(name: string, at: number): TagVocabularyDoc {
  return { name, state: 'approved', origin: 'manual', createdAt: at, updatedAt: at };
}

export interface EnsureResult {
  /** Names whose entry this call created. */
  created: string[];
  /** Names that already had an entry, left as they were. */
  kept: number;
}

/**
 * Creates an approved manual entry for each name that has none. Each
 * transaction reads the entries first and creates only the absent ones, so an
 * existing entry is never written, and a concurrent writer makes the
 * transaction retry and find the entry. A call where every entry exists
 * writes nothing.
 */
export async function ensureApprovedEntries(
  db: Firestore,
  uid: string,
  names: readonly string[],
  at: number
): Promise<EnsureResult> {
  const result: EnsureResult = { created: [], kept: 0 };
  const collection = vocabularyCollection(db, uid);
  for (let start = 0; start < names.length; start += ENTRIES_PER_TRANSACTION) {
    const chunk = names.slice(start, start + ENTRIES_PER_TRANSACTION);
    const refs = chunk.map((name) => collection.doc(name));
    const outcome = await db.runTransaction(async (tx) => {
      const snaps = await tx.getAll(...refs);
      const created: string[] = [];
      snaps.forEach((snap, i) => {
        const name = chunk[i];
        if (name === undefined || snap.exists) return;
        // article-write-check: not-an-article (tag vocabulary)
        tx.create(snap.ref, approvedEntry(name, at));
        created.push(name);
      });
      return { created, kept: chunk.length - created.length };
    });
    result.created.push(...outcome.created);
    result.kept += outcome.kept;
  }
  return result;
}

function isManualApplied(data: StoredDoc): boolean {
  return readTagState(data) === 'applied' && readTagOrigin(data) === 'manual';
}

/**
 * The tag name when a tag doc write made it an applied manual tag (a new tag,
 * a legacy doc, or a re-add after a removal); otherwise undefined. A server
 * write (`auto`, `gemini`), a suggestion, a tombstone, an approval of a
 * suggestion, a delete and a re-sent unchanged doc return undefined.
 */
export function manualTagApplied(before: StoredDoc | undefined, after: StoredDoc | undefined): string | undefined {
  if (after === undefined || !isManualApplied(after)) return undefined;
  if (before !== undefined && isManualApplied(before)) return undefined;
  const tag = after['tag'];
  return typeof tag === 'string' && isUsableTagName(tag) ? tag : undefined;
}

export interface VocabularySeedOptions {
  /** Create the entries; without it the seed only reports what it would create. */
  apply: boolean;
  /** Read at most this many user articles. */
  limit?: number;
  nowMs?: () => number;
}

export interface VocabularySeedResult {
  mode: 'dry-run' | 'apply';
  /** User articles read, deleted ones included. */
  articlesScanned: number;
  /** Deleted articles, whose tags were not read. */
  articlesDeleted: number;
  /** Applied names that can be an entry. */
  distinctNames: number;
  /** Names with no entry when the vocabulary was read. */
  wouldCreate: string[];
  /** Names whose entry this run created (empty in a dry run). */
  created: string[];
  /** Applied names that already had an entry, by its state; `other` is an entry with no known state. */
  kept: { approved: number; pending: number; other: number };
  unusable: number;
  tombstoneOnly: number;
  suggestedOnly: number;
}

function isDeleted(data: StoredDoc): boolean {
  return (data['deletedAt'] ?? null) !== null || (data['deleted_at'] ?? null) !== null;
}

/** The tag docs of the reader's live articles, at most `limit` articles read. */
async function readLiveTagDocs(
  db: Firestore,
  uid: string,
  limit: number
): Promise<{ tagDocs: StoredDoc[]; scanned: number; deleted: number }> {
  const articles = db.collection('users').doc(uid).collection('articles');
  const tagDocs: StoredDoc[] = [];
  let scanned = 0;
  let deleted = 0;
  let cursor: string | undefined;
  while (scanned < limit) {
    let query = articles.orderBy(FieldPath.documentId()).limit(Math.min(ARTICLE_PAGE_SIZE, limit - scanned));
    if (cursor !== undefined) query = query.startAfter(cursor);
    const page = await query.get();
    if (page.empty) break;
    scanned += page.size;
    cursor = page.docs[page.docs.length - 1]?.id;
    const live = page.docs.filter((doc) => !isDeleted(doc.data()));
    deleted += page.size - live.length;
    for (let start = 0; start < live.length; start += TAG_READS_AT_ONCE) {
      const reads = live.slice(start, start + TAG_READS_AT_ONCE).map((doc) => doc.ref.collection(TAGS_COLLECTION).get());
      for (const snap of await Promise.all(reads)) {
        for (const tag of snap.docs) tagDocs.push(tag.data());
      }
    }
  }
  return { tagDocs, scanned, deleted };
}

/**
 * Seeds the reader's vocabulary from the tags of their live articles. A dry
 * run (the default) reads and plans and writes nothing; `apply` creates the
 * missing entries with `ensureApprovedEntries`.
 */
export async function seedVocabulary(
  db: Firestore,
  uid: string,
  options: VocabularySeedOptions
): Promise<VocabularySeedResult> {
  const { apply, limit = Number.POSITIVE_INFINITY, nowMs = Date.now } = options;
  const { tagDocs, scanned, deleted } = await readLiveTagDocs(db, uid, limit);
  const seedable = seedableTagNames(tagDocs);

  const existing = new Map<string, unknown>();
  for (const doc of (await vocabularyCollection(db, uid).get()).docs) existing.set(doc.id, doc.data()['state']);

  const kept = { approved: 0, pending: 0, other: 0 };
  const wouldCreate: string[] = [];
  for (const name of seedable.names) {
    if (!existing.has(name)) {
      wouldCreate.push(name);
      continue;
    }
    const state = existing.get(name);
    if (state === 'approved') kept.approved++;
    else if (state === 'pending') kept.pending++;
    else kept.other++;
  }

  const created = apply ? (await ensureApprovedEntries(db, uid, wouldCreate, nowMs())).created : [];
  return {
    mode: apply ? 'apply' : 'dry-run',
    articlesScanned: scanned,
    articlesDeleted: deleted,
    distinctNames: seedable.names.length,
    wouldCreate,
    created,
    kept,
    unusable: seedable.unusable,
    tombstoneOnly: seedable.tombstoneOnly,
    suggestedOnly: seedable.suggestedOnly,
  };
}

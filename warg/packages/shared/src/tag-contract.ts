/**
 * The tag documents that the app and the backend share: the article tag doc,
 * the per-user tag vocabulary and the per-article tagging status. The names and
 * values here are the contract of shared-types/TagSchema.md; the shared-types
 * drift check reads this file and fails when a name of that doc is missing.
 *
 * Every backend writer of tag data imports this module. It imports nothing, so
 * it builds on its own for the cloud functions (`@warg/shared/tag-contract`).
 * All times are epoch milliseconds.
 */

/** users/{uid}/articles/{itemId}/tags/{itemId}_{tag} */
export const TAGS_COLLECTION = 'tags';
/** users/{uid}/tagVocabulary/{name} */
export const TAG_VOCABULARY_COLLECTION = 'tagVocabulary';
/** users/{uid}/articles/{itemId}/tagging/status */
export const TAGGING_COLLECTION = 'tagging';
/** The one doc of the tagging collection of an article. */
export const TAGGING_STATUS_DOC = 'status';

/** `removed` is the tombstone: the person removed the tag or dismissed the suggestion. */
export const TAG_STATES = ['applied', 'suggested', 'removed'] as const;
export type TagState = (typeof TAG_STATES)[number];

/**
 * A `pending` tag was proposed by the backend and may only ever be suggested.
 * An `excluded` tag stays the reader's own (they may still apply it by hand),
 * but the backend never scores, describes or proposes it.
 */
export const VOCABULARY_STATES = ['approved', 'pending', 'excluded'] as const;
export type VocabularyState = (typeof VOCABULARY_STATES)[number];

/** The vocabulary states a tagging run scores. */
export const SCORED_VOCABULARY_STATES = ['approved', 'pending'] as const satisfies readonly VocabularyState[];
export type ScoredVocabularyState = (typeof SCORED_VOCABULARY_STATES)[number];

/** The owner writes only `manual`; the server writes `auto` and `gemini`. */
export const TAG_ORIGINS = ['manual', 'auto', 'gemini'] as const;
export type TagOrigin = (typeof TAG_ORIGINS)[number];

export const TAGGING_STATUSES = ['tagged', 'failed', 'skipped'] as const;
export type TaggingStatus = (typeof TAGGING_STATUSES)[number];

/** A tag doc as the backend writes it. Legacy docs also carry `sortId` and `type` (null). */
export interface ArticleTagDoc {
  itemId: string;
  tag: string;
  state: TagState;
  origin: TagOrigin;
  /** Server only, 0 to 1. A tombstone keeps it. */
  probability?: number;
  updatedAt: number;
}

export interface TagVocabularyDoc {
  /** Equals the doc id. */
  name: string;
  state: VocabularyState;
  /** Server only and never shown in the app. */
  description?: string;
  origin: TagOrigin;
  createdAt: number;
  updatedAt: number;
}

export interface TaggingStatusDoc {
  status: TaggingStatus;
  /** Why the run failed or was skipped; absent when tagged. Never a tag name. */
  reason?: string;
  at: number;
}

/** The doc id of a tag on an article: `{itemId}_{tag}`. */
export function tagDocId(itemId: string, tag: string): string {
  return `${itemId}_${tag}`;
}

export function tagDocPath(uid: string, itemId: string, tag: string): string {
  return `users/${uid}/articles/${itemId}/${TAGS_COLLECTION}/${tagDocId(itemId, tag)}`;
}

export function vocabularyDocPath(uid: string, name: string): string {
  return `users/${uid}/${TAG_VOCABULARY_COLLECTION}/${name}`;
}

export function taggingStatusPath(uid: string, itemId: string): string {
  return `users/${uid}/articles/${itemId}/${TAGGING_COLLECTION}/${TAGGING_STATUS_DOC}`;
}

export type StoredDoc = Readonly<Record<string, unknown>>;

function readMember<T extends string>(value: unknown, members: readonly T[], absent: T): T | undefined {
  if (value === undefined || value === null) return absent;
  return members.find((member) => member === value);
}

/**
 * The state of a stored tag doc: `applied` when the doc has none (a legacy doc),
 * or undefined when it holds a value that is not a tag state.
 */
export function readTagState(data: StoredDoc): TagState | undefined {
  return readMember(data['state'], TAG_STATES, 'applied');
}

/**
 * The origin of a stored tag or vocabulary doc: `manual` when the doc has none
 * (a legacy doc), or undefined when it holds a value that is not an origin.
 */
export function readTagOrigin(data: StoredDoc): TagOrigin | undefined {
  return readMember(data['origin'], TAG_ORIGINS, 'manual');
}

/** Firestore refuses a doc id longer than this many UTF-8 bytes. */
const MAX_DOC_ID_BYTES = 1500;

function utf8Length(text: string): number {
  let bytes = 0;
  for (const char of text) {
    const codePoint = char.codePointAt(0) ?? 0;
    bytes += codePoint < 0x80 ? 1 : codePoint < 0x800 ? 2 : codePoint < 0x10000 ? 3 : 4;
  }
  return bytes;
}

/**
 * A tag name that can be a vocabulary doc id (the id is the exact name): not
 * blank, no slash, not `.` or `..`, not a reserved `__…__` id, and at most 1500
 * UTF-8 bytes. The tagging run and the vocabulary seed both use this rule.
 */
export function isUsableTagName(name: string): boolean {
  if (name.trim() === '' || name.includes('/') || name === '.' || name === '..') return false;
  if (name.length >= 4 && name.startsWith('__') && name.endsWith('__')) return false;
  return utf8Length(name) <= MAX_DOC_ID_BYTES;
}

/** The names of a reader's stored tag docs that belong in their vocabulary. */
export interface SeedableNames {
  /** Names applied on at least one article (any origin, legacy docs included), sorted, exact spelling. */
  names: string[];
  /** Applied names that cannot be a doc id. */
  unusable: number;
  /** Names that are only ever tombstones (removed or dismissed everywhere). */
  tombstoneOnly: number;
  /** Names that are never applied but suggested somewhere. */
  suggestedOnly: number;
}

/**
 * Groups stored tag docs by their exact name. A name joins the vocabulary when
 * at least one doc applies it; a name that is only suggested or only removed
 * stays out, and a name that cannot be a doc id is counted and left out.
 */
export function seedableTagNames(tagDocs: Iterable<StoredDoc>): SeedableNames {
  const seen = new Map<string, Set<TagState>>();
  for (const data of tagDocs) {
    const tag = data['tag'];
    const state = readTagState(data);
    if (typeof tag !== 'string' || state === undefined) continue;
    const states = seen.get(tag) ?? new Set<TagState>();
    states.add(state);
    seen.set(tag, states);
  }
  const result: SeedableNames = { names: [], unusable: 0, tombstoneOnly: 0, suggestedOnly: 0 };
  for (const [name, states] of seen) {
    if (states.has('applied')) {
      if (isUsableTagName(name)) result.names.push(name);
      else result.unusable++;
    } else if (states.has('suggested')) {
      result.suggestedOnly++;
    } else {
      result.tombstoneOnly++;
    }
  }
  result.names.sort();
  return result;
}

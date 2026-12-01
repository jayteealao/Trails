import { FieldPath, type Firestore } from 'firebase-admin/firestore';
import { TAGS_COLLECTION, TAG_VOCABULARY_COLLECTION, readTagState } from '@warg/shared/tag-contract';
import { withinRetryWindow } from '../handler.js';
import { TAGGING_RETRY_WINDOW_MS, TaggingConfigError, readTaggingConfig, type TaggingConfig } from './config.js';
import { GeminiRejectedError, GeminiUnavailableError, type GeminiReply, type GeminiRequest } from './gemini-client.js';
import { isListedReader } from './decide.js';
import { buildDescriptionRequest, parseDescription } from './gemini-prompts.js';
import { logGeminiCall, logTagDescriptionBuilt, redactDetail, type DescriptionBuildOutcome } from './log.js';
import { truncateText } from './questions.js';
import { addGeminiUsage, emptyUsage, type ModelUsage } from './run.js';
import { TaggingRetryError } from './triggers.js';

/**
 * The hidden description of a tag in a reader's vocabulary: built once by
 * Gemini from the reader's own articles that carry the tag, and stored on the
 * vocabulary entry, where the tag's question reads it as its criterion.
 */

/**
 * `users/{uid}/tagging/descriptionBudget`: how many descriptions the trigger
 * built for the reader on `day` (UTC, YYYY-MM-DD). Server-only: no rule lets
 * the app read or write it.
 */
const BUDGET_COLLECTION = 'tagging';
const BUDGET_DOC = 'descriptionBudget';

/**
 * Takes one description build from the reader's budget of the day. False when
 * `limit` builds were already taken today, so a reader who creates entries
 * without end cannot spend the Gemini key without end.
 */
async function takeDescriptionBudget(db: Firestore, uid: string, limit: number, nowMs: number): Promise<boolean> {
  const ref = db.collection('users').doc(uid).collection(BUDGET_COLLECTION).doc(BUDGET_DOC);
  const day = new Date(nowMs).toISOString().slice(0, 10);
  return db.runTransaction(async (tx) => {
    const data = (await tx.get(ref)).data();
    const count = data?.['day'] === day && typeof data['count'] === 'number' ? data['count'] : 0;
    if (count >= limit) return false;
    // article-write-check: not-an-article (description budget)
    tx.set(ref, { day, count: count + 1 });
    return true;
  });
}

/** How many tag docs the source query reads before the code-side checks. */
const SOURCE_QUERY_LIMIT = 25;

/** The longest excerpt of one source article that is sent. */
const SOURCE_EXCERPT_CHARS = 600;

export interface DescriptionSource {
  itemId: string;
  title: string;
  url: string;
  excerpt: string;
}

function text(value: unknown): string {
  return typeof value === 'string' ? value : '';
}

/**
 * Up to `limit` of the reader's articles on which the tag is applied, with
 * their title, URL and a short excerpt. The collection-group query is bounded
 * to the reader's subtree by document id, and each hit is checked again in
 * code to be a tag doc under users/{uid}/articles/, so no other reader's
 * article is ever returned.
 */
export async function findDescriptionSources(
  db: Firestore,
  uid: string,
  name: string,
  limit: number
): Promise<DescriptionSource[]> {
  // Document paths sort segment by segment, so every doc under users/{uid}
  // sorts after `users/{uid}` and before `users/{uid}\u0000`, and no other
  // reader's doc (`users/{uid}x/...`) sorts between them.
  const snap = await db
    .collectionGroup(TAGS_COLLECTION)
    .where('tag', '==', name)
    .orderBy(FieldPath.documentId())
    .startAt(`users/${uid}`)
    .endBefore(`users/${uid}\u0000`)
    .limit(SOURCE_QUERY_LIMIT)
    .get();

  const articleRefs = [];
  for (const doc of snap.docs) {
    const article = doc.ref.parent.parent;
    const user = article?.parent.parent;
    if (!article || !user || article.parent.id !== 'articles' || user.id !== uid || user.parent.id !== 'users') continue;
    if (readTagState(doc.data()) !== 'applied') continue;
    articleRefs.push(article);
    if (articleRefs.length >= limit) break;
  }
  if (articleRefs.length === 0) return [];

  const articles = await db.getAll(...articleRefs);
  return articles.flatMap((article) => {
    const data = article.data();
    if (!data) return [];
    return [
      {
        itemId: article.id,
        title: text(data['title']),
        url: text(data['url']),
        excerpt: truncateText(text(data['excerpt']), SOURCE_EXCERPT_CHARS),
      },
    ];
  });
}

export interface DescriptionDeps {
  /** The configuration, read at call time (default: the deploy params). */
  config?: () => TaggingConfig;
  /** One Gemini request. Throws `GeminiUnavailableError`, `GeminiRejectedError` or `TaggingConfigError`. */
  askGemini: (request: GeminiRequest, config: TaggingConfig) => Promise<GeminiReply>;
  nowMs?: () => number;
}

export interface DescriptionOutcome {
  outcome: DescriptionBuildOutcome;
  /** A failure that a later attempt may get past (Gemini busy, down or slow). */
  retryable: boolean;
  /** In a dry run, the description that was built and not stored. */
  description?: string;
  /** The tokens of the Gemini call, when one was answered. */
  usage?: ModelUsage;
}

function hasDescription(data: Record<string, unknown> | undefined): boolean {
  const description = data?.['description'];
  return typeof description === 'string' && description.trim() !== '';
}

/** The names of the reader's approved vocabulary entries that have no description yet, sorted. */
export async function undescribedApprovedEntries(db: Firestore, uid: string): Promise<string[]> {
  const snap = await db.collection('users').doc(uid).collection(TAG_VOCABULARY_COLLECTION).get();
  return snap.docs
    .filter((doc) => doc.data()['state'] === 'approved' && !hasDescription(doc.data()))
    .map((doc) => doc.id)
    .sort();
}

/**
 * Builds the description of one vocabulary entry from the reader's articles
 * that carry the tag, and stores it on the entry. A description is written
 * only while the entry exists and has none, in a transaction, so it is built
 * once and never rebuilt; an entry that is gone or already has one is
 * `already_described`. With no source article nothing is sent and nothing
 * is written. A dry run (`dryRun`) builds the description the same way and
 * returns it with no write. A Gemini or key failure is an outcome, never a throw; any other
 * error (a Firestore error) is thrown.
 */
export async function buildTagDescription(
  input: {
    db: Firestore;
    uid: string;
    name: string;
    dryRun?: boolean;
    /** Count the build against the reader's daily limit (the trigger; never the backfill). */
    budgeted?: boolean;
  },
  deps: DescriptionDeps
): Promise<DescriptionOutcome> {
  const { db, uid, name } = input;
  const now = deps.nowMs ?? Date.now;
  const entryRef = db.collection('users').doc(uid).collection(TAG_VOCABULARY_COLLECTION).doc(name);
  let sourceArticleCount = 0;
  let usage: ModelUsage | undefined = undefined;
  const done = (outcome: DescriptionBuildOutcome, chars = 0, retryable = false, error?: unknown): DescriptionOutcome => {
    const detail = error === undefined ? {} : { detail: redactDetail(error) };
    logTagDescriptionBuilt({ uid, name, sourceArticleCount, chars, outcome, ...detail });
    return usage === undefined ? { outcome, retryable } : { outcome, retryable, usage };
  };

  let config: TaggingConfig;
  try {
    config = (deps.config ?? readTaggingConfig)();
  } catch (error) {
    if (error instanceof TaggingConfigError) return done('failed', 0, false, error);
    throw error;
  }

  const entry = await entryRef.get();
  if (!entry.exists || hasDescription(entry.data())) return done('already_described');
  const sources = await findDescriptionSources(db, uid, name, config.descriptionSourceArticles);
  sourceArticleCount = sources.length;
  if (sources.length === 0) return done('no_sources');
  if (input.budgeted && !(await takeDescriptionBudget(db, uid, config.descriptionDailyLimit, now()))) {
    return done('over_budget');
  }

  const callLog = { purpose: 'describe' as const, model: config.geminiModel };
  const request = buildDescriptionRequest(name, sources);
  let reply: GeminiReply;
  try {
    reply = await deps.askGemini(request, config);
  } catch (error) {
    if (error instanceof GeminiUnavailableError || error instanceof GeminiRejectedError) {
      logGeminiCall({ ...callLog, status: error.status, retries: error.retries, latencyMs: error.latencyMs });
      return done('failed', 0, error instanceof GeminiUnavailableError, error);
    }
    if (error instanceof TaggingConfigError) return done('failed', 0, false, error);
    throw error;
  }
  logGeminiCall({ ...callLog, status: reply.status, retries: reply.retries, latencyMs: reply.latencyMs });
  usage = emptyUsage();
  addGeminiUsage(usage, request, reply);

  const parsed = parseDescription(reply);
  if ('invalid' in parsed) return done('rejected');
  const { description } = parsed;
  if (input.dryRun) return { ...done('built', description.length), description };

  const stored = await db.runTransaction(async (tx) => {
    const entry = await tx.get(entryRef);
    if (!entry.exists || hasDescription(entry.data())) return false;
    // article-write-check: not-an-article (tag vocabulary)
    tx.update(entryRef, { description, updatedAt: now() });
    return true;
  });
  return stored ? done('built', description.length) : done('already_described');
}

/**
 * users/{userId}/tagVocabulary/{name} was written. While tagging is on and
 * the entry exists, is not excluded and has no description (created,
 * approved, or seeded), builds its description. A passing Gemini failure
 * throws `TaggingRetryError` inside the tagging retry window, so the event is
 * delivered again; after it the build stays `failed` until the entry is
 * written again. The description write itself fires this trigger once more,
 * and that run does nothing.
 */
export async function handleVocabularyWritten(
  input: {
    db: Firestore;
    userId: string;
    name: string;
    after: Record<string, unknown> | undefined;
    eventTimeMs: number;
  },
  deps: DescriptionDeps
): Promise<DescriptionOutcome | undefined> {
  const { db, userId, name, after, eventTimeMs } = input;
  // An excluded entry is never scored, so it needs no description.
  if (!after || hasDescription(after) || after['state'] === 'excluded') return undefined;
  let config: TaggingConfig;
  try {
    config = (deps.config ?? readTaggingConfig)();
  } catch (error) {
    if (!(error instanceof TaggingConfigError)) throw error;
    console.error(`[tagging] tag description: ${error.message}`);
    return undefined;
  }
  if (!config.enabled || !isListedReader(userId, config.readers)) return undefined;

  const result = await buildTagDescription({ db, uid: userId, name, budgeted: true }, { ...deps, config: () => config });
  const now = deps.nowMs ?? Date.now;
  if (result.retryable && withinRetryWindow(eventTimeMs, now(), TAGGING_RETRY_WINDOW_MS)) {
    throw new TaggingRetryError('the tag description will be retried');
  }
  return result;
}

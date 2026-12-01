import type { Firestore } from 'firebase-admin/firestore';
import { TAGGING_COLLECTION, TAGGING_STATUS_DOC } from '@warg/shared/tag-contract';
import { withinRetryWindow } from '../handler.js';
import { TAGGING_RETRY_WINDOW_MS } from './config.js';
import {
  logTagVocabularySeeded,
  logTaggingRetryExhausted,
  logTaggingRun,
  logTaggingScheduled,
  redactDetail,
  type TaggingTrigger,
} from './log.js';
import { emptyUsage, runTagging, writeStatus, type TaggingDeps, type TaggingOutcome } from './run.js';
import { ensureApprovedEntries, manualTagApplied } from './vocabulary-seed.js';

/**
 * The two ways a tagging run starts, one per reader of a saved article:
 *
 * - the shared article's readability text becomes available: every reader who
 *   saved it is tagged (the first saver, and anyone who saved while it was
 *   being archived);
 * - a reader's article is linked to a shared article that is already
 *   readable: that reader is tagged (a later save of an archived URL).
 *
 * Both are separate from the save handler, so a tagging failure never reaches
 * the archive. A run that failed for a passing reason is retried by throwing
 * `TaggingRetryError` while the event is inside the tagging retry window; the
 * trigger is deployed with retry on, so the event is delivered again with
 * backoff. After the window the status says `retry_exhausted`.
 */

/** Thrown so the platform delivers the event again; at least one reader's run failed for a passing reason. */
export class TaggingRetryError extends Error {
  constructor(message: string) {
    super(message);
    this.name = 'TaggingRetryError';
  }
}

function isRecord(value: unknown): value is Record<string, unknown> {
  return typeof value === 'object' && value !== null && !Array.isArray(value);
}

/** Whether the shared article's readability archive succeeded. */
export function isReadable(data: Record<string, unknown> | undefined): boolean {
  const archives = data?.['archives'];
  const readability = isRecord(archives) ? archives['readability'] : undefined;
  return isRecord(readability) && readability['status'] === 'success';
}

export interface SaverRun {
  uid: string;
  itemId: string;
  /** The run's outcome, or `already_tagged` when this event already tagged the reader. */
  result: TaggingOutcome | 'already_tagged';
  /** The run threw (a Firestore error); it counts as a passing failure. */
  error?: unknown;
}

/**
 * Runs tagging for one reader unless this event already tagged them (a
 * re-delivered event). A status written at or after the event time by a
 * failed run marks a re-delivery, which is attempt 2.
 */
async function tagSaver(
  db: Firestore,
  uid: string,
  itemId: string,
  sharedArticle: Record<string, unknown> | undefined,
  trigger: TaggingTrigger,
  eventTimeMs: number,
  deps: TaggingDeps
): Promise<SaverRun> {
  const status = (
    await db.collection('users').doc(uid).collection('articles').doc(itemId).collection(TAGGING_COLLECTION).doc(TAGGING_STATUS_DOC).get()
  ).data();
  const at = typeof status?.['at'] === 'number' ? status['at'] : undefined;
  const sinceEvent = at !== undefined && at >= eventTimeMs;
  if (sinceEvent && status?.['status'] === 'tagged') {
    logTaggingScheduled({ itemId, uid, trigger, scheduled: false, skipReason: 'already_tagged' });
    return { uid, itemId, result: 'already_tagged' };
  }
  logTaggingScheduled({ itemId, uid, trigger, scheduled: true });
  const attempt = sinceEvent ? 2 : 1;
  const started = (deps.nowMs ?? Date.now)();
  try {
    const result = await runTagging({ db, uid, itemId, sharedArticle, trigger, attempt }, deps);
    return { uid, itemId, result };
  } catch (error) {
    const counts = { vocabSize: 0, vocabDropped: 0, pendingCount: 0, appliedCount: 0, suggestedCount: 0, tombstonedSkipped: 0 };
    // The same wide event as every other run, so a query on failed runs finds a
    // thrown one too; the detail has no uid or tag name.
    logTaggingRun({
      itemId,
      uid,
      trigger,
      outcome: 'failed',
      reason: 'run_error',
      attempt,
      ...counts,
      geminiCalled: false,
      durationMs: (deps.nowMs ?? Date.now)() - started,
      retryable: true,
      detail: redactDetail(error),
    });
    return {
      uid,
      itemId,
      result: { outcome: 'failed', reason: 'run_error', retryable: true, counts, scores: [], textShrinks: 0, writes: [], usage: emptyUsage() },
      error,
    };
  }
}

/**
 * Throws `TaggingRetryError` when a run failed for a passing reason and the
 * event is still inside the retry window; after the window, records
 * `retry_exhausted` on each such run instead.
 */
async function settleRetries(db: Firestore, runs: SaverRun[], eventTimeMs: number, deps: TaggingDeps): Promise<void> {
  const retryable = runs.filter((run) => run.result !== 'already_tagged' && run.result.retryable);
  if (retryable.length === 0) return;
  const now = deps.nowMs ?? Date.now;
  if (withinRetryWindow(eventTimeMs, now(), TAGGING_RETRY_WINDOW_MS)) {
    throw new TaggingRetryError(`${retryable.length} tagging run(s) will be retried`);
  }
  for (const run of retryable) {
    try {
      await writeStatus(db, run.uid, run.itemId, 'failed', 'retry_exhausted', now());
      logTaggingRetryExhausted({ itemId: run.itemId, uid: run.uid });
    } catch (error) {
      // A throw here would re-deliver the event outside the window; the failure is logged instead.
      console.error(`[tagging] ${run.itemId}: could not record retry_exhausted`, error);
    }
  }
}

/** `loadText` that keeps each text it loaded, by its path, for the life of the returned function. */
function loadOnce(loadText: TaggingDeps['loadText']): TaggingDeps['loadText'] {
  const texts = new Map<string, Promise<string>>();
  return (gcsPath) => {
    const kept = texts.get(gcsPath);
    if (kept) return kept;
    const loading = loadText(gcsPath);
    texts.set(gcsPath, loading);
    loading.catch(() => texts.delete(gcsPath));
    return loading;
  };
}

/**
 * articles/{articleId} was written. When its readability archive has just
 * succeeded, tags every reader whose article links to it.
 */
export async function handleSharedArticleReadable(
  input: {
    db: Firestore;
    articleId: string;
    before: Record<string, unknown> | undefined;
    after: Record<string, unknown> | undefined;
    eventTimeMs: number;
  },
  deps: TaggingDeps
): Promise<SaverRun[]> {
  const { db, articleId, before, after, eventTimeMs } = input;
  if (!isReadable(after) || isReadable(before)) return [];

  const savers = await db.collectionGroup('articles').where('canonicalId', '==', articleId).get();
  // Every saver reads the same text: download it once for the event. A failed
  // load is not kept, so the next saver tries again.
  const shared = { ...deps, loadText: loadOnce(deps.loadText) };
  const runs: SaverRun[] = [];
  for (const doc of savers.docs) {
    const userDoc = doc.ref.parent.parent;
    if (!userDoc || userDoc.parent.id !== 'users') continue;
    runs.push(await tagSaver(db, userDoc.id, doc.id, after, 'archive_complete', eventTimeMs, shared));
  }
  await settleRetries(db, runs, eventTimeMs, deps);
  return runs;
}

/**
 * users/{userId}/articles/{itemId} was written. When the write linked it to a
 * shared article (canonicalId appeared) that is already readable, tags this
 * reader; otherwise the readiness trigger tags them once the text exists.
 */
export async function handleUserArticleLinked(
  input: {
    db: Firestore;
    userId: string;
    itemId: string;
    before: Record<string, unknown> | undefined;
    after: Record<string, unknown> | undefined;
    eventTimeMs: number;
  },
  deps: TaggingDeps
): Promise<SaverRun[]> {
  const { db, userId, itemId, before, after, eventTimeMs } = input;
  const canonicalId = after?.['canonicalId'];
  const hadLink = typeof before?.['canonicalId'] === 'string' && before['canonicalId'] !== '';
  if (hadLink || typeof canonicalId !== 'string' || canonicalId === '') return [];

  const shared = (await db.collection('articles').doc(canonicalId).get()).data();
  if (!isReadable(shared)) {
    logTaggingScheduled({ itemId, uid: userId, trigger: 'save_existing', scheduled: false, skipReason: 'readability_pending' });
    return [];
  }
  const runs = [await tagSaver(db, userId, itemId, shared, 'save_existing', eventTimeMs, deps)];
  await settleRetries(db, runs, eventTimeMs, deps);
  return runs;
}

/**
 * users/{userId}/articles/{itemId}/tags/{tagId} was written. When the write
 * made it an applied manual tag, the reader's vocabulary gets an approved
 * entry for that name unless it already has one, so the next tagging run
 * scores it. Server writes, suggestions, tombstones and unchanged docs return
 * before any read. This is not a tagging run, so the kill switch does not gate
 * it; the description of a new entry stays behind the switch.
 *
 * A Firestore error is thrown inside the tagging retry window (the event is
 * delivered again) and logged after it.
 */
export async function handleArticleTagWritten(
  input: {
    db: Firestore;
    userId: string;
    itemId: string;
    before: Record<string, unknown> | undefined;
    after: Record<string, unknown> | undefined;
    eventTimeMs: number;
  },
  deps: { nowMs?: () => number } = {}
): Promise<'created' | 'kept' | undefined> {
  const { db, userId, itemId, before, after, eventTimeMs } = input;
  const name = manualTagApplied(before, after);
  if (name === undefined) return undefined;
  const now = deps.nowMs ?? Date.now;
  try {
    const { created } = await ensureApprovedEntries(db, userId, [name], now());
    const outcome = created.length > 0 ? 'created' : 'kept';
    logTagVocabularySeeded({ uid: userId, name, source: 'article_tag', outcome });
    return outcome;
  } catch (error) {
    if (withinRetryWindow(eventTimeMs, now(), TAGGING_RETRY_WINDOW_MS)) throw error;
    console.error(`[tagging] ${itemId}: could not add a manual tag to the vocabulary`, error);
    return undefined;
  }
}

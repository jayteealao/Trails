import type { Firestore } from 'firebase-admin/firestore';
import {
  markSharedArticleArchiveStarted,
  markSharedArticleFailed,
  markUserArticleArchivalTriggered,
  projectPocket,
  recordUserArticleError,
} from '@warg/article-writer';
import { GatewayBeginError, gatewayCode } from './gateway-client.js';
import { InvalidSharedIdError, SharedIdConflictError, isValidSharedId, linkUserArticle } from './link.js';

/** Starts the archive of a shared article (the gateway /begin call). */
export interface BeginArchive {
  (payload: { url: string; request_id: string; includeScreenshot: boolean; includePdf: boolean }): Promise<{
    requestId?: string;
    request_id?: string;
  }>;
}

/**
 * How long a failed save keeps being retried. The trigger is deployed with
 * retry on, so a thrown error re-delivers the event with backoff; after this
 * window the handler records the failure instead of throwing again.
 */
export const RETRY_WINDOW_MS = 60 * 60 * 1000;

/** True while an event of this age should still be retried by throwing (the save window unless another is given). */
export function withinRetryWindow(
  eventTimeMs: number | undefined,
  nowMs: number,
  windowMs: number = RETRY_WINDOW_MS
): boolean {
  return eventTimeMs !== undefined && Number.isFinite(eventTimeMs) && nowMs - eventTimeMs < windowMs;
}

/**
 * Runs a write that records a failure on the user's documents. The trigger is
 * deployed with retry on, so a throw here would re-deliver the event for as
 * long as the platform keeps it, outside the retry window; a failed record is
 * logged instead (for example, the user article was deleted after the save).
 */
async function recordFailure(itemId: string, write: () => Promise<unknown>): Promise<void> {
  try {
    await write();
  } catch (error) {
    console.error(`[onUserArticleSave] Could not record the failure of ${itemId}:`, error);
  }
}

export type HandleResult =
  | 'missing-url'
  | 'invalid-id'
  | 'conflict'
  | 'archive-owned'
  | 'linked'
  | 'created'
  | 'already-linked'
  | 'error';

/**
 * Whether the gateway refused the archive because the operator's own run owns
 * this request id (409, code REQUEST_ID_CONFLICT). That run archives the shared
 * article, so the save must not retry or mark anything failed.
 */
function isRequestIdConflict(error: unknown): boolean {
  return error instanceof GatewayBeginError && error.status === 409 && gatewayCode(error.body) === 'REQUEST_ID_CONFLICT';
}

/**
 * Handles a new users/{userId}/articles/{itemId} document: links it to its
 * shared article, then starts the archive when this article created the shared
 * article and the archive has not started yet. The archive start runs outside
 * the link transaction, so a transaction retry never repeats it, and a retried
 * event finishes a start that an earlier attempt did not reach.
 *
 * Log lines name the item id only, never the user id.
 */
export async function handleUserArticleCreated(
  input: {
    db: Firestore;
    userId: string;
    itemId: string;
    data: Record<string, unknown>;
    /** When the save event happened; set by the trigger so a failure inside the retry window throws. */
    eventTimeMs?: number;
  },
  deps: { beginArchive: BeginArchive; nowMs?: () => number }
): Promise<HandleResult> {
  const { db, userId, itemId, data } = input;
  const userRef = db.collection('users').doc(userId).collection('articles').doc(itemId);
  const articleRef = db.collection('articles').doc(itemId);

  console.log(`[onUserArticleSave] Processing ${itemId}`);

  const url = data['url'];
  if (!url) {
    console.error(`Missing URL for article ${itemId}`);
    await recordFailure(itemId, () => recordUserArticleError(userRef, 'Missing URL'));
    return 'missing-url';
  }

  if (!isValidSharedId(itemId)) {
    console.error(`[onUserArticleSave] Invalid article id ${JSON.stringify(itemId)}`);
    await recordFailure(itemId, () => recordUserArticleError(userRef, 'Invalid article id'));
    return 'invalid-id';
  }

  try {
    const outcome = await linkUserArticle(db, { userId, itemId, url: url as string, pocket: projectPocket(data, itemId) });
    console.log(
      `[onUserArticleSave] ${itemId} linked to shared article ${outcome.canonicalId}` +
        ` (created: ${outcome.created}, already linked: ${outcome.alreadyLinked})`
    );

    if (outcome.needsArchive) {
      const begun = await deps.beginArchive({
        url: url as string,
        request_id: outcome.canonicalId,
        includeScreenshot: true,
        includePdf: true,
      });
      const requestId = begun.requestId ?? begun.request_id;
      console.log(`[onUserArticleSave] Warg archive started: ${requestId}`);

      await markSharedArticleArchiveStarted(db.collection('articles').doc(outcome.canonicalId), requestId);
      await markUserArticleArchivalTriggered(userRef);
    }

    if (outcome.alreadyLinked) return 'already-linked';
    return outcome.created ? 'created' : 'linked';
  } catch (error) {
    if (error instanceof SharedIdConflictError) {
      console.error(`[onUserArticleSave] ${error.message}`);
      await recordFailure(itemId, () =>
        recordUserArticleError(userRef, 'Shared article id conflict')
      );
      return 'conflict';
    }
    if (error instanceof InvalidSharedIdError) {
      await recordFailure(itemId, () => recordUserArticleError(userRef, 'Invalid article id'));
      return 'invalid-id';
    }
    if (isRequestIdConflict(error)) {
      console.warn(`[onUserArticleSave] ${itemId}: the operator's run already archives this article`);
      return 'archive-owned';
    }

    console.error(`[onUserArticleSave] Error processing ${itemId}:`, error);
    const message = error instanceof Error ? error.message : String(error);

    // Inside the retry window, throw so the event is delivered again. The link
    // is idempotent (an existing canonicalId stops it) and a retried event
    // starts an archive that is still pending, so nothing is marked failed yet.
    if (withinRetryWindow(input.eventTimeMs, (deps.nowMs ?? Date.now)())) {
      console.error(`[onUserArticleSave] ${itemId} will be retried`);
      throw error;
    }

    // Mark the shared article this user article created as failed while it is still pending.
    await recordFailure(itemId, async () => {
      const articleDoc = await articleRef.get();
      if (articleDoc.exists && articleDoc.data()?.['status'] === 'pending') {
        await markSharedArticleFailed(articleRef, message);
      }
    });

    await recordFailure(itemId, () => recordUserArticleError(userRef, message));
    return 'error';
  }
}

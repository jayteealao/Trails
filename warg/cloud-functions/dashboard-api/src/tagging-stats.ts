import { getFirestore } from 'firebase-admin/firestore';
import type { Firestore } from 'firebase-admin/firestore';
import type { Request, Response } from 'express';
import {
  TAGGING_COLLECTION,
  TAGGING_STATUSES,
  TAGGING_STATUS_DOC,
  type TaggingStatus,
} from '@warg/shared/tag-contract';
import type { TaggingStatsResponse } from './types.js';
import { getDashboardUserId } from './config.js';

/** The rolling window the counts cover: one day, so a silent outage shows within a day. */
export const TAGGING_WINDOW_MS = 24 * 60 * 60 * 1000;

/** How many failure reasons the dashboard lists. */
export const TOP_FAILURE_REASONS = 5;

/** The reason shown for a failed status that names none. */
const UNKNOWN_REASON = 'unknown';

/** The part of a document reference the path guard reads (a Firestore DocumentReference fits). */
interface PathRef {
  id: string;
  parent: { id: string; parent: PathRef | null };
}

/**
 * True when `ref` is `users/{uid}/articles/{itemId}/tagging/status`, checked
 * segment by segment, so a status of another reader (a uid that `uid` prefixes
 * included) or another doc of a tagging collection is never counted.
 */
export function isDashboardUserStatus(ref: PathRef, uid: string): boolean {
  if (ref.id !== TAGGING_STATUS_DOC || ref.parent.id !== TAGGING_COLLECTION) return false;
  const article = ref.parent.parent;
  if (!article || article.parent.id !== 'articles') return false;
  const user = article.parent.parent;
  return user !== null && user.id === uid && user.parent.id === 'users' && user.parent.parent === null;
}

function isTaggingStatus(value: unknown): value is TaggingStatus {
  return TAGGING_STATUSES.some((status) => status === value);
}

/**
 * Counts the status docs per status and groups the failed ones by reason. A doc
 * with a status outside the contract, or with no `at` at or after `sinceMs`, is
 * not counted.
 */
export function summarizeTaggingStatuses(
  docs: Array<{ data: Readonly<Record<string, unknown>> }>,
  sinceMs: number,
  windowHours: number
): TaggingStatsResponse {
  const counts: Record<TaggingStatus, number> = { tagged: 0, failed: 0, skipped: 0 };
  const reasons = new Map<string, number>();
  for (const { data } of docs) {
    const status = data['status'];
    const at = data['at'];
    if (!isTaggingStatus(status) || typeof at !== 'number' || !Number.isFinite(at) || at < sinceMs) continue;
    counts[status] += 1;
    if (status !== 'failed') continue;
    const given = data['reason'];
    const reason = typeof given === 'string' && given !== '' ? given : UNKNOWN_REASON;
    reasons.set(reason, (reasons.get(reason) ?? 0) + 1);
  }
  const topFailureReasons = [...reasons]
    .map(([reason, count]) => ({ reason, count }))
    .sort((a, b) => b.count - a.count || (a.reason < b.reason ? -1 : a.reason > b.reason ? 1 : 0))
    .slice(0, TOP_FAILURE_REASONS);
  return { since: new Date(sinceMs).toISOString(), windowHours, counts, topFailureReasons };
}

/**
 * The dashboard user's tagging outcomes of the last TAGGING_WINDOW_MS: one
 * collection-group query on the status time (the `tagging.at` index), then the
 * path guard. The query reads every reader's statuses of the window; Trails has
 * one reader, so that is the dashboard user's own.
 */
export async function readTaggingStats(db: Firestore, uid: string, nowMs: number): Promise<TaggingStatsResponse> {
  const sinceMs = nowMs - TAGGING_WINDOW_MS;
  const snap = await db.collectionGroup(TAGGING_COLLECTION).where('at', '>=', sinceMs).get();
  const docs = snap.docs
    .filter((doc) => isDashboardUserStatus(doc.ref, uid))
    .map((doc) => ({ data: doc.data() }));
  return summarizeTaggingStatuses(docs, sinceMs, TAGGING_WINDOW_MS / (60 * 60 * 1000));
}

/** GET /stats/tagging handler. Read only: it writes nothing. */
export async function handleTaggingStats(
  _req: Request,
  res: Response,
  deps: { db?: Firestore; userId?: string; now?: () => Date } = {}
): Promise<void> {
  const nowMs = (deps.now ?? (() => new Date()))().getTime();
  res.json(await readTaggingStats(deps.db ?? getFirestore(), deps.userId ?? getDashboardUserId(), nowMs));
}

import type { Firestore } from 'firebase-admin/firestore';
import type { Request, Response } from 'express';
import {
  resolveAndSignArchives,
  validateBatchQuery,
  type ArchiveSigner,
  type ResolveAndSignResult,
  type SignedLinkCache,
} from '@warg/signed-links';

/** One archive of the answer: its link, or the error for that archive only. */
export type ArchiveLinkEntry =
  | { url: string; expires_at: string; archive_key: string; archive_source_key: string }
  | { status: number; error: string };

export interface ArchiveLinksResponseBody {
  item_id: string;
  canonical_item_id: string | null;
  results: Record<string, ArchiveLinkEntry>;
}

export interface ArchiveLinksOptions {
  sign?: ArchiveSigner;
  cache?: SignedLinkCache | null;
  now?: () => number;
  /** The longest one key may take to sign before it gets a 504. */
  signTimeoutMs?: number;
  /** True on the first request of this instance. */
  cold?: boolean;
  /** Time the first request spent initialising the Admin SDK, 0 otherwise. */
  initMs?: number;
}

function toEntry(result: ResolveAndSignResult): ArchiveLinkEntry {
  if (!result.ok) return { status: result.status, error: result.error };
  const { url, expires_at, archive_key, archive_source_key } = result.body;
  return { url, expires_at, archive_key, archive_source_key };
}

type Severity = 'INFO' | 'WARNING' | 'ERROR';

/** WARNING when any key failed on the server (5xx), ERROR when every requested key did, else INFO. */
function severityOf(statuses: Record<string, number>, requested: number): Severity {
  const serverErrors = Object.entries(statuses)
    .filter(([status]) => Number(status) >= 500)
    .reduce((sum, [, count]) => sum + count, 0);
  if (serverErrors === 0) return 'INFO';
  return serverErrors === requested ? 'ERROR' : 'WARNING';
}

/**
 * GET /links?itemId=X&archiveKeys=k1,k2 (Firebase-token auth): a signed read
 * link, or an error, for each requested archive of one article.
 *
 * Ownership is the verified token `uid` passed in by the auth middleware, and
 * is checked once for the article. A malformed request is a 400 for the whole
 * batch; every other failure is per archive, so one missing archive never
 * hides the others. The signed URL and the uid are NEVER logged: the one event
 * of the request holds only the itemId, archive keys, object paths, statuses
 * and counts.
 */
export async function handleArchiveLinks(
  req: Request,
  res: Response,
  uid: string,
  db: Firestore,
  opts: ArchiveLinksOptions = {}
): Promise<void> {
  const startedAt = performance.now();
  /** The one wide event of the request: never the URL, a signature or the uid. */
  const emit = (fields: Record<string, unknown>, severity: Severity = 'INFO') =>
    console.log(
      JSON.stringify({
        severity,
        message: 'archive links served',
        event: 'archive_links',
        ...fields,
        cold: opts.cold ?? false,
        init_ms: opts.initMs ?? 0,
        duration_ms: Math.round(performance.now() - startedAt),
      })
    );
  const path = req.path.replace(/^\/+|\/+$/g, '');
  if (req.method !== 'GET' || path !== 'links') {
    emit({ status: 404, outcome: 'not_found' });
    res.status(404).json({ error: 'Not found' });
    return;
  }

  const query = validateBatchQuery(req.query['itemId'], req.query['archiveKeys']);
  if (!query.ok) {
    emit({ status: query.status, outcome: 'bad_request' });
    res.status(query.status).json({ error: query.error });
    return;
  }

  const batch = await resolveAndSignArchives({
    db,
    ownerUid: uid,
    itemId: query.itemId,
    archiveKeys: query.archiveKeys,
    sign: opts.sign,
    cache: opts.cache,
    now: opts.now,
    signTimeoutMs: opts.signTimeoutMs,
  });

  const results: Record<string, ArchiveLinkEntry> = {};
  const statuses: Record<string, number> = {};
  const archives: { key: string; status: number; object?: string; cache_hit: boolean }[] = [];
  let signed = 0;
  let cacheHits = 0;
  for (const [archiveKey, result] of Object.entries(batch.results)) {
    results[archiveKey] = toEntry(result);
    const status = result.ok ? 200 : result.status;
    statuses[String(status)] = (statuses[String(status)] ?? 0) + 1;
    if (!result.ok) {
      archives.push({ key: archiveKey, status, cache_hit: false });
      continue;
    }
    signed += 1;
    if (result.cacheHit) cacheHits += 1;
    archives.push({ key: archiveKey, status, object: result.objectPath, cache_hit: result.cacheHit });
  }

  const requested = query.archiveKeys.length;
  emit(
    {
      status: 200,
      outcome: 'served',
      item_id: query.itemId,
      keys_requested: requested,
      keys_signed: signed,
      keys_failed: requested - signed,
      cache_hits: cacheHits,
      statuses,
      archives,
      article_refused: batch.canonicalItemId === null,
    },
    severityOf(statuses, requested)
  );

  const body: ArchiveLinksResponseBody = {
    item_id: batch.itemId,
    canonical_item_id: batch.canonicalItemId,
    results,
  };
  res.json(body);
}

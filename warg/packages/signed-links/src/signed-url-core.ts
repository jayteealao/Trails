import type { Firestore } from 'firebase-admin/firestore';
import type { Storage } from '@google-cloud/storage';
import { SignedLinkCache, sharedSignedLinkCache } from './signed-link-cache.js';
import { ALL_ARCHIVE_KEYS } from './archive-keys.js';
import { readSharedArticle, resolveCanonicalItemId, type SharedArticle } from '@warg/article-writer';
import { SAFE_ID_RE } from '@warg/shared/archive-ids';
import { gcsBucket, gcsProjectId } from './config.js';

const SIGNED_URL_EXPIRY_MINUTES = 15;

// M5: Single Storage client reused across invocations (not re-created per request).
// Built on first use, so the project is read at run time and never at module load.
// The Storage SDK itself is loaded on the first sign too, so a function pays for
// it when it first signs rather than at start-up.
let storage: Storage | undefined;
async function sharedStorage(): Promise<Storage> {
  if (storage) return storage;
  const { Storage } = await import('@google-cloud/storage');
  return (storage ??= new Storage({ projectId: gcsProjectId() }));
}
const ARCHIVE_ALIASES: Partial<Record<string, readonly string[]>> = {
  readability: ['readability', 'readability_json'],
  markdown: ['markdown', 'readability_md'],
};

interface ArchiveRecord {
  status?: string;
  gcs_path?: string;
}

/** Response body returned to the caller — identical for the dashboard and the per-user app route. */
export interface SignedUrlResponseBody {
  url: string;
  expires_at: string;
  item_id: string;
  canonical_item_id: string;
  archive_key: string;
  archive_source_key: string;
}

export type ResolveAndSignResult =
  | { ok: true; body: SignedUrlResponseBody; objectPath: string; cacheHit: boolean }
  | { ok: false; status: number; error: string };

/**
 * Produces a V4 signed read URL for a GCS object. Injectable so the signing
 * (the one piece that talks to GCS / the IAM signBlob API) can be replaced in
 * unit tests without a real bucket or credentials.
 */
export type ArchiveSigner = (objectPath: string, expiresAt: Date) => Promise<string>;

const defaultSigner: ArchiveSigner = async (objectPath, expiresAt) => {
  const file = (await sharedStorage()).bucket(gcsBucket()).file(objectPath);
  const [signedUrl] = await file.getSignedUrl({
    version: 'v4',
    action: 'read',
    expires: expiresAt,
  });
  return signedUrl;
};

/**
 * Validate the `itemId` / `archiveKey` query params shared by both signed-URL
 * routes. Single source of truth for the request contract — boundary input is
 * `unknown` and narrowed here before any Firestore/GCS work.
 */
export function validateSignedUrlQuery(
  itemId: unknown,
  archiveKey: unknown
):
  | { ok: true; itemId: string; archiveKey: string }
  | { ok: false; status: number; error: string } {
  if (typeof itemId !== 'string' || !itemId || typeof archiveKey !== 'string' || !archiveKey) {
    return { ok: false, status: 400, error: 'Missing required query params: itemId, archiveKey' };
  }
  if (!SAFE_ID_RE.test(itemId)) {
    return { ok: false, status: 400, error: 'Invalid itemId format' };
  }
  if (!ALL_ARCHIVE_KEYS.includes(archiveKey as (typeof ALL_ARCHIVE_KEYS)[number])) {
    return { ok: false, status: 400, error: 'Invalid archiveKey' };
  }
  return { ok: true, itemId, archiveKey };
}

function resolveArchiveWithAlias(
  archives: Record<string, ArchiveRecord> | undefined,
  archiveKey: string
): { sourceKey: string; archive: ArchiveRecord } | undefined {
  if (!archives) return undefined;
  const aliases = ARCHIVE_ALIASES[archiveKey] ?? [archiveKey];
  for (const key of aliases) {
    const archive = archives[key];
    if (archive) {
      return { sourceKey: key, archive };
    }
  }
  return undefined;
}

/**
 * Strip the gs://bucket-name/ prefix to get the object path within the bucket.
 *
 * CR-2 (cross-stack contract note): the shared article id comes from the
 * server-written `canonicalId` on the user article (else the item id itself), and
 * a merged duplicate is followed to its winner once. The app-written `resolvedId`
 * is never read, so a client cannot choose which shared article gets signed.
 *
 * M2 (bucket assertion): if the path includes an explicit bucket segment we verify it
 * matches the configured GCS_BUCKET so a doc whose gcs_path points at a different
 * bucket is rejected rather than silently re-routed. The bucket is read per call and
 * a missing one throws an error that names GCS_BUCKET; there is no fallback bucket.
 */
function toObjectPath(gcsPath: string): string {
  const bucket = gcsBucket();
  if (!gcsPath.startsWith('gs://')) return gcsPath;
  const withoutScheme = gcsPath.slice(5); // strip "gs://"
  const slashIdx = withoutScheme.indexOf('/');
  if (slashIdx < 0) return withoutScheme; // no object path component — pass through as-is
  const embeddedBucket = withoutScheme.slice(0, slashIdx);
  if (embeddedBucket !== bucket) {
    throw new Error(
      `gcs_path bucket mismatch: expected '${bucket}', got '${embeddedBucket}'`
    );
  }
  return withoutScheme.slice(slashIdx + 1);
}

export type OwnedArticleResult =
  | { ok: true; shared: SharedArticle; linkId: string }
  | { ok: false; status: number; error: string };

/**
 * Proves the caller owns the article: reads `users/{ownerUid}/articles/{itemId}`
 * (which also yields the canonical id) and the linked shared article.
 *
 * Unless `skipMarkerCheck` is set, the caller must also hold the server-written
 * marker `users/{ownerUid}/articleMarkers/{id}` for the linked shared article (or
 * for the winner it was merged into). Without one the answer is the same 404 as
 * for an article the caller does not own, before any archive lookup or signing.
 *
 * `itemId` must already be format-validated by the caller.
 */
export async function resolveOwnedArticle(params: {
  db: Firestore;
  ownerUid: string;
  itemId: string;
  skipMarkerCheck?: boolean;
}): Promise<OwnedArticleResult> {
  const { db, ownerUid, itemId, skipMarkerCheck = false } = params;

  const userSnap = await db
    .collection('users')
    .doc(ownerUid)
    .collection('articles')
    .doc(itemId)
    .get();

  if (!userSnap.exists) {
    return { ok: false, status: 404, error: 'Article not found' };
  }

  const linkId = resolveCanonicalItemId(itemId, userSnap.data() as Record<string, unknown>);
  // The shared article and the link marker depend only on linkId, so they are read together.
  const markers = db.collection('users').doc(ownerUid).collection('articleMarkers');
  const [shared, linkMarker] = await Promise.all([
    readSharedArticle(db, linkId),
    skipMarkerCheck ? undefined : markers.doc(linkId).get(),
  ]);

  if (!skipMarkerCheck) {
    const hasMarker =
      linkMarker?.exists === true ||
      (shared !== undefined && shared.id !== linkId && (await markers.doc(shared.id).get()).exists);
    if (!hasMarker) {
      console.warn(`[signed-url] refused: no link marker itemId=${itemId} sharedId=${linkId}`);
      return { ok: false, status: 404, error: 'Article not found' };
    }
  }

  if (!shared) {
    return { ok: false, status: 404, error: 'Canonical article not found' };
  }

  return { ok: true, shared, linkId };
}

/**
 * Resolves one archive of an article whose ownership was already proven (with
 * key aliases) and returns a short-lived V4 signed read URL for its GCS object.
 *
 * A signed link is reused from `cache` while more than 5 minutes of it are left.
 * When `cache` is not passed, the shared cache applies to the production signer
 * only; an injected signer is uncached.
 *
 * `archiveKey` must already be validated by the caller.
 */
export async function signResolvedArchive(params: {
  shared: SharedArticle;
  itemId: string;
  archiveKey: string;
  sign?: ArchiveSigner;
  cache?: SignedLinkCache | null;
  now?: () => number;
}): Promise<ResolveAndSignResult> {
  const { shared, itemId, archiveKey, sign = defaultSigner } = params;

  const archives = shared.data['archives'] as Record<string, ArchiveRecord> | undefined;
  const resolved = resolveArchiveWithAlias(archives, archiveKey);
  const archive = resolved?.archive;

  if (!archive || archive.status !== 'success' || !archive.gcs_path) {
    return {
      ok: false,
      status: 404,
      error: `Archive '${archiveKey}' not available (status: ${archive?.status ?? 'absent'})`,
    };
  }

  const objectPath = toObjectPath(archive.gcs_path);
  const nowMs = (params.now ?? Date.now)();
  const cache =
    params.cache !== undefined ? params.cache : params.sign ? null : sharedSignedLinkCache;

  // The cache is consulted only here, after ownership, the link marker (when
  // checked) and the archive were checked for this caller.
  const hit = cache?.get(objectPath, nowMs);
  let signedUrl: string;
  let expiresAt: Date;
  if (hit) {
    signedUrl = hit.url;
    expiresAt = new Date(hit.expiresAtMs);
  } else {
    expiresAt = new Date(nowMs + SIGNED_URL_EXPIRY_MINUTES * 60 * 1000);
    // M4: catch IAM / network failures from the GCS sign() call so they produce a
    // structured 502 rather than propagating to the generic top-level 500 handler.
    try {
      signedUrl = await sign(objectPath, expiresAt);
    } catch (err) {
      console.error('GCS sign() failed', {
        objectPath,
        archiveKey,
        error: err instanceof Error ? err.message : String(err),
      });
      return { ok: false, status: 502, error: 'Failed to generate signed URL' };
    }
    cache?.set(objectPath, signedUrl, expiresAt.getTime(), nowMs);
  }

  return {
    ok: true,
    objectPath,
    cacheHit: hit !== undefined,
    body: {
      url: signedUrl,
      expires_at: expiresAt.toISOString(),
      item_id: itemId,
      canonical_item_id: shared.id,
      archive_key: archiveKey,
      archive_source_key: resolved?.sourceKey ?? archiveKey,
    },
  };
}

/**
 * Shared signing core for both signed-URL routes: the ownership checks of
 * `resolveOwnedArticle`, then `signResolvedArchive` for the one archive. The
 * two route wrappers differ only in how `ownerUid` is obtained (a hardcoded
 * dashboard user vs. the verified Firebase token uid); the signing, resolution,
 * and validation contract live here exactly once.
 *
 * `itemId` and `archiveKey` must already be format-validated by the caller.
 */
export async function resolveAndSignArchive(params: {
  db: Firestore;
  ownerUid: string;
  itemId: string;
  archiveKey: string;
  sign?: ArchiveSigner;
  skipMarkerCheck?: boolean;
  cache?: SignedLinkCache | null;
  now?: () => number;
}): Promise<ResolveAndSignResult> {
  const owned = await resolveOwnedArticle(params);
  if (!owned.ok) return owned;
  return signResolvedArchive({ ...params, shared: owned.shared });
}

/** The most archive keys one batch may ask for: every key an article can have. */
export const MAX_BATCH_KEYS = ALL_ARCHIVE_KEYS.length;

/**
 * Validate the `itemId` / `archiveKeys` query params of the per-article batch
 * route. `archiveKeys` is a comma-separated list: more than `MAX_BATCH_KEYS`
 * raw entries, or an empty or unknown entry, is refused; duplicates are dropped
 * in first-seen order.
 */
export function validateBatchQuery(
  itemId: unknown,
  archiveKeys: unknown
):
  | { ok: true; itemId: string; archiveKeys: string[] }
  | { ok: false; status: number; error: string } {
  if (typeof itemId !== 'string' || !itemId || typeof archiveKeys !== 'string' || !archiveKeys) {
    return { ok: false, status: 400, error: 'Missing required query params: itemId, archiveKeys' };
  }
  if (!SAFE_ID_RE.test(itemId)) {
    return { ok: false, status: 400, error: 'Invalid itemId format' };
  }
  const raw = archiveKeys.split(',');
  if (raw.length > MAX_BATCH_KEYS) {
    return { ok: false, status: 400, error: `Too many archiveKeys (at most ${MAX_BATCH_KEYS})` };
  }
  if (raw.some((key) => !ALL_ARCHIVE_KEYS.includes(key as (typeof ALL_ARCHIVE_KEYS)[number]))) {
    return { ok: false, status: 400, error: 'Invalid archiveKeys' };
  }
  return { ok: true, itemId, archiveKeys: [...new Set(raw)] };
}

export interface BatchSignResult {
  itemId: string;
  /** The shared article id, or null when the ownership checks refused the article. */
  canonicalItemId: string | null;
  /** One result per requested key, in request order. */
  results: Record<string, ResolveAndSignResult>;
}

/** The longest one key of a batch may take to sign before it is answered with a 504. */
export const DEFAULT_SIGN_TIMEOUT_MS = 10_000;

/** Races one key's signing against a timer, so a hung signer holds back only its own key. */
async function withSignTimeout(
  signing: Promise<ResolveAndSignResult>,
  timeoutMs: number
): Promise<ResolveAndSignResult> {
  let timer: ReturnType<typeof setTimeout> | undefined;
  const timedOut = new Promise<ResolveAndSignResult>((resolve) => {
    timer = setTimeout(() => resolve({ ok: false, status: 504, error: 'Signing timed out' }), timeoutMs);
  });
  try {
    return await Promise.race([signing, timedOut]);
  } finally {
    clearTimeout(timer);
  }
}

/**
 * Signs several archives of one article: the ownership checks run once, then
 * each key is signed in parallel, each bounded by `signTimeoutMs` (a key that
 * runs out gets a 504 and the others still get their links). A refused article gives every key the same
 * not-found result, with no link and no signing call. A key that throws (for
 * example a bucket mismatch) gives that key a 500 and leaves the others alone.
 *
 * `itemId` and `archiveKeys` must already be validated by `validateBatchQuery`.
 */
export async function resolveAndSignArchives(params: {
  db: Firestore;
  ownerUid: string;
  itemId: string;
  archiveKeys: readonly string[];
  sign?: ArchiveSigner;
  cache?: SignedLinkCache | null;
  now?: () => number;
  /** The longest one key may take to sign before it gets a 504 (default 10 000 ms). */
  signTimeoutMs?: number;
}): Promise<BatchSignResult> {
  const { itemId, archiveKeys, signTimeoutMs = DEFAULT_SIGN_TIMEOUT_MS } = params;
  const owned = await resolveOwnedArticle(params);
  if (!owned.ok) {
    const refused = { ok: false, status: owned.status, error: owned.error } as const;
    return {
      itemId,
      canonicalItemId: null,
      results: Object.fromEntries(archiveKeys.map((key) => [key, refused])),
    };
  }

  const entries = await Promise.all(
    archiveKeys.map(async (archiveKey): Promise<[string, ResolveAndSignResult]> => {
      try {
        return [
          archiveKey,
          await withSignTimeout(
            signResolvedArchive({ ...params, shared: owned.shared, archiveKey }),
            signTimeoutMs
          ),
        ];
      } catch (err) {
        console.error('archive link failed', {
          itemId,
          archiveKey,
          error: err instanceof Error ? err.message : String(err),
        });
        return [archiveKey, { ok: false, status: 500, error: 'Internal error' }];
      }
    })
  );
  return { itemId, canonicalItemId: owned.shared.id, results: Object.fromEntries(entries) };
}

import type { Firestore } from 'firebase-admin/firestore';
import type { Storage } from '@google-cloud/storage';
import { SignedLinkCache, sharedSignedLinkCache } from './signed-link-cache.js';
import { ALL_ARCHIVE_KEYS } from './archive-keys.js';
import { readSharedArticle, resolveCanonicalItemId } from '@warg/article-writer';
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
  | { ok: true; body: SignedUrlResponseBody; objectPath: string }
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

/**
 * Shared signing core for both signed-URL routes.
 *
 * Proves ownership by reading `users/{ownerUid}/articles/{itemId}` (which also
 * yields the canonical id), resolves the requested archive (with key aliases),
 * and returns a short-lived V4 signed read URL for the GCS object. The two
 * route wrappers differ only in how `ownerUid` is obtained (a hardcoded
 * dashboard user vs. the verified Firebase token uid); the signing, resolution,
 * and validation contract live here exactly once.
 *
 * Unless `skipMarkerCheck` is set, the caller must also hold the server-written
 * marker `users/{ownerUid}/articleMarkers/{id}` for the linked shared article (or
 * for the winner it was merged into). Without one the answer is the same 404 as
 * for an article the caller does not own, before any archive lookup or signing.
 *
 * A signed link is reused from `cache` while more than 5 minutes of it are left.
 * When `cache` is not passed, the shared cache applies to the production signer
 * only; an injected signer is uncached.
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
  const {
    db,
    ownerUid,
    itemId,
    archiveKey,
    sign = defaultSigner,
    skipMarkerCheck = false,
  } = params;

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
  const shared = await readSharedArticle(db, linkId);

  if (!skipMarkerCheck) {
    const markers = db.collection('users').doc(ownerUid).collection('articleMarkers');
    const hasMarker =
      (await markers.doc(linkId).get()).exists ||
      (shared !== undefined &&
        shared.id !== linkId &&
        (await markers.doc(shared.id).get()).exists);
    if (!hasMarker) {
      console.warn(`[signed-url] refused: no link marker itemId=${itemId} sharedId=${linkId}`);
      return { ok: false, status: 404, error: 'Article not found' };
    }
  }

  if (!shared) {
    return { ok: false, status: 404, error: 'Canonical article not found' };
  }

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

import { getApp, getApps, initializeApp } from 'firebase-admin/app';
import { initializeFirestore, type Firestore } from 'firebase-admin/firestore';
import { onRequest } from 'firebase-functions/v2/https';
import { verifyFirebaseToken } from '@warg/signed-links';
import { handleArchiveLinks } from './handler.js';

/**
 * The function's settings. No minInstances and no CPU boost: an idle function
 * costs nothing, and the small bundle keeps its cold start short.
 */
export const ARCHIVE_LINKS_OPTIONS = { memory: '256MiB', maxInstances: 20, timeoutSeconds: 60 } as const;

let db: Firestore | undefined;

/**
 * Initialises the Admin SDK and the REST Firestore client on the first request
 * of this instance, and reports whether this request was that first one and
 * how long the initialisation took.
 */
function ready(): { db: Firestore; cold: boolean; initMs: number } {
  if (db) return { db, cold: false, initMs: 0 };
  const startedAt = performance.now();
  const app = getApps().length > 0 ? getApp() : initializeApp();
  db = initializeFirestore(app, { preferRest: true });
  return { db, cold: true, initMs: Math.round(performance.now() - startedAt) };
}

/**
 * Archive links — signed read links for the archives of one article.
 *
 * Routes:
 *   GET /links?itemId=X&archiveKeys=k1,k2 → a link or an error per archive (Firebase ID token auth)
 */
export const archiveLinks = onRequest(ARCHIVE_LINKS_OPTIONS, async (req, res) => {
  const { db: firestore, cold, initMs } = ready();
  verifyFirebaseToken(req, res, (uid) =>
    handleArchiveLinks(req, res, uid, firestore, { cold, initMs })
  ).catch((err) => {
    console.error('[archive-links] Unhandled /links error:', err);
    if (!res.headersSent) {
      res.status(500).json({ error: 'Internal server error' });
    }
  });
});

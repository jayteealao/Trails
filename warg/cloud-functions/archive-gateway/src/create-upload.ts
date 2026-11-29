import type { Request, Response } from 'express';
import type { GetSignedUrlConfig } from '@google-cloud/storage';
import { Storage } from '@google-cloud/storage';
import { getFirestore, Timestamp } from 'firebase-admin/firestore';
import {
  buildArchiveUploadJournalPatch,
  journalSharedArticleUploads,
  type GatewayArchiveEntries,
  type GatewayArchiveEntry
} from '@warg/article-writer';
import { LEGACY_SAFE_ID_RE, extractHostname, getGcsPath } from '@warg/shared/archive-ids';
import type {
  CreateUploadRequest,
  CreateUploadResponse,
  UploadEntry
} from './types.js';
import { KIND_TO_ARCHIVE_KEY } from './types.js';
import { logEvent } from './logging.js';
import { gcsBucket, gcsProjectId } from './config.js';

const SIGNED_URL_EXPIRY_MINUTES = 15;

/**
 * Handler for POST /create-upload.
 * Creates Firestore document and returns signed upload URLs.
 */
export async function handleCreateUpload(
  req: Request,
  res: Response
): Promise<void> {
  try {
    const body = req.body as CreateUploadRequest;

    // Validate request
    if (!body.request_id || !body.url || !body.artifacts || !Array.isArray(body.artifacts)) {
      res.status(400).json({
        error: 'Missing required fields: request_id, url, artifacts'
      });
      return;
    }
    // The id names a Firestore document and the storage paths, so it must be one safe segment.
    if (typeof body.request_id !== 'string' || !LEGACY_SAFE_ID_RE.test(body.request_id)) {
      res.status(400).json({ error: 'Invalid request_id' });
      return;
    }

    const { request_id, url, artifacts } = body;
    // Read per request, before any Firestore write: a missing value answers 500 naming it.
    const bucketName = gcsBucket();
    const projectId = gcsProjectId();
    console.log(`[create-upload] Processing ${artifacts.length} artifacts for ${request_id}`);

    // Log persist.started event
    await logEvent(
      request_id,
      'gcs',
      'persist.started',
      'Creating signed upload URLs',
      { artifactCount: artifacts.length }
    );

    // Initialize GCS and Firestore
    const storage = new Storage({ projectId });
    const bucket = storage.bucket(bucketName);
    const db = getFirestore();

    // Create or update Firestore document
    const docRef = db.collection('articles').doc(request_id);
    const now = Timestamp.now();

    // Check if document exists
    const existingDoc = await docRef.get();
    const existingArchives = existingDoc.exists
      ? ((existingDoc.data()?.['archives'] as Record<string, GatewayArchiveEntry> | undefined) ?? {})
      : {};

    // Journal-then-act (Plan 3a, plans/article-status-recovery.md):
    // Write the intended GCS path *before* the worker uploads bytes. If the
    // worker dies between upload and finalize, the reconciler can find the
    // GCS object (path is canonical from request_id+kind) and promote the
    // archive entry from `uploading` to `success`.
    const startedAt = new Date().toISOString();
    const archives: GatewayArchiveEntries = {};
    for (const artifact of artifacts) {
      const archiveKey = KIND_TO_ARCHIVE_KEY[artifact.kind];
      if (!archiveKey) continue;

      const existing = existingArchives[archiveKey];
      if (existing?.status === 'success' && existing.gcs_path) {
        archives[archiveKey] = existing;
        continue;
      }

      archives[archiveKey] = {
        ...(existing ?? {}),
        status: 'uploading',
        gcs_path: `gs://${bucketName}/${getGcsPath(request_id, artifact.kind).path}`,
        gcs_bucket: bucketName,
        started_at: startedAt,
      };
    }

    await journalSharedArticleUploads(
      docRef,
      buildArchiveUploadJournalPatch(
        { itemId: request_id, url, domain: extractHostname(url), archives, isNew: !existingDoc.exists },
        now
      )
    );
    console.log(`[create-upload] Firestore document created/updated: ${request_id}`);

    // Generate signed URLs for each artifact
    const uploads: UploadEntry[] = [];
    const expiresAt = new Date(Date.now() + SIGNED_URL_EXPIRY_MINUTES * 60 * 1000);

    for (const artifact of artifacts) {
      const gcsPath = getGcsPath(request_id, artifact.kind).path;
      const file = bucket.file(gcsPath);

      const signedUrlOptions: GetSignedUrlConfig = {
        version: 'v4',
        action: 'write',
        expires: expiresAt,
        contentType: artifact.contentType
      };

      // Include content-encoding for compressed artifacts.
      // Keep lowercase header key to match canonical signed header behavior.
      if (artifact.compressed) {
        signedUrlOptions.extensionHeaders = {
          'content-encoding': 'gzip'
        };
      }

      const [signedUrl] = await file.getSignedUrl(signedUrlOptions);

      uploads.push({
        kind: artifact.kind,
        signed_url: signedUrl,
        gcs_path: gcsPath,
        expires_at: expiresAt.toISOString()
      });

      console.log(`[create-upload] Generated signed URL for ${artifact.kind}${artifact.compressed ? ' [gzip]' : ''}`);
    }

    // Log persist.completed event
    await logEvent(
      request_id,
      'gcs',
      'persist.completed',
      'Signed URLs created',
      { firestoreDocId: request_id, uploadCount: uploads.length }
    );

    const response: CreateUploadResponse = {
      firestore_doc_id: request_id,
      uploads
    };

    res.status(200).json(response);
  } catch (err) {
    console.error('[create-upload] Error:', err);
    const message = err instanceof Error ? err.message : String(err);

    // Log persist.failed event (request_id may not be available if parsing failed)
    const reqBody = req.body as Partial<CreateUploadRequest>;
    if (reqBody?.request_id) {
      await logEvent(
        reqBody.request_id,
        'gcs',
        'persist.failed',
        `Failed to create upload URLs: ${message}`,
        { error: message },
        'error'
      );
    }

    res.status(500).json({ error: 'Internal error', message });
  }
}

import type { Request, Response } from 'express';
import { LEGACY_SAFE_ID_RE } from '@warg/shared/archive-ids';
import { getFirestore, Timestamp } from 'firebase-admin/firestore';
import {
  buildArchiveFinalizePatch,
  finalizeSharedArticleArchives,
  type GatewayArchiveEntries
} from '@warg/article-writer';
import type { FinalizeErrorResponse, FinalizeRequest, FinalizeResponse } from './types.js';
import { KIND_TO_ARCHIVE_KEY } from './types.js';
import { logEvent } from './logging.js';
import { gcsBucket } from './config.js';

/**
 * Handler for POST /finalize.
 * Updates Firestore document with successful upload metadata.
 */
export async function handleFinalize(
  req: Request,
  res: Response
): Promise<void> {
  try {
    const body = req.body as FinalizeRequest;

    // Validate request. `uploaded` can be an empty array (metadata-only
    // finalize after per-artifact journal-then-act writes).
    if (!body.request_id || !body.firestore_doc_id || !Array.isArray(body.uploaded)) {
      res.status(400).json({
        error: 'Missing required fields: request_id, firestore_doc_id, uploaded'
      });
      return;
    }

    // Both ids name a Firestore document or the storage paths, so each must be one safe segment.
    if (
      typeof body.request_id !== 'string' ||
      typeof body.firestore_doc_id !== 'string' ||
      !LEGACY_SAFE_ID_RE.test(body.request_id) ||
      !LEGACY_SAFE_ID_RE.test(body.firestore_doc_id)
    ) {
      res.status(400).json({ error: 'Invalid request_id or firestore_doc_id' });
      return;
    }

    const { request_id, firestore_doc_id, uploaded } = body;
    // Read per request, before any Firestore write: a missing value answers 500 naming it.
    const bucketName = gcsBucket();
    console.log(`[finalize] Processing ${uploaded.length} uploaded artifacts for ${request_id}`);

    const db = getFirestore();
    const docRef = db.collection('articles').doc(firestore_doc_id);

    // Build update object for archives (only kinds with archive entries)
    const updates: GatewayArchiveEntries = {};

    for (const artifact of uploaded) {
      const archiveKey = KIND_TO_ARCHIVE_KEY[artifact.kind];
      if (!archiveKey) {
        console.log(`[finalize] Skipping ${artifact.kind} (no archive entry)`);
        continue;
      }

      updates[archiveKey] = {
        status: 'success',
        gcs_path: `gs://${bucketName}/${artifact.gcs_path}`,
        gcs_bucket: bucketName,
        compressed_size: artifact.compressed_size,
        compression_ratio: artifact.compression_ratio,
        created_at: new Date().toISOString(),
      };

      console.log(`[finalize] Updated ${archiveKey} with success status`);
    }

    // Update Firestore document with archives, metadata, and images
    await finalizeSharedArticleArchives(
      docRef,
      buildArchiveFinalizePatch(
        { archives: updates, metadata: body.metadata, images: body.images },
        Timestamp.now()
      )
    );

    console.log(`[finalize] Firestore document updated: ${firestore_doc_id}`);

    // Log persist.completed event
    await logEvent(
      request_id,
      'gcs',
      'persist.completed',
      'Firestore finalized',
      { firestoreDocId: firestore_doc_id, artifactCount: uploaded.length }
    );

    const response: FinalizeResponse = {
      success: true,
      firestore_doc_id,
      status: 'done'
    };

    res.status(200).json(response);
  } catch (err) {
    console.error('[finalize] Error:', err);
    const message = err instanceof Error ? err.message : String(err);

    // Log persist.failed event (request_id may not be available if parsing failed)
    const reqBody = req.body as Partial<FinalizeRequest>;
    if (reqBody?.request_id) {
      await logEvent(
        reqBody.request_id,
        'gcs',
        'persist.failed',
        `Failed to finalize: ${message}`,
        { error: message },
        'error'
      );
    }

    // Firestore rejects an update of a missing document with NOT_FOUND (gRPC code 5).
    if (typeof err === 'object' && err !== null && 'code' in err && err.code === 5) {
      const notFound: FinalizeErrorResponse = { error: 'Article not found', firestore_doc_id: reqBody?.firestore_doc_id };
      res.status(404).json(notFound);
      return;
    }

    const internal: FinalizeErrorResponse = { error: 'Internal error', message };
    res.status(500).json(internal);
  }
}

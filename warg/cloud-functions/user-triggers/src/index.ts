import { initializeApp, getApps } from 'firebase-admin/app';
import { getFirestore } from 'firebase-admin/firestore';
import { onDocumentCreated, onDocumentWritten } from 'firebase-functions/v2/firestore';
import { HttpsError, onCall } from 'firebase-functions/v2/https';
import { callGatewayBegin } from './gateway-client.js';
import { handleUserArticleCreated } from './handler.js';
import { handleArchiveRetry } from './retry.js';
import {
  PUBLIC_API_KEY,
  CF_ACCESS_CLIENT_ID,
  CF_ACCESS_CLIENT_SECRET,
  TYPESAFE_API_KEY,
  GEMINI_API_KEY,
  gatewayBeginConfig,
  getGatewayUrl,
} from './secrets.js';
import { TaggingConfigError } from './tagging/config.js';
import { askGemini } from './tagging/gemini-client.js';
import { askJev } from './tagging/jev-client.js';
import { loadReadabilityText } from './tagging/readability-text.js';
import { handleVocabularyWritten } from './tagging/description.js';
import type { TaggingDeps } from './tagging/run.js';
import { handleArticleTagWritten, handleSharedArticleReadable, handleUserArticleLinked } from './tagging/triggers.js';

// Initialize Firebase Admin
if (getApps().length === 0) {
  initializeApp();
}

/**
 * Firestore trigger: when a user saves an article
 *
 * Trigger path: users/{userId}/articles/{itemId}
 * Event: onCreate
 */
export const onUserArticleSave = onDocumentCreated(
  {
    document: 'users/{userId}/articles/{itemId}',
    secrets: [PUBLIC_API_KEY, CF_ACCESS_CLIENT_ID, CF_ACCESS_CLIENT_SECRET],
    // A failed link or archive start throws inside the handler's retry window,
    // so the event is delivered again instead of leaving the article unlinked.
    retry: true,
  },
  async (event) => {
    const snap = event.data;
    if (!snap) {
      console.log('No data in snapshot');
      return null;
    }

    const { userId, itemId } = event.params;
    await handleUserArticleCreated(
      { db: getFirestore(), userId, itemId, data: snap.data(), eventTimeMs: Date.parse(event.time) },
      { beginArchive: (payload) => callGatewayBegin(gatewayBeginConfig(getGatewayUrl()), payload) }
    );
    return null;
  }
);

/**
 * Callable: a signed-in person archives an article they saved again.
 *
 * Takes { itemId } and answers { outcome, reason? } (see retry.ts).
 *
 * App Check is not enforced: the Android app has no App Check provider yet, so
 * enforcing it would refuse every call. What bounds a caller is the sign-in
 * check here, the ownership check and claim of retry.ts, and its per-person
 * limit of started retries per hour. Turn on enforceAppCheck once the app sends
 * App Check tokens.
 */
export const retryArchive = onCall(
  {
    secrets: [PUBLIC_API_KEY, CF_ACCESS_CLIENT_ID, CF_ACCESS_CLIENT_SECRET],
    timeoutSeconds: 120,
    maxInstances: 5,
  },
  async (request) => {
    if (!request.auth) {
      throw new HttpsError('unauthenticated', 'Sign in to retry an archive');
    }
    const data: unknown = request.data;
    const itemId = typeof data === 'object' && data !== null && 'itemId' in data ? data.itemId : undefined;
    // Read before the claim, so a missing key fails with nothing claimed.
    const config = gatewayBeginConfig(getGatewayUrl());
    return handleArchiveRetry(
      { db: getFirestore(), userId: request.auth.uid, itemId },
      { beginArchive: (payload) => callGatewayBegin(config, payload, 1) }
    );
  }
);

/** The model requests of a tagging run: 60 s per attempt, 3 attempts. */
const JEV_TIMEOUT_MS = 60_000;
const JEV_MAX_ATTEMPTS = 3;

/** The Gemini requests of tagging and of tag descriptions: 60 s per attempt, 3 attempts. */
const GEMINI_TIMEOUT_MS = 60_000;
const GEMINI_MAX_ATTEMPTS = 3;

/** The Gemini key, read at call time; empty is a config failure of the run, not a crash. */
function geminiApiKey(): string {
  const apiKey = GEMINI_API_KEY.value();
  if (!apiKey) {
    throw new TaggingConfigError('GEMINI_API_KEY is not configured; create it as a Secret Manager secret');
  }
  return apiKey;
}

/** The real dependencies of a tagging run. The keys are read inside the run, never at module load. */
const taggingDeps: TaggingDeps = {
  loadText: (gcsPath) => loadReadabilityText(gcsPath),
  askJev: (request, config) => {
    const apiKey = TYPESAFE_API_KEY.value();
    if (!apiKey) {
      throw new TaggingConfigError('TYPESAFE_API_KEY is not configured; create it as a Secret Manager secret');
    }
    return askJev({ apiUrl: config.apiUrl, apiKey, timeoutMs: JEV_TIMEOUT_MS, maxAttempts: JEV_MAX_ATTEMPTS }, request);
  },
  askGemini: (request, config) =>
    askGemini(
      {
        apiUrl: config.geminiApiUrl,
        apiKey: geminiApiKey(),
        model: config.geminiModel,
        timeoutMs: GEMINI_TIMEOUT_MS,
        maxAttempts: GEMINI_MAX_ATTEMPTS,
      },
      request
    ),
};

/**
 * Firestore trigger: a shared article was written. When its readability
 * archive has just succeeded, every reader who saved it is tagged.
 *
 * Trigger path: articles/{articleId}
 * Event: onWrite
 */
export const onSharedArticleReadable = onDocumentWritten(
  {
    document: 'articles/{articleId}',
    secrets: [TYPESAFE_API_KEY, GEMINI_API_KEY],
    // A run that failed for a passing reason throws inside the tagging retry
    // window, so the event is delivered again with backoff.
    retry: true,
    timeoutSeconds: 300,
  },
  async (event) => {
    await handleSharedArticleReadable(
      {
        db: getFirestore(),
        articleId: event.params.articleId,
        before: event.data?.before.data(),
        after: event.data?.after.data(),
        eventTimeMs: Date.parse(event.time),
      },
      taggingDeps
    );
    return null;
  }
);

/**
 * Firestore trigger: a reader's article was written. When the write linked it
 * to a shared article that is already readable, that reader is tagged.
 *
 * Trigger path: users/{userId}/articles/{itemId}
 * Event: onWrite
 */
export const onUserArticleLinked = onDocumentWritten(
  {
    document: 'users/{userId}/articles/{itemId}',
    secrets: [TYPESAFE_API_KEY, GEMINI_API_KEY],
    retry: true,
    timeoutSeconds: 300,
  },
  async (event) => {
    await handleUserArticleLinked(
      {
        db: getFirestore(),
        userId: event.params.userId,
        itemId: event.params.itemId,
        before: event.data?.before.data(),
        after: event.data?.after.data(),
        eventTimeMs: Date.parse(event.time),
      },
      taggingDeps
    );
    return null;
  }
);

/**
 * Firestore trigger: a vocabulary entry of a reader was written. When the
 * entry has no description yet, its description is built once from the
 * reader's articles that carry the tag.
 *
 * Trigger path: users/{userId}/tagVocabulary/{name}
 * Event: onWrite
 */
export const onTagVocabularyWritten = onDocumentWritten(
  {
    document: 'users/{userId}/tagVocabulary/{name}',
    secrets: [GEMINI_API_KEY],
    // A passing Gemini failure throws inside the tagging retry window, so the
    // event is delivered again with backoff.
    retry: true,
    timeoutSeconds: 300,
  },
  async (event) => {
    await handleVocabularyWritten(
      {
        db: getFirestore(),
        userId: event.params.userId,
        name: event.params.name,
        after: event.data?.after.data(),
        eventTimeMs: Date.parse(event.time),
      },
      { askGemini: taggingDeps.askGemini }
    );
    return null;
  }
);

/**
 * Firestore trigger: a tag of a reader's article was written. When the reader
 * applied the tag by hand, their vocabulary gets an approved entry for it
 * unless one exists, so tagging runs score it. It binds no secret and is not
 * behind the tagging kill switch.
 *
 * Trigger path: users/{userId}/articles/{itemId}/tags/{tagId}
 * Event: onWrite
 */
export const onArticleTagWritten = onDocumentWritten(
  {
    document: 'users/{userId}/articles/{itemId}/tags/{tagId}',
    // A Firestore error throws inside the tagging retry window, so the event
    // is delivered again with backoff.
    retry: true,
    timeoutSeconds: 60,
  },
  async (event) => {
    await handleArticleTagWritten({
      db: getFirestore(),
      userId: event.params.userId,
      itemId: event.params.itemId,
      before: event.data?.before.data(),
      after: event.data?.after.data(),
      eventTimeMs: Date.parse(event.time),
    });
    return null;
  }
);

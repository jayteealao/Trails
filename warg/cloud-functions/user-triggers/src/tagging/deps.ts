import { TaggingConfigError } from './config.js';
import { askGemini } from './gemini-client.js';
import { askJev } from './jev-client.js';
import { loadReadabilityText } from './readability-text.js';
import type { TaggingDeps } from './run.js';

/** The model requests of a tagging run and of tag descriptions: 60 s per attempt, 3 attempts. */
const TIMEOUT_MS = 60_000;
const MAX_ATTEMPTS = 3;

/** A key read at call time; empty is a config failure of the run, not a crash. */
function requireKey(name: string, read: () => string): string {
  const apiKey = read();
  if (!apiKey) {
    throw new TaggingConfigError(`${name} is not configured; create it as a Secret Manager secret`);
  }
  return apiKey;
}

/**
 * The real dependencies of a tagging run: the readability text from GCS and
 * the Jev and Gemini clients. The keys are read inside each call, never when
 * the dependencies are made, so the Functions read their secrets at run time
 * and an operator script reads its environment.
 */
export function makeTaggingDeps(keys: { typesafeApiKey: () => string; geminiApiKey: () => string }): TaggingDeps {
  return {
    loadText: (gcsPath) => loadReadabilityText(gcsPath),
    askJev: (request, config) =>
      askJev(
        {
          apiUrl: config.apiUrl,
          apiKey: requireKey('TYPESAFE_API_KEY', keys.typesafeApiKey),
          timeoutMs: TIMEOUT_MS,
          maxAttempts: MAX_ATTEMPTS,
        },
        request
      ),
    askGemini: (request, config) =>
      askGemini(
        {
          apiUrl: config.geminiApiUrl,
          apiKey: requireKey('GEMINI_API_KEY', keys.geminiApiKey),
          model: config.geminiModel,
          timeoutMs: TIMEOUT_MS,
          maxAttempts: MAX_ATTEMPTS,
        },
        request
      ),
  };
}

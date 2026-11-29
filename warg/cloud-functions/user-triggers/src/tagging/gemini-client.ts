/**
 * The client of the Gemini API: one POST to models/{model}:generateContent
 * with a system instruction, one user turn and a JSON response schema. Built
 * on the platform fetch with the same attempt, timeout and backoff rules as
 * the Jev client.
 *
 * The key goes in the `x-goog-api-key` header, never in the URL, and no error
 * message of this module carries it. The body sends no sampling parameters:
 * Gemini 3.x models ignore them and will refuse them.
 */
import { attemptOnce, errorDetail, isRetryableStatus, sleep } from './jev-client.js';

export interface GeminiClientConfig {
  apiUrl: string;
  apiKey: string;
  model: string;
  /** Per attempt. */
  timeoutMs: number;
  maxAttempts: number;
  /** The first backoff; attempt n waits backoffMs * 2^n. */
  backoffMs?: number;
}

export interface GeminiRequest {
  systemInstruction: string;
  /** The one user turn. */
  userText: string;
  /** The JSON schema of the reply. The API strips length keywords, so the caller checks lengths. */
  schema: Record<string, unknown>;
}

export interface GeminiReply {
  /** The text of the first candidate's parts, joined; absent when the reply has none. */
  text?: string;
  /** `promptFeedback.blockReason`: the prompt was blocked and there is no candidate. */
  blocked?: string;
  /** `candidates[0].finishReason`; `STOP` is a complete answer. */
  finishReason?: string;
  usage: { promptTokens?: number; outputTokens?: number };
  status: number;
  retries: number;
  latencyMs: number;
}

/** The status of a failed call: the HTTP status, `timeout`, or `network` for a dropped connection. */
export type GeminiFailureStatus = number | 'timeout' | 'network';

/** Gemini was busy, down or slow on every attempt. Passing: a later run may succeed. */
export class GeminiUnavailableError extends Error {
  readonly status: GeminiFailureStatus;
  readonly retries: number;
  readonly latencyMs: number;

  constructor(status: GeminiFailureStatus, detail: string, retries: number, latencyMs: number) {
    super(`Gemini unavailable: ${status} ${detail}`);
    this.name = 'GeminiUnavailableError';
    this.status = status;
    this.retries = retries;
    this.latencyMs = latencyMs;
  }
}

/** Gemini refused the request (a 4xx other than 408 and 429): a bad model name, schema or key. */
export class GeminiRejectedError extends Error {
  readonly status: number;
  readonly retries: number;
  readonly latencyMs: number;

  constructor(status: number, detail: string, retries: number, latencyMs: number) {
    super(`Gemini rejected the request: ${status} ${detail}`);
    this.name = 'GeminiRejectedError';
    this.status = status;
    this.retries = retries;
    this.latencyMs = latencyMs;
  }
}

function isRecord(value: unknown): value is Record<string, unknown> {
  return typeof value === 'object' && value !== null && !Array.isArray(value);
}

function optionalNumber(value: unknown): number | undefined {
  return typeof value === 'number' && Number.isFinite(value) ? value : undefined;
}

/** The parts of a generateContent reply that the run reads. */
export function parseGeminiBody(body: unknown): Pick<GeminiReply, 'text' | 'blocked' | 'finishReason' | 'usage'> {
  const reply: Pick<GeminiReply, 'text' | 'blocked' | 'finishReason' | 'usage'> = { usage: {} };
  if (!isRecord(body)) return reply;

  const feedback = body['promptFeedback'];
  if (isRecord(feedback) && typeof feedback['blockReason'] === 'string') reply.blocked = feedback['blockReason'];

  const candidates = body['candidates'];
  const first = Array.isArray(candidates) ? candidates[0] : undefined;
  if (isRecord(first)) {
    if (typeof first['finishReason'] === 'string') reply.finishReason = first['finishReason'];
    const content = first['content'];
    const parts = isRecord(content) ? content['parts'] : undefined;
    if (Array.isArray(parts)) {
      const texts = parts.flatMap((part) => (isRecord(part) && typeof part['text'] === 'string' ? [part['text']] : []));
      if (texts.length > 0) reply.text = texts.join('');
    }
  }

  const usage = body['usageMetadata'];
  if (isRecord(usage)) {
    const promptTokens = optionalNumber(usage['promptTokenCount']);
    const outputTokens = optionalNumber(usage['candidatesTokenCount']);
    if (promptTokens !== undefined) reply.usage.promptTokens = promptTokens;
    if (outputTokens !== undefined) reply.usage.outputTokens = outputTokens;
  }
  return reply;
}

/**
 * Sends one generateContent request. Retries 408, 429, 5xx, a timeout and a
 * dropped connection with backoff, up to `maxAttempts` attempts in all.
 * Throws `GeminiUnavailableError` when every attempt failed that way, and
 * `GeminiRejectedError` at once for any other 4xx. A blocked prompt or a cut
 * answer is a reply, not an error: the caller judges it.
 */
export async function askGemini(
  config: GeminiClientConfig,
  request: GeminiRequest,
  fetchImpl: typeof fetch = fetch
): Promise<GeminiReply> {
  const started = Date.now();
  const url = `${config.apiUrl.replace(/\/+$/, '')}/v1beta/models/${encodeURIComponent(config.model)}:generateContent`;
  const init: RequestInit = {
    method: 'POST',
    headers: { 'Content-Type': 'application/json', 'x-goog-api-key': config.apiKey },
    body: JSON.stringify({
      systemInstruction: { parts: [{ text: request.systemInstruction }] },
      contents: [{ role: 'user', parts: [{ text: request.userText }] }],
      generationConfig: {
        responseMimeType: 'application/json',
        responseJsonSchema: request.schema,
        thinkingConfig: { thinkingLevel: 'MINIMAL' },
      },
    }),
  };
  const backoffMs = config.backoffMs ?? 500;
  let last: GeminiUnavailableError | undefined;

  for (let attempt = 0; attempt < config.maxAttempts; attempt++) {
    const result = await attemptOnce(url, init, config.timeoutMs, fetchImpl);
    const latencyMs = Date.now() - started;

    if (result.kind === 'response') {
      if (result.status >= 200 && result.status < 300) {
        let parsed: unknown;
        try {
          parsed = JSON.parse(result.body);
        } catch {
          throw new GeminiUnavailableError(result.status, 'the reply is not JSON', attempt, latencyMs);
        }
        return { ...parseGeminiBody(parsed), status: result.status, retries: attempt, latencyMs };
      }
      const detail = errorDetail(result.body, config.apiKey);
      if (!isRetryableStatus(result.status)) {
        throw new GeminiRejectedError(result.status, detail, attempt, latencyMs);
      }
      last = new GeminiUnavailableError(result.status, detail, attempt, latencyMs);
    } else if (result.kind === 'timeout') {
      last = new GeminiUnavailableError('timeout', `no reply within ${config.timeoutMs} ms`, attempt, latencyMs);
    } else {
      last = new GeminiUnavailableError('network', errorDetail(result.detail, config.apiKey), attempt, latencyMs);
    }

    if (attempt < config.maxAttempts - 1) await sleep(backoffMs * 2 ** attempt);
  }

  throw last ?? new GeminiUnavailableError('network', 'no attempt was made', 0, Date.now() - started);
}

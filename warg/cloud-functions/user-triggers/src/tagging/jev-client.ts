/**
 * The client of the TypeSafe System One API (Jev): one POST to /v1/systemone
 * carrying the state and the questions, answered with one probability per
 * question key. Built on the platform fetch, shaped like the gateway client of
 * this package: a timeout per attempt and backoff on the statuses that pass.
 *
 * No error message or log line of this module carries the API key.
 */

/** A yes/no question whose answer is a probability in [0, 1]. */
export interface JevNoul {
  type: 'noul';
  instructions: string;
  criteria: { true: string; false: string };
}

export interface JevRequest {
  model: string;
  state: Record<string, unknown>;
  questions: Record<string, JevNoul>;
}

export interface JevClientConfig {
  apiUrl: string;
  apiKey: string;
  /** Per attempt. */
  timeoutMs: number;
  maxAttempts: number;
  /** The first backoff; attempt n waits backoffMs * 2^n. */
  backoffMs?: number;
}

export interface JevAnswer {
  /** The probability per question key that was sent; any other key of the reply is dropped. */
  answers: Record<string, number>;
  usage: { inputTokens?: number };
  status: number;
  retries: number;
  latencyMs: number;
}

/** The status of a failed call: the HTTP status, `timeout`, or `network` for a dropped connection. */
export type JevFailureStatus = number | 'timeout' | 'network';

/** Jev was busy, down or slow on every attempt. Passing: a later run may succeed. */
export class JevUnavailableError extends Error {
  readonly status: JevFailureStatus;
  readonly retries: number;
  readonly latencyMs: number;

  constructor(status: JevFailureStatus, detail: string, retries: number, latencyMs: number) {
    super(`Jev unavailable: ${status} ${detail}`);
    this.name = 'JevUnavailableError';
    this.status = status;
    this.retries = retries;
    this.latencyMs = latencyMs;
  }
}

/** Jev refused the request (a 4xx other than 408 and 429). Retrying the same request does not help. */
export class JevRejectedError extends Error {
  readonly status: number;
  /** The reply body, cut short and with the key removed. */
  readonly detail: string;
  readonly retries: number;
  readonly latencyMs: number;

  constructor(status: number, detail: string, retries: number, latencyMs: number) {
    super(`Jev rejected the request: ${status} ${detail}`);
    this.name = 'JevRejectedError';
    this.status = status;
    this.detail = detail;
    this.retries = retries;
    this.latencyMs = latencyMs;
  }
}

const BODY_LIMIT = 300;

/**
 * Whether Jev refused the request for being longer than the model's context
 * (`400 max_tokens_exceeded`: the state with all questions, or the state with
 * any one question). The same request with a shorter text may pass.
 */
export function isTooLong(error: unknown): boolean {
  return error instanceof JevRejectedError && error.status === 400 && error.detail.includes('max_tokens_exceeded');
}

/** 408, 429 and 5xx pass; a later attempt may succeed. */
export function isRetryableStatus(status: number): boolean {
  return status === 408 || status === 429 || status >= 500;
}

export function sleep(ms: number): Promise<void> {
  return new Promise((resolve) => setTimeout(resolve, ms));
}

/** A response body for an error message: cut short, with the key removed should the service echo it. */
export function errorDetail(body: string, apiKey: string): string {
  const safe = apiKey ? body.split(apiKey).join('[redacted]') : body;
  return safe.slice(0, BODY_LIMIT);
}

function isRecord(value: unknown): value is Record<string, unknown> {
  return typeof value === 'object' && value !== null && !Array.isArray(value);
}

/**
 * The probabilities of a reply, for the keys that were sent. An entry whose
 * `noul` is not a finite number in [0, 1] is dropped, as is any key that was
 * not asked, so the reply can never name a tag outside the request.
 */
export function parseAnswers(body: unknown, sentKeys: ReadonlySet<string>): Pick<JevAnswer, 'answers' | 'usage'> {
  const answers: Record<string, number> = {};
  const raw = isRecord(body) ? body['answers'] : undefined;
  if (isRecord(raw)) {
    for (const [key, entry] of Object.entries(raw)) {
      if (!sentKeys.has(key) || !isRecord(entry)) continue;
      const p = entry['noul'];
      if (typeof p === 'number' && Number.isFinite(p) && p >= 0 && p <= 1) answers[key] = p;
    }
  }
  const usage = isRecord(body) && isRecord(body['usage']) ? body['usage'] : {};
  const inputTokens = usage['input_tokens'];
  return { answers, usage: typeof inputTokens === 'number' ? { inputTokens } : {} };
}

export type Attempt =
  | { kind: 'response'; status: number; body: string }
  | { kind: 'timeout' }
  | { kind: 'network'; detail: string };

/** One request with its own timeout: the response, a timeout, or a dropped connection. */
export async function attemptOnce(
  url: string,
  init: RequestInit,
  timeoutMs: number,
  fetchImpl: typeof fetch
): Promise<Attempt> {
  const controller = new AbortController();
  const timer = setTimeout(() => controller.abort(), timeoutMs);
  try {
    const response = await fetchImpl(url, { ...init, signal: controller.signal });
    const body = await response.text();
    return { kind: 'response', status: response.status, body };
  } catch (error) {
    if (controller.signal.aborted) return { kind: 'timeout' };
    return { kind: 'network', detail: error instanceof Error ? error.message : String(error) };
  } finally {
    clearTimeout(timer);
  }
}

/**
 * Asks Jev every question of the request in one call. Retries 408, 429, 5xx
 * (529 included), a timeout and a dropped connection with backoff, up to
 * `maxAttempts` attempts in all. Throws `JevUnavailableError` when every
 * attempt failed that way, and `JevRejectedError` at once for any other 4xx.
 */
export async function askJev(
  config: JevClientConfig,
  request: JevRequest,
  fetchImpl: typeof fetch = fetch
): Promise<JevAnswer> {
  const started = Date.now();
  const url = `${config.apiUrl.replace(/\/+$/, '')}/v1/systemone`;
  const init: RequestInit = {
    method: 'POST',
    headers: { 'Content-Type': 'application/json', Authorization: `Bearer ${config.apiKey}` },
    body: JSON.stringify({ model: request.model, state: request.state, questions: request.questions }),
  };
  const sentKeys = new Set(Object.keys(request.questions));
  const backoffMs = config.backoffMs ?? 500;
  let last: JevUnavailableError | undefined;

  for (let attempt = 0; attempt < config.maxAttempts; attempt++) {
    const result = await attemptOnce(url, init, config.timeoutMs, fetchImpl);
    const latencyMs = Date.now() - started;

    if (result.kind === 'response') {
      if (result.status >= 200 && result.status < 300) {
        let parsed: unknown;
        try {
          parsed = JSON.parse(result.body);
        } catch {
          throw new JevUnavailableError(result.status, 'the reply is not JSON', attempt, latencyMs);
        }
        return { ...parseAnswers(parsed, sentKeys), status: result.status, retries: attempt, latencyMs };
      }
      const detail = errorDetail(result.body, config.apiKey);
      if (!isRetryableStatus(result.status)) {
        throw new JevRejectedError(result.status, detail, attempt, latencyMs);
      }
      last = new JevUnavailableError(result.status, detail, attempt, latencyMs);
    } else if (result.kind === 'timeout') {
      last = new JevUnavailableError('timeout', `no reply within ${config.timeoutMs} ms`, attempt, latencyMs);
    } else {
      last = new JevUnavailableError('network', errorDetail(result.detail, config.apiKey), attempt, latencyMs);
    }

    if (attempt < config.maxAttempts - 1) await sleep(backoffMs * 2 ** attempt);
  }

  throw last ?? new JevUnavailableError('network', 'no attempt was made', 0, Date.now() - started);
}

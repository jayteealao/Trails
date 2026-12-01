import { readFileSync } from 'node:fs';

import { TAGGING_DEFAULTS, type TaggingConfig } from '../src/tagging/config.js';
import { askGemini } from '../src/tagging/gemini-client.js';
import { askJev, type JevRequest } from '../src/tagging/jev-client.js';
import { ANY_FIT_KEY, IS_PAGE_KEY } from '../src/tagging/questions.js';
import type { TaggingDeps } from '../src/tagging/run.js';

/**
 * Fakes for the tagging emulator tests. The Jev fake runs the real client
 * over a scripted fetch, so retries, timeouts and the dropping of unsent keys
 * are the real code; only the network is fake.
 */

const fixtureUrl = (name: string) => new URL(`./fixtures/${name}`, import.meta.url);

/** The synthetic reply of fixtures/jev-mixed-response.json: probability by tag name. */
export function fixtureScores(): Record<string, number> {
  const parsed: unknown = JSON.parse(readFileSync(fixtureUrl('jev-mixed-response.json'), 'utf8'));
  const scores: Record<string, number> = {};
  const answers = typeof parsed === 'object' && parsed !== null && 'answers' in parsed ? parsed.answers : undefined;
  if (typeof answers !== 'object' || answers === null) throw new Error('fixture has no answers');
  for (const [name, entry] of Object.entries(answers)) {
    const p: unknown = typeof entry === 'object' && entry !== null && 'noul' in entry ? entry.noul : undefined;
    if (typeof p === 'number') scores[name] = p;
  }
  return scores;
}

export function injectedText(): string {
  return readFileSync(fixtureUrl('readability-injected.md'), 'utf8');
}

export function testConfig(overrides: Partial<TaggingConfig> = {}): TaggingConfig {
  return {
    enabled: true,
    model: TAGGING_DEFAULTS.model,
    applyThreshold: 0.7,
    suggestThreshold: 0.5,
    maxTextChars: TAGGING_DEFAULTS.maxTextChars,
    apiUrl: 'https://jev.test',
    geminiModel: TAGGING_DEFAULTS.geminiModel,
    geminiApiUrl: 'https://gemini.test',
    newTagThreshold: 0.9,
    tagNameMaxChars: TAGGING_DEFAULTS.tagNameMaxChars,
    descriptionSourceArticles: TAGGING_DEFAULTS.descriptionSourceArticles,
    anyFitThreshold: 0.5,
    pageThreshold: 0.3,
    activeDays: 30,
    readers: [],
    maxTagsPerRun: TAGGING_DEFAULTS.maxTagsPerRun,
    descriptionDailyLimit: TAGGING_DEFAULTS.descriptionDailyLimit,
    ...overrides,
  };
}

/** The tag name that a question of the request asks about. */
function nameOf(instructions: string): string | undefined {
  return /^Does the tag "(.*)" fit `article`\?$/.exec(instructions)?.[1];
}

/** A synthetic generateContent reply body from fixtures/. */
export function geminiFixture(name: string): unknown {
  return JSON.parse(readFileSync(fixtureUrl(name), 'utf8'));
}

/** One case of fixtures/gemini-bad-proposals.json. */
export function badProposal(name: string): unknown {
  const parsed = geminiFixture('gemini-bad-proposals.json');
  const cases = typeof parsed === 'object' && parsed !== null && 'cases' in parsed ? parsed.cases : undefined;
  const reply = typeof cases === 'object' && cases !== null && name in cases ? Reflect.get(cases, name) : undefined;
  if (reply === undefined) throw new Error(`no bad proposal ${name}`);
  return reply;
}

export interface FakeGemini {
  askGemini: TaggingDeps['askGemini'];
  /** Every request body that reached the fake network, in order. */
  requests: Array<{ systemInstruction: { parts: { text: string }[] }; contents: { parts: { text: string }[] }[] }>;
  /** Fetch calls made, retries included. */
  fetches: () => number;
  /** The text of the user turn of request n. */
  userText: (n?: number) => string;
}

/**
 * A Gemini service that answers each fetch with the next of `replies` (a
 * generateContent body; the last one repeats), default the proposal fixture.
 * `failFirst` fetches answer `failStatus` (503) first; `hang` makes every
 * fetch wait until the client's timeout aborts it. The real client runs over
 * it with 3 attempts and no backoff.
 */
export function fakeGemini(
  options: { replies?: unknown[]; failFirst?: number; failStatus?: number; hang?: boolean } = {}
): FakeGemini {
  const replies = options.replies ?? [geminiFixture('gemini-proposal-response.json')];
  const requests: FakeGemini['requests'] = [];
  let fetches = 0;
  let answered = 0;
  const fetchImpl: typeof fetch = async (_input, init) => {
    fetches++;
    if (typeof init?.body === 'string') requests.push(JSON.parse(init.body));
    if (options.hang) {
      return new Promise<Response>((_resolve, reject) => {
        init?.signal?.addEventListener('abort', () => reject(new Error('aborted')));
      });
    }
    if (fetches <= (options.failFirst ?? 0)) return new Response('unavailable', { status: options.failStatus ?? 503 });
    const reply = replies[Math.min(answered, replies.length - 1)];
    answered++;
    return new Response(JSON.stringify(reply), { status: 200 });
  };
  return {
    requests,
    fetches: () => fetches,
    userText: (n = 0) => requests[n]?.contents[0]?.parts[0]?.text ?? '',
    askGemini: (request, config) =>
      askGemini(
        { apiUrl: config.geminiApiUrl, apiKey: 'test-gemini-key', model: config.geminiModel, timeoutMs: 50, maxAttempts: 3, backoffMs: 0 },
        request,
        fetchImpl
      ),
  };
}

export interface FakeJev {
  askJev: TaggingDeps['askJev'];
  /** Every request body that reached the fake network, in order. */
  requests: JevRequest[];
  /** Fetch calls made, retries included. */
  fetches: () => number;
}

/**
 * A Jev service that answers each question from `scores` by its tag name.
 * `failFirst` fetches answer 529 first; `hang` makes every fetch wait until
 * the client's timeout aborts it; `extra` adds answers under keys that were
 * not sent; `anyFit` answers the "does any tag fit?" question (unanswered
 * when absent); `isPage` answers the "is the text a web page?" question
 * (default 0.95; `null` leaves it unanswered); a request whose article text is
 * longer than `tooLongAbove` characters is refused with Jev's
 * `400 max_tokens_exceeded`. A proposed tag is scored by its name from
 * `scores` too.
 */
export function fakeJev(
  options: {
    scores?: Record<string, number>;
    failFirst?: number;
    hang?: boolean;
    extra?: Record<string, number>;
    anyFit?: number;
    isPage?: number | null;
    tooLongAbove?: number;
  } = {}
): FakeJev {
  const scores = options.scores ?? fixtureScores();
  const requests: JevRequest[] = [];
  let fetches = 0;
  const fetchImpl: typeof fetch = async (_input, init) => {
    fetches++;
    const body: unknown = typeof init?.body === 'string' ? JSON.parse(init.body) : undefined;
    if (isJevRequest(body)) requests.push(body);
    if (options.hang) {
      return new Promise<Response>((_resolve, reject) => {
        init?.signal?.addEventListener('abort', () => reject(new Error('aborted')));
      });
    }
    if (fetches <= (options.failFirst ?? 0)) return new Response('overloaded', { status: 529 });
    if (options.tooLongAbove !== undefined && isJevRequest(body) && articleText(body).length > options.tooLongAbove) {
      return new Response(
        JSON.stringify({ detail: { code: 'max_tokens_exceeded', message: 'The request is longer than the model context.' } }),
        { status: 400 }
      );
    }
    const answers: Record<string, { noul: number }> = {};
    if (isJevRequest(body)) {
      for (const [key, question] of Object.entries(body.questions)) {
        const name = nameOf(question.instructions);
        const p = name === undefined ? undefined : scores[name];
        if (p !== undefined) answers[key] = { noul: p };
      }
      if (ANY_FIT_KEY in body.questions && options.anyFit !== undefined) answers[ANY_FIT_KEY] = { noul: options.anyFit };
      const isPage = options.isPage === undefined ? 0.95 : options.isPage;
      if (IS_PAGE_KEY in body.questions && isPage !== null) answers[IS_PAGE_KEY] = { noul: isPage };
    }
    for (const [key, p] of Object.entries(options.extra ?? {})) answers[key] = { noul: p };
    return new Response(JSON.stringify({ answers, usage: { input_tokens: 1234 } }), { status: 200 });
  };
  return {
    requests,
    fetches: () => fetches,
    askJev: (request, config) =>
      askJev({ apiUrl: config.apiUrl, apiKey: 'test-key', timeoutMs: 50, maxAttempts: 3, backoffMs: 0 }, request, fetchImpl),
  };
}

function isJevRequest(value: unknown): value is JevRequest {
  return typeof value === 'object' && value !== null && 'questions' in value && 'state' in value;
}

/** The article text in the state of a request, or '' when it has none. */
export function articleText(request: JevRequest): string {
  const article = request.state['article'];
  const text = typeof article === 'object' && article !== null ? Reflect.get(article, 'text') : undefined;
  return typeof text === 'string' ? text : '';
}

export interface FakeText {
  loadText: TaggingDeps['loadText'];
  loads: string[];
}

/** A text loader that answers `text` for any path and records each path. */
export function fakeText(text = '# A title\n\nAn article about systems programming.'): FakeText {
  const loads: string[] = [];
  return {
    loads,
    loadText: async (gcsPath) => {
      loads.push(gcsPath);
      return text;
    },
  };
}

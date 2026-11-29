import { readFileSync } from 'node:fs';

import { TAGGING_DEFAULTS, type TaggingConfig } from '../src/tagging/config.js';
import { askJev, type JevRequest } from '../src/tagging/jev-client.js';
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
    ...overrides,
  };
}

/** The tag name that a question of the request asks about. */
function nameOf(instructions: string): string | undefined {
  return /^Does the tag "(.*)" fit `article`\?$/.exec(instructions)?.[1];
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
 * not sent.
 */
export function fakeJev(
  options: { scores?: Record<string, number>; failFirst?: number; hang?: boolean; extra?: Record<string, number> } = {}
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
    const answers: Record<string, { noul: number }> = {};
    if (isJevRequest(body)) {
      for (const [key, question] of Object.entries(body.questions)) {
        const name = nameOf(question.instructions);
        const p = name === undefined ? undefined : scores[name];
        if (p !== undefined) answers[key] = { noul: p };
      }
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

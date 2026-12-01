import type { DocumentReference, Firestore } from 'firebase-admin/firestore';
import type { TaggingConfig } from '@warg/user-triggers/dist/shared/tagging/config.js';
import type { GeminiReply, GeminiRequest } from '@warg/user-triggers/dist/shared/tagging/gemini-client.js';
import { JevUnavailableError, type JevAnswer, type JevRequest } from '@warg/user-triggers/dist/shared/tagging/jev-client.js';
import type { TaggingDeps } from '@warg/user-triggers/dist/shared/tagging/run.js';

import type { PoolOptions } from '../tag-backfill-pool.js';

/**
 * A synthetic library for the tag backfill suite: one reader, 20 saved
 * articles of every kind the backfill meets, their shared articles, a
 * vocabulary, and deterministic fakes of the text store and both models.
 * Synthetic ids, titles and text only.
 */

export const USER = 'TEST_TAG_BACKFILL_USER';
export const AT = 1_764_460_800_000;

export const CONFIG: TaggingConfig = {
  enabled: true,
  model: 'jev-test',
  applyThreshold: 0.7,
  suggestThreshold: 0.5,
  maxTextChars: 60_000,
  apiUrl: 'https://jev.test',
  geminiModel: 'gemini-test',
  geminiApiUrl: 'https://gemini.test',
  newTagThreshold: 0.9,
  tagNameMaxChars: 32,
  descriptionSourceArticles: 5,
  anyFitThreshold: 0.5,
  pageThreshold: 0.3,
  activeDays: 30,
  readers: [],
  maxTagsPerRun: 400,
  descriptionDailyLimit: 50,
};

export const POOL: PoolOptions = { concurrency: 2, maxRounds: 4, baseBackoffMs: 30_000, maxBackoffMs: 600_000, sleep: async () => {} };

interface ArticleFixture {
  id: string;
  /** Tags already on the article: name → stored doc fields. */
  tags?: Record<string, Record<string, unknown>>;
  deleted?: boolean;
  unlinked?: boolean;
  /** The shared article's readability text is not there yet. */
  noText?: boolean;
  alreadyTagged?: boolean;
  /** Jev's probability per tag name; any other name gets no answer. */
  scores?: Record<string, number>;
  /** Jev's answer to "does any tag fit?" (default 0.9). */
  anyFit?: number;
  /** Gemini's proposal for the article, when asked. */
  proposal?: string;
}

const manual = { state: 'applied', origin: 'manual', updatedAt: 1 };

/** The 20 articles, each named for what it tests. */
export const ARTICLES: ArticleFixture[] = [
  { id: 'art01', tags: { rust: manual }, scores: { rust: 0.92, databases: 0.2 } },
  { id: 'art02', tags: { databases: manual }, scores: { databases: 0.85 } },
  {
    id: 'art03',
    tags: { gardening: { state: 'removed', origin: 'auto', probability: 0.88, updatedAt: 5 } },
    scores: { gardening: 0.95, rust: 0.75 },
  },
  {
    id: 'art04',
    tags: { databases: { state: 'suggested', origin: 'auto', probability: 0.61, updatedAt: 5 } },
    scores: { databases: 0.61, cooking: 0.55 },
  },
  { id: 'art05', scores: { webassembly: 0.95, rust: 0.6 } },
  { id: 'art06', deleted: true, tags: { rust: manual }, scores: { rust: 0.99 } },
  { id: 'art07', unlinked: true, scores: { rust: 0.99 } },
  { id: 'art08', noText: true, scores: { rust: 0.99 } },
  { id: 'art09', alreadyTagged: true, scores: { rust: 0.99 } },
  { id: 'art10', scores: { rust: 0.1, zig: 0.95 }, anyFit: 0.1, proposal: 'zig' },
  { id: 'art11', scores: { cooking: 0.2, haskell: 0.6 }, anyFit: 0.1, proposal: 'haskell' },
  { id: 'art12', tags: { rust: manual }, scores: { rust: 0.66 } },
  { id: 'art13', tags: { rust: manual, databases: manual }, scores: { rust: 0.81, databases: 0.93 } },
  { id: 'art14', scores: { cooking: 0.9 } },
  {
    id: 'art15',
    tags: { gardening: { state: 'applied', origin: 'auto', probability: 0.8, updatedAt: 5 } },
    scores: { gardening: 0.4 },
    proposal: 'Gardening',
  },
  { id: 'art16', scores: { gardening: 0.72 } },
  { id: 'art17', tags: { databases: manual }, scores: { databases: 0.45, rust: 0.52 } },
  { id: 'art18', scores: { webassembly: 0.7 } },
  { id: 'art19', scores: { rust: 0.98, databases: 0.71 } },
  { id: 'art20', tags: { gardening: manual }, scores: { gardening: 0.88 } },
];

export const VOCABULARY: Record<string, Record<string, unknown>> = {
  rust: { name: 'rust', state: 'approved', origin: 'manual', createdAt: 1, updatedAt: 1 },
  databases: { name: 'databases', state: 'approved', origin: 'manual', createdAt: 1, updatedAt: 1 },
  // No article carries cooking, so its description has no source.
  cooking: { name: 'cooking', state: 'approved', origin: 'manual', createdAt: 1, updatedAt: 1 },
  gardening: {
    name: 'gardening',
    state: 'approved',
    origin: 'manual',
    description: 'Articles about growing plants.',
    createdAt: 1,
    updatedAt: 1,
  },
  webassembly: {
    name: 'webassembly',
    state: 'pending',
    origin: 'gemini',
    description: 'Articles about WebAssembly.',
    createdAt: 1,
    updatedAt: 1,
  },
};

const sharedId = (id: string) => `shared-${id}`;
const titleOf = (id: string) => `Title ${id}`;
const gcsPathOf = (id: string) => `gs://test-bucket/archives/${sharedId(id)}/readability/output.md.gz`;

/** Writes the library, its shared articles and the vocabulary. */
export async function seedLibrary(db: Firestore): Promise<void> {
  const user = db.collection('users').doc(USER);
  for (const [name, entry] of Object.entries(VOCABULARY)) await user.collection('tagVocabulary').doc(name).set(entry);
  for (const article of ARTICLES) {
    await db
      .collection('articles')
      .doc(sharedId(article.id))
      .set({
        item_id: sharedId(article.id),
        url: `https://example.com/${article.id}`,
        metadata: { title: titleOf(article.id) },
        archives: article.noText
          ? { readability: { status: 'pending' } }
          : { readability: { status: 'success', gcs_path: gcsPathOf(article.id) } },
      });
    const ref = user.collection('articles').doc(article.id);
    await ref.set({
      url: `https://example.com/${article.id}`,
      title: titleOf(article.id),
      excerpt: `An excerpt of ${article.id}.`,
      ...(article.unlinked ? {} : { canonicalId: sharedId(article.id) }),
      ...(article.deleted ? { deletedAt: 5 } : {}),
    });
    for (const [tag, fields] of Object.entries(article.tags ?? {})) {
      await ref.collection('tags').doc(`${article.id}_${tag}`).set({ itemId: article.id, tag, ...fields });
    }
    if (article.alreadyTagged) await ref.collection('tagging').doc('status').set({ status: 'tagged', at: 5 });
  }
}

/** Every document under `users` and `articles`, by path, with its data and update time. */
export async function dumpTree(db: Firestore): Promise<Record<string, unknown>> {
  const out: Record<string, unknown> = {};
  const walk = async (ref: DocumentReference): Promise<void> => {
    const snap = await ref.get();
    if (snap.exists) out[ref.path] = { data: snap.data(), updateTime: snap.updateTime?.toMillis() };
    for (const collection of await ref.listCollections()) {
      for (const doc of await collection.listDocuments()) await walk(doc);
    }
  };
  for (const name of ['users', 'articles']) {
    for (const doc of await db.collection(name).listDocuments()) await walk(doc);
  }
  return out;
}

const byTitle = new Map(ARTICLES.map((article) => [titleOf(article.id), article]));
const byPath = new Map(ARTICLES.map((article) => [gcsPathOf(article.id), article]));

function nameOf(instructions: string): string | undefined {
  return /^Does the tag "(.*)" fit `article`\?$/.exec(instructions)?.[1];
}

export interface FakeModels {
  deps: TaggingDeps;
  /** Every model call in order: `describe:<tag>`, `jev:<article id>` or `propose:<article id>`. */
  calls: string[];
  /** Every Jev request that was answered. */
  jevRequests: JevRequest[];
}

/**
 * Deterministic fakes of the text store and both models. Jev answers each tag
 * question from the article's `scores` by tag name; Gemini describes a tag as
 * "Articles about <tag>." and proposes the article's `proposal`. Every call
 * reports token counts. `busy` makes Jev answer 429 for that article's first
 * `times` calls, as the client does after its own retries.
 */
export function fakeModels(busy?: { id: string; times: number }): FakeModels {
  const calls: string[] = [];
  const jevRequests: JevRequest[] = [];
  let busyLeft = busy?.times ?? 0;

  const askJev = async (request: JevRequest): Promise<JevAnswer> => {
    const article = request.state['article'];
    const title = typeof article === 'object' && article !== null && 'title' in article ? String(article.title) : '';
    const fixture = byTitle.get(title);
    if (!fixture) throw new Error(`no fixture for ${title}`);
    calls.push(`jev:${fixture.id}`);
    if (busy && fixture.id === busy.id && busyLeft > 0) {
      busyLeft--;
      throw new JevUnavailableError(429, 'busy', 2, 1);
    }
    jevRequests.push(request);
    const answers: Record<string, number> = {};
    for (const [key, question] of Object.entries(request.questions)) {
      if (key === 'any_fit') {
        answers[key] = fixture.anyFit ?? 0.9;
        continue;
      }
      const name = nameOf(question.instructions);
      const p = name === undefined ? undefined : fixture.scores?.[name];
      if (p !== undefined) answers[key] = p;
    }
    return { answers, usage: { inputTokens: 1000 }, status: 200, retries: 0, latencyMs: 1 };
  };

  const reply = (body: Record<string, string>): GeminiReply => ({
    text: JSON.stringify(body),
    finishReason: 'STOP',
    usage: { promptTokens: 500, outputTokens: 20 },
    status: 200,
    retries: 0,
    latencyMs: 1,
  });

  const askGemini = async (request: GeminiRequest): Promise<GeminiReply> => {
    const tag = /^Tag: "(.*)"/.exec(request.userText)?.[1];
    if (tag !== undefined) {
      calls.push(`describe:${tag}`);
      return reply({ description: `Articles about ${tag}.` });
    }
    const title = /Title: (Title art\d+)/.exec(request.userText)?.[1] ?? '';
    const fixture = byTitle.get(title);
    if (!fixture?.proposal) throw new Error(`no proposal for ${title}`);
    calls.push(`propose:${fixture.id}`);
    return reply({ tag: fixture.proposal, description: `Articles about ${fixture.proposal}.` });
  };

  const loadText = async (gcsPath: string): Promise<string> => {
    const fixture = byPath.get(gcsPath);
    if (!fixture) throw new Error(`no text at ${gcsPath}`);
    return `The text of ${fixture.id}.`;
  };

  return { deps: { askJev, askGemini, loadText }, calls, jevRequests };
}

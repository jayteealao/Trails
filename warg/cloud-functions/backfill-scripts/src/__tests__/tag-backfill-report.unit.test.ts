import assert from 'node:assert/strict';
import test from 'node:test';

import type { TaggingOutcome } from '@warg/user-triggers/dist/shared/tagging/run.js';

import {
  GEMINI_USD_PER_M_INPUT,
  GEMINI_USD_PER_M_OUTPUT,
  JEV_USD_PER_M_INPUT,
  articleRow,
  costOf,
  descriptionRow,
  renderMarkdown,
  skipRow,
  summarize,
  tokensOf,
} from '../tag-backfill-report.js';

const bars = { suggestThreshold: 0.5, applyThreshold: 0.7, newTagThreshold: 0.9 };

function usage(jev = 0, prompt = 0, output = 0, chars = { jevInput: 0, geminiPrompt: 0, geminiOutput: 0 }) {
  return { jevInputTokens: jev, geminiPromptTokens: prompt, geminiOutputTokens: output, unmeasuredChars: chars };
}

function outcome(overrides: Partial<TaggingOutcome> = {}): TaggingOutcome {
  return {
    outcome: 'tagged',
    retryable: false,
    counts: { vocabSize: 3, vocabDropped: 0, pendingCount: 0, appliedCount: 1, suggestedCount: 1, tombstonedSkipped: 1 },
    scores: [
      { tag: 'rust', vocabState: 'approved', probability: 0.92, decision: 'applied' },
      { tag: 'databases', vocabState: 'approved', probability: 0.61, decision: 'suggested' },
      { tag: 'gardening', vocabState: 'approved', probability: 0.95, decision: 'tombstoned' },
    ],
    textShrinks: 0,
    writes: [],
    usage: usage(1_000_000),
    ...overrides,
  };
}

test('tokensOf: adds the characters of uncounted calls at four per token, and says so', () => {
  assert.deepEqual(tokensOf(usage(10, 20, 30)), { jevInput: 10, geminiPrompt: 20, geminiOutput: 30, estimated: false });
  assert.deepEqual(tokensOf(usage(10, 0, 0, { jevInput: 9, geminiPrompt: 8, geminiOutput: 1 })), {
    jevInput: 13,
    geminiPrompt: 2,
    geminiOutput: 1,
    estimated: true,
  });
  assert.deepEqual(tokensOf(undefined), { jevInput: 0, geminiPrompt: 0, geminiOutput: 0, estimated: false });
});

test('costOf: prices each kind of token at its rate per million', () => {
  const cost = costOf({ jevInput: 2_000_000, geminiPrompt: 1_000_000, geminiOutput: 1_000_000, estimated: false });
  assert.equal(cost, 2 * JEV_USD_PER_M_INPUT + GEMINI_USD_PER_M_INPUT + GEMINI_USD_PER_M_OUTPUT);
});

test('summarize: counts outcomes, reasons and tags by origin', () => {
  const rows = [
    articleRow({ itemId: 'a1', title: 'One', manualTags: ['rust'], outcome: outcome() }),
    articleRow({
      itemId: 'a2',
      title: 'Two',
      manualTags: [],
      outcome: outcome({
        scores: [{ tag: 'rust', vocabState: 'approved', probability: 0.1, decision: 'below_bar' }],
        proposal: { outcome: 'written', name: 'zig', probability: 0.95 },
      }),
    }),
    articleRow({ itemId: 'a3', title: 'Three', manualTags: [], outcome: outcome({ outcome: 'failed', reason: 'jev_unavailable', retryable: true, scores: [], usage: usage() }) }),
    skipRow({ itemId: 'a4', title: 'Four', manualTags: ['databases'], skip: 'deleted' }),
  ];

  const summary = summarize({ rows, descriptions: [], bars });

  assert.equal(summary.articles, 4);
  assert.equal(summary.articlesRun, 3);
  assert.deepEqual(summary.outcomes, { tagged: 2, failed: 1, skipped: 1 });
  assert.deepEqual(summary.reasons, { jev_unavailable: 1, deleted: 1 });
  assert.equal(summary.origins.manual, 2);
  assert.deepEqual(summary.origins.auto, { applied: 1, suggested: 1, unchanged: 0, tombstoned: 1, kept: 0, below_bar: 1 });
  assert.deepEqual(summary.origins.gemini, { written: 1, below_bar: 0, duplicate: 0, rejected: 0 });
  assert.deepEqual(summary.perTag['rust'], { applied: 1, suggested: 0, unchanged: 0, tombstoned: 0, kept: 0, below_bar: 1, manual: 1 });
  assert.equal(summary.perTag['databases']?.manual, 1);
});

test('summarize: counts a tag named like an object member under its own name', () => {
  const rows = [
    articleRow({ itemId: 'a1', title: 'One', manualTags: ['constructor', '__proto__'], outcome: outcome() }),
  ];

  const summary = summarize({ rows, descriptions: [], bars });

  assert.equal(summary.perTag['constructor']?.manual, 1);
  assert.equal(summary.perTag['__proto__']?.manual, 1);
  assert.ok(Object.keys(summary.perTag).includes('__proto__'));
  assert.equal(({} as Record<string, unknown>)['manual'], undefined);
});

test('summarize: buckets the scores of manual tags at the bars', () => {
  const scored = (p: number) => ({ tag: 'mine', vocabState: 'approved' as const, probability: p, decision: 'kept' as const });
  const row = articleRow({
    itemId: 'a1',
    title: '',
    manualTags: ['mine'],
    outcome: outcome({ scores: [scored(0.2), scored(0.6), scored(0.8), scored(0.95)] }),
  });
  const other = articleRow({ itemId: 'a2', title: '', manualTags: [], outcome: outcome({ scores: [scored(0.99)] }) });

  const { calibration } = summarize({ rows: [row, other], descriptions: [], bars });

  assert.equal(calibration.scored, 4);
  assert.deepEqual(calibration.buckets, { belowSuggest: 1, suggestToApply: 1, applyToNew: 1, atOrAboveNew: 1 });
  assert.deepEqual(calibration.shareAtOrAbove, { suggest: 0.75, apply: 0.5, newTag: 0.25 });
});

test('summarize: totals the cost of articles and descriptions, and projects the article cost under a limit', () => {
  const rows = [
    articleRow({ itemId: 'a1', title: '', manualTags: [], outcome: outcome({ usage: usage(1_000_000) }) }),
    articleRow({ itemId: 'a2', title: '', manualTags: [], outcome: outcome({ usage: usage(3_000_000) }) }),
    skipRow({ itemId: 'a3', title: '', manualTags: [], skip: 'already_tagged' }),
  ];
  const descriptions = [descriptionRow('rust', { outcome: 'built', retryable: false, usage: usage(0, 1_000_000, 0) })];

  const summary = summarize({ rows, descriptions, bars, articlesInLibrary: 10 });

  assert.equal(summary.costUsd.articles, 4 * JEV_USD_PER_M_INPUT);
  assert.equal(summary.costUsd.descriptions, GEMINI_USD_PER_M_INPUT);
  assert.equal(summary.costUsd.total, 4 * JEV_USD_PER_M_INPUT + GEMINI_USD_PER_M_INPUT);
  assert.equal(summary.costUsd.perRunArticle, 2 * JEV_USD_PER_M_INPUT);
  assert.deepEqual(summary.projection, { articlesInLibrary: 10, costUsd: 20 * JEV_USD_PER_M_INPUT });
  assert.deepEqual(summary.descriptions, { built: 1 });
  assert.equal(summarize({ rows, descriptions, bars }).projection, undefined);
});

test('renderMarkdown: one table row per article, with pipes in titles escaped', () => {
  const rows = [
    articleRow({ itemId: 'a1', title: 'A | B', manualTags: [], outcome: outcome() }),
    skipRow({ itemId: 'a2', title: '', manualTags: [], skip: 'unlinked' }),
  ];
  const markdown = renderMarkdown({
    mode: 'dry-run',
    user: 'label123',
    at: '2026-11-30T00:00:00.000Z',
    config: { ...bars, model: 'jev', geminiModel: 'gemini' },
    summary: summarize({ rows, descriptions: [], bars }),
    descriptions: [],
    rows,
  });

  assert.match(markdown, /^# Tag backfill \(dry-run\)/);
  assert.match(markdown, /\| A \\\| B \| tagged \| rust 0\.92 applied; databases 0\.61 suggested; gardening 0\.95 tombstoned \|/);
  assert.match(markdown, /\| a2 \| skipped: unlinked \|/);
  assert.match(markdown, /Would write/);
});

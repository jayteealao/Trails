import test from 'node:test';
import assert from 'node:assert/strict';
import { planTagWrites, type PlanInput } from '../tagging/run.js';
import type { VocabularyEntry } from '../tagging/questions.js';

const ITEM = 'item1';
const AT = 1_764_460_800_000;
const config = { applyThreshold: 0.7, suggestThreshold: 0.5 };

/** A plan input over `entries`, each asked under `tag_<n>` and answered from `scores` by name. */
function input(
  entries: VocabularyEntry[],
  scores: Record<string, number>,
  overrides: Partial<PlanInput> = {}
): PlanInput {
  const keyToTag = new Map(entries.map((entry, index) => [`tag_${index}`, entry]));
  const answers: Record<string, number> = {};
  for (const [key, entry] of keyToTag) {
    const p = scores[entry.name];
    if (p !== undefined) answers[key] = p;
  }
  return { itemId: ITEM, existing: new Map(), keyToTag, answers, vocabularyEntryExists: false, config, at: AT, ...overrides };
}

const approved = (name: string): VocabularyEntry => ({ name, state: 'approved' });
const pending = (name: string): VocabularyEntry => ({ name, state: 'pending' });

test('an approved tag at the apply bar is applied, between the bars suggested, below them not written', () => {
  const plan = planTagWrites(input([approved('rust'), approved('databases'), approved('cooking')], { rust: 0.92, databases: 0.61, cooking: 0.2 }));

  assert.deepEqual(plan.writes, [
    { kind: 'tag', docId: `${ITEM}_rust`, doc: { itemId: ITEM, tag: 'rust', state: 'applied', origin: 'auto', probability: 0.92, updatedAt: AT } },
    { kind: 'tag', docId: `${ITEM}_databases`, doc: { itemId: ITEM, tag: 'databases', state: 'suggested', origin: 'auto', probability: 0.61, updatedAt: AT } },
  ]);
  assert.deepEqual(plan.tally, { appliedCount: 1, suggestedCount: 1, tombstonedSkipped: 0 });
  assert.deepEqual(plan.scores, [
    { tag: 'rust', vocabState: 'approved', probability: 0.92, decision: 'applied' },
    { tag: 'databases', vocabState: 'approved', probability: 0.61, decision: 'suggested' },
    { tag: 'cooking', vocabState: 'approved', probability: 0.2, decision: 'below_bar' },
  ]);
  assert.equal(plan.proposal, undefined);
});

test('a tombstone is never written again, and is counted', () => {
  const existing = new Map([[`${ITEM}_rust`, { tag: 'rust', state: 'removed', origin: 'auto', probability: 0.88 }]]);
  const plan = planTagWrites(input([approved('rust')], { rust: 0.95 }, { existing }));

  assert.deepEqual(plan.writes, []);
  assert.deepEqual(plan.tally, { appliedCount: 0, suggestedCount: 0, tombstonedSkipped: 1 });
  assert.deepEqual(plan.scores, [{ tag: 'rust', vocabState: 'approved', probability: 0.95, decision: 'tombstoned' }]);
});

test('an applied tag is kept as it is', () => {
  const existing = new Map([[`${ITEM}_rust`, { tag: 'rust', state: 'applied', origin: 'manual' }]]);
  const plan = planTagWrites(input([approved('rust')], { rust: 0.3 }, { existing }));

  assert.deepEqual(plan.writes, []);
  assert.deepEqual(plan.scores, [{ tag: 'rust', vocabState: 'approved', probability: 0.3, decision: 'kept' }]);
});

test('an unchanged suggestion is counted but not written again', () => {
  const existing = new Map([[`${ITEM}_databases`, { tag: 'databases', state: 'suggested', origin: 'auto', probability: 0.61 }]]);
  const plan = planTagWrites(input([approved('databases')], { databases: 0.61 }, { existing }));

  assert.deepEqual(plan.writes, []);
  assert.deepEqual(plan.tally, { appliedCount: 0, suggestedCount: 1, tombstonedSkipped: 0 });
  assert.deepEqual(plan.scores, [{ tag: 'databases', vocabState: 'approved', probability: 0.61, decision: 'unchanged' }]);
});

test('a suggestion that now scores above the apply bar is applied', () => {
  const existing = new Map([[`${ITEM}_databases`, { tag: 'databases', state: 'suggested', origin: 'auto', probability: 0.61 }]]);
  const plan = planTagWrites(input([approved('databases')], { databases: 0.8 }, { existing }));

  assert.equal(plan.writes.length, 1);
  assert.deepEqual(plan.scores, [{ tag: 'databases', vocabState: 'approved', probability: 0.8, decision: 'applied' }]);
});

test('a pending tag is capped at suggested, however high it scores', () => {
  const plan = planTagWrites(input([pending('gardening')], { gardening: 0.95 }));

  assert.deepEqual(plan.writes, [
    {
      kind: 'tag',
      docId: `${ITEM}_gardening`,
      doc: { itemId: ITEM, tag: 'gardening', state: 'suggested', origin: 'auto', probability: 0.95, updatedAt: AT },
    },
  ]);
});

test('a tag with no answer is reported without a probability and not written', () => {
  const plan = planTagWrites(input([approved('rust')], {}));

  assert.deepEqual(plan.writes, []);
  assert.deepEqual(plan.scores, [{ tag: 'rust', vocabState: 'approved', decision: 'below_bar' }]);
});

const candidate = { name: 'zig', description: 'Articles about the Zig language.', probability: 0.95 };

test('a new candidate writes its suggestion and its pending vocabulary entry', () => {
  const plan = planTagWrites(input([], {}, { candidate }));

  assert.equal(plan.proposal, 'written');
  assert.deepEqual(plan.writes, [
    {
      kind: 'tag',
      docId: `${ITEM}_zig`,
      doc: { itemId: ITEM, tag: 'zig', state: 'suggested', origin: 'gemini', probability: 0.95, updatedAt: AT },
    },
    {
      kind: 'vocabulary',
      name: 'zig',
      doc: { name: 'zig', state: 'pending', origin: 'gemini', description: candidate.description, createdAt: AT, updatedAt: AT },
    },
  ]);
  assert.deepEqual(plan.tally, { appliedCount: 0, suggestedCount: 1, tombstonedSkipped: 0 });
});

test('a candidate is a duplicate when the vocabulary has the entry or the article has the tag, tombstone included', () => {
  const entry = planTagWrites(input([], {}, { candidate, vocabularyEntryExists: true }));
  assert.equal(entry.proposal, 'duplicate');
  assert.deepEqual(entry.writes, []);

  const existing = new Map([[`${ITEM}_zig`, { tag: 'Zig', state: 'removed', origin: 'gemini', probability: 0.93 }]]);
  const tombstone = planTagWrites(input([], {}, { candidate, existing }));
  assert.equal(tombstone.proposal, 'duplicate');
  assert.deepEqual(tombstone.writes, []);
});

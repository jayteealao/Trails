import { test } from 'node:test';
import assert from 'node:assert/strict';
import { manualTagApplied } from '../tagging/vocabulary-seed.js';

type Doc = Record<string, unknown>;

const tag = (fields: Doc = {}): Doc => ({ itemId: 'a1', tag: 'go', updatedAt: 1, ...fields });
const manual = tag({ state: 'applied', origin: 'manual' });

const cases: Array<[string, Doc | undefined, Doc | undefined, string | undefined]> = [
  ['a new applied manual tag', undefined, manual, 'go'],
  ['a new legacy tag with no state or origin', undefined, tag(), 'go'],
  ['a server auto tag', undefined, tag({ state: 'applied', origin: 'auto' }), undefined],
  ['a server gemini tag', undefined, tag({ state: 'applied', origin: 'gemini' }), undefined],
  ['a suggestion', undefined, tag({ state: 'suggested', origin: 'auto' }), undefined],
  ['a tombstone', undefined, tag({ state: 'removed', origin: 'manual' }), undefined],
  ['a re-add after a removal', tag({ state: 'removed', origin: 'auto' }), manual, 'go'],
  ['an unchanged manual tag sent again', manual, tag({ state: 'applied', origin: 'manual', updatedAt: 2 }), undefined],
  ['a removal of a manual tag', manual, tag({ state: 'removed', origin: 'manual' }), undefined],
  ['an approved gemini suggestion', tag({ state: 'suggested', origin: 'gemini' }), tag({ state: 'applied', origin: 'gemini' }), undefined],
  ['an unusable name', undefined, tag({ tag: '__x__', state: 'applied', origin: 'manual' }), undefined],
  ['a blank name', undefined, tag({ tag: ' ', state: 'applied', origin: 'manual' }), undefined],
  ['a missing name', undefined, { itemId: 'a1', state: 'applied', origin: 'manual' }, undefined],
  ['an unknown state', undefined, tag({ state: 'deleted', origin: 'manual' }), undefined],
  ['a delete', manual, undefined, undefined],
];

for (const [name, before, after, expected] of cases) {
  test(`manualTagApplied: ${name}`, () => {
    assert.equal(manualTagApplied(before, after), expected);
  });
}

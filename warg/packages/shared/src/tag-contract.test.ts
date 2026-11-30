import { describe, it, expect } from 'vitest';
import {
  TAG_ORIGINS,
  TAG_STATES,
  isUsableTagName,
  readTagOrigin,
  readTagState,
  seedableTagNames,
  tagDocId,
  tagDocPath,
  taggingStatusPath,
  vocabularyDocPath,
} from './tag-contract.js';

describe('tag doc ids and paths', () => {
  it('joins the article id and the tag name with an underscore', () => {
    expect(tagDocId('a1', 'zig')).toBe('a1_zig');
  });

  it('builds the tag doc path under the user article', () => {
    expect(tagDocPath('u1', 'a1', 'zig')).toBe('users/u1/articles/a1/tags/a1_zig');
  });

  it('builds the vocabulary path keyed by the tag name', () => {
    expect(vocabularyDocPath('u1', 'zig')).toBe('users/u1/tagVocabulary/zig');
  });

  it('builds the tagging status path under the user article', () => {
    expect(taggingStatusPath('u1', 'a1')).toBe('users/u1/articles/a1/tagging/status');
  });
});

describe('reading stored tag docs', () => {
  it('reads a legacy doc with no state as applied and no origin as manual', () => {
    const legacy = { itemId: 'a1', tag: 'zig', sortId: null, type: null };
    expect(readTagState(legacy)).toBe('applied');
    expect(readTagOrigin(legacy)).toBe('manual');
    expect(readTagState({})).toBe('applied');
    expect(readTagOrigin({})).toBe('manual');
  });

  it('reads every stored member as itself', () => {
    for (const state of TAG_STATES) expect(readTagState({ state })).toBe(state);
    for (const origin of TAG_ORIGINS) expect(readTagOrigin({ origin })).toBe(origin);
  });

  it('rejects a stored value that is not a member instead of defaulting it', () => {
    expect(readTagState({ state: 'deleted' })).toBeUndefined();
    expect(readTagState({ state: 'Applied' })).toBeUndefined();
    expect(readTagState({ state: 1 })).toBeUndefined();
    expect(readTagOrigin({ origin: 'openai' })).toBeUndefined();
    expect(readTagOrigin({ origin: '' })).toBeUndefined();
  });
});

describe('usable tag names', () => {
  it('accepts an ordinary name, spaces and case kept', () => {
    expect(isUsableTagName('rust')).toBe(true);
    expect(isUsableTagName('Machine Learning')).toBe(true);
    expect(isUsableTagName('__x')).toBe(true);
    expect(isUsableTagName('é'.repeat(750))).toBe(true);
  });

  it('refuses names that cannot be a Firestore doc id', () => {
    for (const name of ['', ' ', '	', 'a/b', '.', '..', '__x__', '____']) {
      expect(isUsableTagName(name)).toBe(false);
    }
  });

  it('counts the length in UTF-8 bytes', () => {
    expect(isUsableTagName('a'.repeat(1500))).toBe(true);
    expect(isUsableTagName('a'.repeat(1501))).toBe(false);
    expect(isUsableTagName('é'.repeat(751))).toBe(false);
    expect(isUsableTagName('😀'.repeat(375))).toBe(true);
    expect(isUsableTagName('😀'.repeat(376))).toBe(false);
  });
});

describe('seedable tag names', () => {
  it('seeds every applied name once, legacy docs included, sorted with its exact case', () => {
    const result = seedableTagNames([
      { itemId: 'a1', tag: 'rust', sortId: null, type: null },
      { itemId: 'a1', tag: 'databases', state: 'applied', origin: 'manual' },
      { itemId: 'a2', tag: 'Rust', state: 'applied', origin: 'auto' },
      { itemId: 'a2', tag: 'databases', state: 'applied', origin: 'manual' },
    ]);
    expect(result).toEqual({ names: ['Rust', 'databases', 'rust'], unusable: 0, tombstoneOnly: 0, suggestedOnly: 0 });
  });

  it('leaves out names that are only removed or only suggested, and counts them', () => {
    const result = seedableTagNames([
      { tag: 'ethics', state: 'removed', origin: 'auto' },
      { tag: 'ethics', state: 'removed', origin: 'manual' },
      { tag: 'zig', state: 'suggested', origin: 'gemini' },
      { tag: 'go', state: 'suggested', origin: 'auto' },
      { tag: 'go', state: 'removed', origin: 'auto' },
    ]);
    expect(result).toEqual({ names: [], unusable: 0, tombstoneOnly: 1, suggestedOnly: 2 });
  });

  it('seeds a name applied on one article and removed on another', () => {
    const result = seedableTagNames([
      { itemId: 'a1', tag: 'cooking', state: 'applied', origin: 'manual' },
      { itemId: 'a2', tag: 'cooking', state: 'removed', origin: 'manual' },
    ]);
    expect(result.names).toEqual(['cooking']);
    expect(result.tombstoneOnly).toBe(0);
  });

  it('counts applied names that cannot be a doc id and skips docs without a name or with an unknown state', () => {
    const result = seedableTagNames([
      { tag: 'a/b' },
      { tag: ' ' },
      { tag: '..' },
      { tag: '__x__' },
      { tag: 'a'.repeat(1501) },
      { tag: 'a/b', state: 'applied' },
      { tag: 42 },
      {},
      { tag: 'odd', state: 'deleted' },
    ]);
    expect(result).toEqual({ names: [], unusable: 5, tombstoneOnly: 0, suggestedOnly: 0 });
  });
});

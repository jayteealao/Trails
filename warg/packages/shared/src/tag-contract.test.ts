import { describe, it, expect } from 'vitest';
import {
  TAG_ORIGINS,
  TAG_STATES,
  readTagOrigin,
  readTagState,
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

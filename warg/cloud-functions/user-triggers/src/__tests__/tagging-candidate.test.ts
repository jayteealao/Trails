import test from 'node:test';
import assert from 'node:assert/strict';
import { isDuplicateName, normaliseTagName } from '../tagging/candidate.js';

const MAX = 32;

test('a name is NFKC-normalised, lowercased, trimmed and its spaces collapsed', () => {
  assert.deepEqual(normaliseTagName('  Machine   Learning ', MAX), { name: 'machine learning' });
  assert.deepEqual(normaliseTagName('ＲＵＳＴ', MAX), { name: 'rust' });
  assert.deepEqual(normaliseTagName('PWNED', MAX), { name: 'pwned' });
});

test('an empty name, a comma, a slash, a control character and . or .. are refused', () => {
  assert.deepEqual(normaliseTagName('   ', MAX), { reject: 'empty' });
  assert.deepEqual(normaliseTagName('a, b', MAX), { reject: 'comma' });
  assert.deepEqual(normaliseTagName('a/b', MAX), { reject: 'invalid_char' });
  assert.deepEqual(normaliseTagName('a\u0007b', MAX), { reject: 'invalid_char' });
  assert.deepEqual(normaliseTagName('a\nb', MAX), { reject: 'invalid_char' });
  assert.deepEqual(normaliseTagName('..', MAX), { reject: 'invalid_char' });
  assert.deepEqual(normaliseTagName('.', MAX), { reject: 'invalid_char' });
  assert.deepEqual(normaliseTagName('__name__', MAX), { reject: 'invalid_char' });
});

test('32 characters are accepted and 33 refused', () => {
  assert.deepEqual(normaliseTagName('a'.repeat(32), MAX), { name: 'a'.repeat(32) });
  assert.deepEqual(normaliseTagName('a'.repeat(33), MAX), { reject: 'too_long' });
});

test('a duplicate is found across case and compatibility forms', () => {
  assert.equal(isDuplicateName('Rust', ['rust']), true);
  assert.equal(isDuplicateName('ﬁle', ['file']), true);
  assert.equal(isDuplicateName('zig', ['rust', 'file']), false);
});

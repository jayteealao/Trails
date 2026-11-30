import test from 'node:test';
import assert from 'node:assert/strict';
import { TaggingConfigError } from '../tagging/config.js';
import { redactDetail } from '../tagging/log.js';

test('redactDetail: keeps the error name and message', () => {
  assert.equal(redactDetail(new TaggingConfigError('TAG_APPLY_THRESHOLD must be a number')), 'TaggingConfigError: TAG_APPLY_THRESHOLD must be a number');
});

test('redactDetail: drops the ids of a Firestore path under users/', () => {
  const detail = redactDetail(new Error('5 NOT_FOUND: no entity to update: users/uid-123/articles/item-9/tags/item-9_rust'));
  assert.equal(detail, 'Error: 5 NOT_FOUND: no entity to update: users/<redacted>');
  assert.ok(!detail.includes('uid-123'));
});

test('redactDetail: cuts a long message to 300 characters', () => {
  assert.equal(redactDetail(new Error('x'.repeat(1000))).length, 300);
});

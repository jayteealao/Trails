import { mock, test } from 'node:test';
import assert from 'node:assert/strict';
import * as app from 'firebase-admin/app';

// Firebase Admin is started with no options, so Firestore uses the project the
// function runs in; there is no project override and no production fallback.
const calls: unknown[][] = [];
mock.module('firebase-admin/app', {
  namedExports: {
    ...app,
    getApps: () => [],
    initializeApp: (...args: unknown[]) => {
      calls.push(args);
      return {};
    },
  },
});

await import('../index.js');

test('archive gateway starts Firebase Admin once with no project option', () => {
  assert.deepEqual(calls, [[]]);
});

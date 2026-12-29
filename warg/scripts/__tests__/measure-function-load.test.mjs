// The pure helpers of the module-load timing script.
import assert from 'node:assert/strict';
import test from 'node:test';

import { quantile, staticImports } from '../measure-function-load.mjs';

test('quantile is nearest-rank on an ascending list', () => {
  const ms = [1, 2, 3, 4, 5, 6, 7, 8, 9, 10];
  assert.equal(quantile(ms, 0.5), 5);
  assert.equal(quantile(ms, 0.95), 10);
  assert.equal(quantile(ms, 0), 1);
  assert.equal(quantile([42], 0.95), 42);
  assert.throws(() => quantile([], 0.5), /empty/);
});

test('staticImports lists the top-level imports of a bundle and ignores dynamic ones', () => {
  const bundle = [
    'globalThis.GIT_SHA = "x"; console.log("loaded");',
    'import { onRequest } from "firebase-functions/v2/https";',
    'import * as admin from "firebase-admin/app";',
    'import crypto from "crypto";',
    'import "side-effect-only";',
    'import { a } from "firebase-admin/app";',
    'async function lazy() {',
    '  const { getAuth } = await import("firebase-admin/auth");',
    '  const { Storage } = await import("@google-cloud/storage");',
    '}',
  ].join('\n');
  assert.deepEqual(staticImports(bundle), [
    'crypto',
    'firebase-admin/app',
    'firebase-functions/v2/https',
    'side-effect-only',
  ]);
});

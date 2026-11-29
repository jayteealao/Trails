import assert from 'node:assert/strict';
import test from 'node:test';

import { getApps } from 'firebase-admin/app';

import { assertTargetEnv, getDb, requireProjectId } from '../firebase.js';

// Each test sets the environment after the module above was imported, so a
// value read at module load would make it fail.
const NAMES = ['BACKFILL_PROJECT_ID', 'FIRESTORE_EMULATOR_HOST'];

function withEnv(values: Record<string, string>, fn: () => Promise<void> | void) {
  return async () => {
    const saved = new Map(NAMES.map((n) => [n, process.env[n]]));
    try {
      for (const n of NAMES) Reflect.deleteProperty(process.env, n);
      Object.assign(process.env, values);
      await fn();
    } finally {
      for (const [k, v] of saved) {
        if (v === undefined) Reflect.deleteProperty(process.env, k);
        else process.env[k] = v;
      }
    }
  };
}

for (const [label, values] of [
  ['unset', {}],
  ['empty', { BACKFILL_PROJECT_ID: '' }],
] as const) {
  test(`with BACKFILL_PROJECT_ID ${label}, the scripts refuse to start and name it`, withEnv(values, async () => {
    assert.throws(() => requireProjectId(), /BACKFILL_PROJECT_ID/);
    assert.throws(() => getDb(), /BACKFILL_PROJECT_ID/);
    await assert.rejects(() => assertTargetEnv(true), /BACKFILL_PROJECT_ID/);
    assert.equal(getApps().length, 0);
  }));
}

test(
  'with BACKFILL_PROJECT_ID and the emulator staged, the target check passes and the project is read',
  withEnv({ BACKFILL_PROJECT_ID: 'demo-trails', FIRESTORE_EMULATOR_HOST: '127.0.0.1:8080' }, async () => {
    await assertTargetEnv(true);
    assert.equal(requireProjectId(), 'demo-trails');
  }),
);

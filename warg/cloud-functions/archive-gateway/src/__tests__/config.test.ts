import test from 'node:test';
import assert from 'node:assert/strict';
import { declaredParams } from 'firebase-functions/params';
import { gatewayUrl, gcsBucket, gcsProjectId } from '../config.js';

// Each test sets the environment after the module above was imported, so a
// value read at module load would make it fail.
const NAMES = ['GATEWAY_URL', 'GCS_BUCKET', 'GCS_PROJECT_ID'];

function withEnv(values: Record<string, string | undefined>, fn: () => Promise<void> | void) {
  return async () => {
    const saved = new Map(NAMES.map((n) => [n, process.env[n]]));
    try {
      for (const n of NAMES) Reflect.deleteProperty(process.env, n);
      for (const [k, v] of Object.entries(values)) if (v !== undefined) process.env[k] = v;
      await fn();
    } finally {
      for (const [k, v] of saved) {
        if (v === undefined) Reflect.deleteProperty(process.env, k);
        else process.env[k] = v;
      }
    }
  };
}

const GETTERS: [string, () => string][] = [
  ['GATEWAY_URL', gatewayUrl],
  ['GCS_BUCKET', gcsBucket],
  ['GCS_PROJECT_ID', gcsProjectId],
];

for (const [name, get] of GETTERS) {
  test(`${name} unset is refused with an error that names it`, withEnv({}, () => {
    assert.throws(get, new RegExp(`${name} is not configured`));
  }));

  test(`${name} empty is refused with an error that names it`, withEnv({ [name]: '' }, () => {
    assert.throws(get, new RegExp(`${name} is not configured`));
  }));

  test(`${name} set after import is returned`, withEnv({ [name]: 'staged-value' }, () => {
    assert.equal(get(), 'staged-value');
  }));

  test(`${name} is declared as a deploy param with no default`, () => {
    const param = declaredParams.find((p) => p.name === name);
    assert.ok(param, `${name} is declared`);
    assert.equal('default' in param.options, false);
  });
}

import test from 'node:test';
import assert from 'node:assert/strict';
import { declaredParams } from 'firebase-functions/params';
import { gatewayBeginConfig, getGatewayUrl } from '../secrets.js';
import { onUserArticleSave } from '../index.js';

// Each test sets the environment after the modules above were imported, so a
// value read at module load would make it fail.
const NAMES = ['PUBLIC_API_KEY', 'CF_ACCESS_CLIENT_ID', 'CF_ACCESS_CLIENT_SECRET', 'GATEWAY_URL'];

function withEnv(values: Record<string, string>, fn: () => void) {
  return () => {
    const saved = new Map(NAMES.map((n) => [n, process.env[n]]));
    try {
      for (const n of NAMES) Reflect.deleteProperty(process.env, n);
      Object.assign(process.env, values);
      fn();
    } finally {
      for (const [k, v] of saved) {
        if (v === undefined) Reflect.deleteProperty(process.env, k);
        else process.env[k] = v;
      }
    }
  };
}

test(
  'gatewayBeginConfig returns the key that was set after import',
  withEnv({ PUBLIC_API_KEY: 'pk1', CF_ACCESS_CLIENT_ID: 'cf-id', CF_ACCESS_CLIENT_SECRET: 'cf-secret' }, () => {
    assert.deepEqual(gatewayBeginConfig('https://gateway.test'), {
      gatewayUrl: 'https://gateway.test',
      publicApiKey: 'pk1',
      cfAccessClientId: 'cf-id',
      cfAccessClientSecret: 'cf-secret',
    });
  })
);

test(
  'gatewayBeginConfig throws an error that names PUBLIC_API_KEY when the key is empty',
  withEnv({ PUBLIC_API_KEY: '' }, () => {
    assert.throws(() => gatewayBeginConfig('https://gateway.test'), /PUBLIC_API_KEY is not configured/);
  })
);

test('onUserArticleSave declares its keys as secrets', () => {
  const keys = (onUserArticleSave.__endpoint.secretEnvironmentVariables ?? []).map((s) => s.key);
  assert.ok(keys.includes('PUBLIC_API_KEY'));
  assert.ok(keys.includes('CF_ACCESS_CLIENT_ID'));
  assert.ok(keys.includes('CF_ACCESS_CLIENT_SECRET'));
});

test('getGatewayUrl throws an error that names GATEWAY_URL when it is unset', withEnv({}, () => {
  assert.throws(() => getGatewayUrl(), /GATEWAY_URL is not configured/);
}));

test('getGatewayUrl throws an error that names GATEWAY_URL when it is empty', withEnv({ GATEWAY_URL: '' }, () => {
  assert.throws(() => getGatewayUrl(), /GATEWAY_URL is not configured/);
}));

test('getGatewayUrl returns the value set after import', withEnv({ GATEWAY_URL: 'https://gateway.test' }, () => {
  assert.equal(getGatewayUrl(), 'https://gateway.test');
}));

test('GATEWAY_URL is declared as a deploy param with no default', () => {
  const param = declaredParams.find((p) => p.name === 'GATEWAY_URL');
  assert.ok(param, 'GATEWAY_URL is declared');
  assert.equal('default' in param.options, false);
});

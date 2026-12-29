import test from 'node:test';
import assert from 'node:assert/strict';
import { archiveLinks } from '../index.js';
import { ARCHIVE_LINKS_OPTIONS } from '../options.js';

// No warm instance and no CPU boost: either would add a monthly cost.

test('archiveLinks is a 2nd gen function with no minInstances and no CPU setting', () => {
  const endpoint = archiveLinks.__endpoint;
  assert.equal(endpoint.platform, 'gcfv2');
  assert.equal(endpoint.minInstances, undefined);
  assert.equal(endpoint.cpu, undefined);
});

test('the function options set no minInstances and no cpu', () => {
  assert.equal('minInstances' in ARCHIVE_LINKS_OPTIONS, false);
  assert.equal('cpu' in ARCHIVE_LINKS_OPTIONS, false);
  assert.deepEqual(ARCHIVE_LINKS_OPTIONS, { memory: '256MiB', maxInstances: 20, timeoutSeconds: 60 });
});

test('the archive bucket params are declared with no default', async () => {
  const { declaredParams } = await import('firebase-functions/params');
  for (const name of ['GCS_BUCKET', 'GCS_PROJECT_ID']) {
    const param = declaredParams.find((p) => p.name === name);
    assert.ok(param, `${name} is declared`);
    assert.equal('default' in param.options, false);
  }
});

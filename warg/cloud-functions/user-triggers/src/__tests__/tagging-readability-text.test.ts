import test from 'node:test';
import assert from 'node:assert/strict';
import { TextUnavailableError, loadReadabilityText, parseGcsPath, type TextStorage } from '../tagging/readability-text.js';

test('parseGcsPath splits a gs:// path into its bucket and object path', () => {
  assert.deepEqual(parseGcsPath('gs://bucket/archives/a/readability/output.md.gz'), {
    bucket: 'bucket',
    path: 'archives/a/readability/output.md.gz',
  });
});

test('parseGcsPath answers undefined for anything else', () => {
  for (const value of ['', 'gs://', 'gs://bucket', 'gs://bucket/', 'https://bucket/a', 'bucket/a']) {
    assert.equal(parseGcsPath(value), undefined, value);
  }
});

function fakeStorage(download: () => Promise<[Buffer]>): { storage: TextStorage; asked: string[] } {
  const asked: string[] = [];
  return {
    asked,
    storage: {
      bucket: (name) => ({
        file: (path) => {
          asked.push(`${name}/${path}`);
          return { download };
        },
      }),
    },
  };
}

test('the object is read from its bucket and path and returned as UTF-8 text', async () => {
  const { storage, asked } = fakeStorage(async () => [Buffer.from('# Title\n\nCafé text', 'utf8')]);
  assert.equal(await loadReadabilityText('gs://bucket/archives/a/readability/output.md.gz', storage), '# Title\n\nCafé text');
  assert.deepEqual(asked, ['bucket/archives/a/readability/output.md.gz']);
});

test('a storage error throws TextUnavailableError', async () => {
  const { storage } = fakeStorage(async () => {
    throw new Error('403 forbidden');
  });
  await assert.rejects(loadReadabilityText('gs://bucket/a', storage), (error: unknown) => {
    assert.ok(error instanceof TextUnavailableError);
    assert.match(error.message, /403 forbidden/);
    return true;
  });
});

test('a path that is not gs:// throws TextUnavailableError without a storage call', async () => {
  const { storage, asked } = fakeStorage(async () => [Buffer.from('')]);
  await assert.rejects(loadReadabilityText('https://x/y', storage), TextUnavailableError);
  assert.deepEqual(asked, []);
});

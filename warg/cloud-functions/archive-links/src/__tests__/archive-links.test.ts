import test from 'node:test';
import assert from 'node:assert/strict';
import type { Request, Response } from 'express';
import type { Firestore } from 'firebase-admin/firestore';
import {
  ALL_ARCHIVE_KEYS,
  MAX_BATCH_KEYS,
  SignedLinkCache,
  resolveAndSignArchive,
  validateBatchQuery,
  verifyFirebaseToken,
  type ArchiveSigner,
  type IdTokenVerifier,
} from '@warg/signed-links';
import { handleArchiveLinks, type ArchiveLinksOptions } from '../handler.js';
import { makeFakeDb } from './fake-firestore.js';

// The bucket the gs:// fixtures below name; production reads its own from the deploy configuration.
process.env['GCS_BUCKET'] = 'htbase-archives-standard';

const OWNER = 'owner-uid-1';
const ITEM = 'item1234';
const NOW_MS = 1_700_000_000_000;
const FIFTEEN_MINUTES_MS = 15 * 60 * 1000;
const BUCKET = 'gs://htbase-archives-standard';

function success(path: string) {
  return { status: 'success', gcs_path: `${BUCKET}/${path}` };
}

/** The owner's article, linked to a shared article that holds `archives`. */
function ownedDb(archives: Record<string, unknown>) {
  return makeFakeDb({
    userArticles: { [ITEM]: {} },
    articles: { [ITEM]: { archives } },
    markers: { [ITEM]: {} },
  });
}

/** A signer that records each object path and returns a recognisable secret URL. */
function recordingSigner(fail: (objectPath: string) => boolean = () => false) {
  const calls: string[] = [];
  const sign: ArchiveSigner = async (objectPath, expiresAt) => {
    calls.push(objectPath);
    if (fail(objectPath)) throw new Error(`signBlob denied for ${objectPath}`);
    return `https://signed.example/${objectPath}?X-Goog-Signature=secret-${expiresAt.getTime()}`;
  };
  return { sign, calls };
}

function makeReq(query: Record<string, unknown>, headers: Record<string, string> = {}, path = '/links'): Request {
  return { method: 'GET', path, query, headers } as unknown as Request;
}

function makeRes() {
  const captured: { status?: number; body?: unknown } = {};
  const res = {
    headersSent: false,
    status(code: number) {
      captured.status = code;
      return this;
    },
    json(body: unknown) {
      captured.body = body;
      return this;
    },
  } as unknown as Response;
  return { res, captured };
}

interface Body {
  item_id: string;
  canonical_item_id: string | null;
  results: Record<string, Record<string, unknown>>;
}

/** Every console line written while fn runs, as text. */
async function captureConsole(fn: () => Promise<void>): Promise<string[]> {
  const lines: string[] = [];
  const saved = { log: console.log, warn: console.warn, error: console.error };
  const record = (...args: unknown[]) => {
    lines.push(args.map((a) => (typeof a === 'string' ? a : JSON.stringify(a))).join(' '));
  };
  console.log = record;
  console.warn = record;
  console.error = record;
  try {
    await fn();
  } finally {
    Object.assign(console, saved);
  }
  return lines;
}

/** Calls the route as the function does: token check first, then the handler. */
async function call(params: {
  db: Firestore;
  query: Record<string, unknown>;
  headers?: Record<string, string>;
  path?: string;
  verify?: IdTokenVerifier;
  opts?: ArchiveLinksOptions;
}) {
  const { res, captured } = makeRes();
  let handlerRan = false;
  const verify: IdTokenVerifier = params.verify ?? (async () => ({ uid: OWNER }));
  const logs = await captureConsole(() =>
    verifyFirebaseToken(
      makeReq(params.query, params.headers ?? { authorization: 'Bearer good-token' }, params.path),
      res,
      async (uid) => {
        handlerRan = true;
        await handleArchiveLinks(
          makeReq(params.query, {}, params.path),
          res,
          uid,
          params.db,
          { cache: null, now: () => NOW_MS, ...params.opts }
        );
      },
      verify
    )
  );
  return { status: captured.status ?? 200, body: captured.body as Body, logs, handlerRan };
}

function servedLine(logs: string[]): Record<string, unknown> {
  const line = logs.find((l) => l.includes('"archive links served"'));
  assert.ok(line, 'the served line is logged');
  return JSON.parse(line) as Record<string, unknown>;
}

// ── The owner gets a link for each archive ───────────────────────────────

test('the owner gets a link and expires_at for each of 3 archives, with the ownership read once', async () => {
  const { db, log } = ownedDb({
    readability: success('a/read.json'),
    readability_md: success('a/read.md'),
    singlefile: success('a/single.html'),
  });
  const { sign, calls } = recordingSigner();
  const { status, body, logs } = await call({
    db,
    query: { itemId: ITEM, archiveKeys: 'readability,markdown,singlefile' },
    opts: { sign, cold: true, initMs: 12 },
  });

  assert.equal(status, 200);
  assert.equal(body.item_id, ITEM);
  assert.equal(body.canonical_item_id, ITEM);
  assert.deepEqual(Object.keys(body.results), ['readability', 'markdown', 'singlefile']);
  const expiresAt = new Date(NOW_MS + FIFTEEN_MINUTES_MS).toISOString();
  assert.deepEqual(body.results['readability'], {
    url: `https://signed.example/a/read.json?X-Goog-Signature=secret-${NOW_MS + FIFTEEN_MINUTES_MS}`,
    expires_at: expiresAt,
    archive_key: 'readability',
    archive_source_key: 'readability',
  });
  assert.equal(body.results['markdown']?.['archive_source_key'], 'readability_md');
  assert.equal(body.results['singlefile']?.['expires_at'], expiresAt);
  assert.deepEqual(calls.sort(), ['a/read.json', 'a/read.md', 'a/single.html']);

  // One ownership read, one shared-article read and one marker read for the
  // whole batch, not one set per archive.
  assert.deepEqual(log.reads.sort(), [
    `articles/${ITEM}`,
    `users/${OWNER}/articleMarkers/${ITEM}`,
    `users/${OWNER}/articles/${ITEM}`,
  ]);

  assert.deepEqual(servedLine(logs), {
    severity: 'INFO',
    message: 'archive links served',
    event: 'archive_links',
    status: 200,
    outcome: 'served',
    item_id: ITEM,
    keys_requested: 3,
    keys_signed: 3,
    keys_failed: 0,
    cache_hits: 0,
    statuses: { '200': 3 },
    archives: [
      { key: 'readability', status: 200, object: 'a/read.json', cache_hit: false },
      { key: 'markdown', status: 200, object: 'a/read.md', cache_hit: false },
      { key: 'singlefile', status: 200, object: 'a/single.html', cache_hit: false },
    ],
    article_refused: false,
    cold: true,
    init_ms: 12,
    duration_ms: servedLine(logs)['duration_ms'],
  });
  assert.equal(typeof servedLine(logs)['duration_ms'], 'number');
  assert.ok(logs.every((l) => !l.startsWith('[archive-links] signed')), 'no per-key line: the event holds the keys');
});

test('a link reused from the instance cache is counted as a cache hit', async () => {
  const { db } = ownedDb({ readability: success('a/read.json'), pdf: success('a/page.pdf') });
  const { sign, calls } = recordingSigner();
  const cache = new SignedLinkCache();
  cache.set('a/read.json', 'https://signed.example/cached', NOW_MS + FIFTEEN_MINUTES_MS, NOW_MS);
  const { body, logs } = await call({
    db,
    query: { itemId: ITEM, archiveKeys: 'readability,pdf' },
    opts: { sign, cache },
  });

  assert.equal(body.results['readability']?.['url'], 'https://signed.example/cached');
  assert.deepEqual(calls, ['a/page.pdf']);
  assert.equal(servedLine(logs)['cache_hits'], 1);
  assert.deepEqual(servedLine(logs)['archives'], [
    { key: 'readability', status: 200, object: 'a/read.json', cache_hit: true },
    { key: 'pdf', status: 200, object: 'a/page.pdf', cache_hit: false },
  ]);
});

// ── Auth fails closed ─────────────────────────────────────────────────────

for (const [name, headers] of [
  ['no Authorization header', {}],
  ['a malformed Authorization header', { authorization: 'Token abc' }],
  ['an empty bearer token', { authorization: 'Bearer   ' }],
] as const) {
  test(`${name} is refused with 401 before any read`, async () => {
    const { db, log } = ownedDb({ readability: success('a/read.json') });
    const { sign, calls } = recordingSigner();
    const result = await call({ db, query: { itemId: ITEM, archiveKeys: 'readability' }, headers, opts: { sign } });
    assert.equal(result.status, 401);
    assert.equal(result.handlerRan, false);
    assert.deepEqual(log.reads, []);
    assert.deepEqual(calls, []);
  });
}

test('an invalid or expired token is refused with 401 and the token is not logged', async () => {
  const { db, log } = ownedDb({ readability: success('a/read.json') });
  const result = await call({
    db,
    query: { itemId: ITEM, archiveKeys: 'readability' },
    headers: { authorization: 'Bearer expired-token-value' },
    verify: async () => {
      throw new Error('Firebase ID token has expired');
    },
  });
  assert.equal(result.status, 401);
  assert.deepEqual(result.body, { error: 'Invalid or expired token' });
  assert.equal(result.handlerRan, false);
  assert.deepEqual(log.reads, []);
  assert.ok(result.logs.every((l) => !l.includes('expired-token-value')));
});

test('another user gets every archive as not found, with no link and no signing call', async () => {
  // The article, its shared doc and a marker exist, but not under the caller's uid.
  const { db, log } = makeFakeDb({
    articles: { [ITEM]: { archives: { readability: success('a/read.json'), pdf: success('a/page.pdf') } } },
    markers: {},
  });
  const { sign, calls } = recordingSigner();
  const { status, body, logs } = await call({
    db,
    query: { itemId: ITEM, archiveKeys: 'readability,pdf' },
    verify: async () => ({ uid: 'intruder-uid' }),
    opts: { sign },
  });

  assert.equal(status, 200);
  assert.equal(body.canonical_item_id, null);
  assert.deepEqual(body.results, {
    readability: { status: 404, error: 'Article not found' },
    pdf: { status: 404, error: 'Article not found' },
  });
  assert.deepEqual(calls, []);
  assert.deepEqual(log.reads, [`users/intruder-uid/articles/${ITEM}`]);
  assert.ok(logs.every((l) => !l.includes('intruder-uid')));
  assert.equal(servedLine(logs)['keys_failed'], 2);
  assert.equal(servedLine(logs)['article_refused'], true);
  assert.deepEqual(servedLine(logs)['statuses'], { '404': 2 });
  assert.equal(servedLine(logs)['severity'], 'INFO');
});

test('an owned article without the link marker is not found for every archive', async () => {
  const { db } = makeFakeDb({
    userArticles: { [ITEM]: {} },
    articles: { [ITEM]: { archives: { readability: success('a/read.json') } } },
  });
  const { sign, calls } = recordingSigner();
  const { body } = await call({ db, query: { itemId: ITEM, archiveKeys: 'readability' }, opts: { sign } });
  assert.deepEqual(body.results, { readability: { status: 404, error: 'Article not found' } });
  assert.deepEqual(calls, []);
});

// ── One failing archive never hides the others ────────────────────────────

test('a missing archive, a failed sign and a bucket mismatch fail alone; the others get links', async () => {
  const { db } = ownedDb({
    readability: success('a/read.json'),
    pdf: success('a/page.pdf'),
    monolith: { status: 'success', gcs_path: 'gs://some-other-bucket/a/mono.html' },
    screenshot: { status: 'failed' },
    singlefile: success('a/single.html'),
  });
  const { sign } = recordingSigner((path) => path === 'a/page.pdf');
  const { status, body, logs } = await call({
    db,
    query: { itemId: ITEM, archiveKeys: 'readability,rendered,pdf,monolith,screenshot,singlefile' },
    opts: { sign },
  });

  assert.equal(status, 200);
  assert.equal(typeof body.results['readability']?.['url'], 'string');
  assert.equal(typeof body.results['singlefile']?.['url'], 'string');
  assert.deepEqual(body.results['rendered'], {
    status: 404,
    error: "Archive 'rendered' not available (status: absent)",
  });
  assert.deepEqual(body.results['screenshot'], {
    status: 404,
    error: "Archive 'screenshot' not available (status: failed)",
  });
  assert.deepEqual(body.results['pdf'], { status: 502, error: 'Failed to generate signed URL' });
  assert.deepEqual(body.results['monolith'], { status: 500, error: 'Internal error' });

  const served = servedLine(logs);
  assert.equal(served['keys_requested'], 6);
  assert.equal(served['keys_signed'], 2);
  assert.equal(served['keys_failed'], 4);
  assert.deepEqual(served['statuses'], { '200': 2, '404': 2, '502': 1, '500': 1 });
  assert.deepEqual(served['archives'], [
    { key: 'readability', status: 200, object: 'a/read.json', cache_hit: false },
    { key: 'rendered', status: 404, cache_hit: false },
    { key: 'pdf', status: 502, cache_hit: false },
    { key: 'monolith', status: 500, cache_hit: false },
    { key: 'screenshot', status: 404, cache_hit: false },
    { key: 'singlefile', status: 200, object: 'a/single.html', cache_hit: false },
  ]);
  assert.equal(served['severity'], 'WARNING');
});

test('an IAM outage that fails every key is logged as ERROR with all keys 502', async () => {
  const { db } = ownedDb({ readability: success('a/read.json'), pdf: success('a/page.pdf') });
  const { sign } = recordingSigner(() => true);
  const { body, logs } = await call({ db, query: { itemId: ITEM, archiveKeys: 'readability,pdf' }, opts: { sign } });
  assert.equal(body.results['pdf']?.['status'], 502);
  const served = servedLine(logs);
  assert.equal(served['severity'], 'ERROR');
  assert.deepEqual(served['statuses'], { '502': 2 });
  assert.equal(served['keys_signed'], 0);
});

test('a bad request and an unknown route each log one event with status and outcome, and no item id', async () => {
  const { db } = ownedDb({ pdf: success('a/page.pdf') });
  const bad = await call({ db, query: { itemId: ITEM, archiveKeys: 'secrets' } });
  assert.deepEqual(
    { ...servedLine(bad.logs), duration_ms: 0 },
    {
      severity: 'INFO',
      message: 'archive links served',
      event: 'archive_links',
      status: 400,
      outcome: 'bad_request',
      cold: false,
      init_ms: 0,
      duration_ms: 0,
    }
  );
  const other = await call({ db, query: { itemId: ITEM, archiveKeys: 'pdf' }, path: '/signed-url' });
  assert.equal(servedLine(other.logs)['status'], 404);
  assert.equal(servedLine(other.logs)['outcome'], 'not_found');
});

test('a signer that never answers gets 504 for its key alone, and the other keys still get links', async () => {
  const { db } = ownedDb({
    readability: success('a/read.json'),
    pdf: success('a/page.pdf'),
    singlefile: success('a/single.html'),
  });
  const sign: ArchiveSigner = (objectPath, expiresAt) =>
    objectPath === 'a/page.pdf'
      ? new Promise<string>(() => {})
      : Promise.resolve(`https://signed.example/${objectPath}?X-Goog-Signature=secret-${expiresAt.getTime()}`);
  const { status, body } = await call({
    db,
    query: { itemId: ITEM, archiveKeys: 'readability,pdf,singlefile' },
    opts: { sign, signTimeoutMs: 20 },
  });

  assert.equal(status, 200);
  assert.deepEqual(body.results['pdf'], { status: 504, error: 'Signing timed out' });
  assert.equal(typeof body.results['readability']?.['url'], 'string');
  assert.equal(typeof body.results['singlefile']?.['url'], 'string');
});

// ── Malformed requests are refused as a whole ─────────────────────────────

for (const [name, query, error] of [
  ['9 raw keys, more than one article can have', { itemId: ITEM, archiveKeys: Array(9).fill('pdf').join(',') }, 'Too many archiveKeys (at most 8)'],
  ['an unknown key', { itemId: ITEM, archiveKeys: 'readability,secrets' }, 'Invalid archiveKeys'],
  ['an empty entry', { itemId: ITEM, archiveKeys: 'readability,' }, 'Invalid archiveKeys'],
  ['a missing archiveKeys', { itemId: ITEM }, 'Missing required query params: itemId, archiveKeys'],
  ['a missing itemId', { archiveKeys: 'readability' }, 'Missing required query params: itemId, archiveKeys'],
  ['a repeated archiveKeys param', { itemId: ITEM, archiveKeys: ['pdf', 'markdown'] }, 'Missing required query params: itemId, archiveKeys'],
  ['an itemId with a path in it', { itemId: '../../x', archiveKeys: 'pdf' }, 'Invalid itemId format'],
] as const) {
  test(`${name} is refused with 400 before any read`, async () => {
    const { db, log } = ownedDb({ pdf: success('a/page.pdf') });
    const { sign, calls } = recordingSigner();
    const result = await call({ db, query, opts: { sign } });
    assert.equal(result.status, 400);
    assert.deepEqual(result.body, { error });
    assert.deepEqual(log.reads, []);
    assert.deepEqual(calls, []);
  });
}

test('duplicate keys are answered once each, in first-seen order', async () => {
  const { db } = ownedDb({ readability: success('a/read.json'), pdf: success('a/page.pdf') });
  const { sign, calls } = recordingSigner();
  const { body } = await call({
    db,
    query: { itemId: ITEM, archiveKeys: 'pdf,readability,pdf,pdf' },
    opts: { sign },
  });
  assert.deepEqual(Object.keys(body.results), ['pdf', 'readability']);
  assert.deepEqual(calls.sort(), ['a/page.pdf', 'a/read.json']);
});

test('any other path or method is not found', async () => {
  const { db } = ownedDb({ pdf: success('a/page.pdf') });
  const other = await call({ db, query: { itemId: ITEM, archiveKeys: 'pdf' }, path: '/signed-url' });
  assert.equal(other.status, 404);

  const { res, captured } = makeRes();
  const post = { method: 'POST', path: '/links', query: { itemId: ITEM, archiveKeys: 'pdf' }, headers: {} };
  await handleArchiveLinks(post as unknown as Request, res, OWNER, db);
  assert.equal(captured.status, 404);
});

test('no log line carries a signed URL, the signature or the uid', async () => {
  const { db } = ownedDb({
    readability: success('a/read.json'),
    pdf: success('a/page.pdf'),
    monolith: { status: 'success', gcs_path: 'gs://some-other-bucket/a/mono.html' },
  });
  const { sign } = recordingSigner((path) => path === 'a/page.pdf');
  const { logs } = await call({
    db,
    query: { itemId: ITEM, archiveKeys: 'readability,pdf,monolith' },
    opts: { sign },
  });
  assert.ok(logs.length > 0);
  for (const line of logs) {
    assert.ok(!line.includes('https://signed.example'), line);
    assert.ok(!line.includes('X-Goog-Signature'), line);
    assert.ok(!line.includes(OWNER), line);
  }
});

// ── Properties of the request rules (seeded, deterministic generation) ─────

/** A small deterministic generator, so every run checks the same cases. */
function generator(seed: number) {
  let state = seed;
  return (max: number) => {
    state = (state * 1103515245 + 12345) % 2147483648;
    return state % max;
  };
}

const POOL = [...ALL_ARCHIVE_KEYS, '', 'secrets', 'PDF', ' pdf'];

function randomKeys(next: (max: number) => number, count: number, pool: readonly string[]) {
  return Array.from({ length: count }, () => pool[next(pool.length)] ?? '');
}

test('property: more than MAX_BATCH_KEYS raw entries is always a 400', () => {
  const next = generator(7);
  for (let i = 0; i < 300; i += 1) {
    const keys = randomKeys(next, MAX_BATCH_KEYS + 1 + next(8), POOL);
    const result = validateBatchQuery(ITEM, keys.join(','));
    assert.equal(result.ok, false, keys.join(','));
    if (!result.ok) assert.equal(result.status, 400);
  }
});

test('property: an accepted list is unique, known keys only, in first-seen order, and stable when fed back', () => {
  const next = generator(11);
  let accepted = 0;
  for (let i = 0; i < 500; i += 1) {
    const keys = randomKeys(next, 1 + next(MAX_BATCH_KEYS), next(3) === 0 ? POOL : ALL_ARCHIVE_KEYS);
    const result = validateBatchQuery(ITEM, keys.join(','));
    if (!result.ok) continue;
    accepted += 1;
    assert.deepEqual(result.archiveKeys, [...new Set(keys)]);
    assert.ok(result.archiveKeys.every((k) => (ALL_ARCHIVE_KEYS as readonly string[]).includes(k)));
    const again = validateBatchQuery(ITEM, result.archiveKeys.join(','));
    assert.deepEqual(again, result);
  }
  assert.ok(accepted > 100, `enough accepted cases (${accepted})`);
});

test('property: the answer has exactly the de-duplicated requested keys, and a refused article never gets a url', async () => {
  const next = generator(23);
  for (let i = 0; i < 40; i += 1) {
    const keys = randomKeys(next, 1 + next(MAX_BATCH_KEYS), ALL_ARCHIVE_KEYS);
    const owned = next(2) === 0;
    const archives = Object.fromEntries(
      ALL_ARCHIVE_KEYS.filter(() => next(2) === 0).map((k) => [k, success(`p/${k}`)])
    );
    const { db } = owned
      ? ownedDb(archives)
      : makeFakeDb({ articles: { [ITEM]: { archives } }, markers: { [ITEM]: {} } });
    const { sign, calls } = recordingSigner();
    const { body } = await call({ db, query: { itemId: ITEM, archiveKeys: keys.join(',') }, opts: { sign } });
    assert.deepEqual(Object.keys(body.results), [...new Set(keys)]);
    if (!owned) {
      assert.ok(Object.values(body.results).every((entry) => !('url' in entry)));
      assert.deepEqual(calls, []);
    }
  }
});

test('property: each batch entry equals what the single-archive core answers for the same key', async () => {
  const next = generator(31);
  for (let i = 0; i < 30; i += 1) {
    const keys = [...new Set(randomKeys(next, 1 + next(MAX_BATCH_KEYS), ALL_ARCHIVE_KEYS))];
    const archives: Record<string, unknown> = {};
    for (const k of ALL_ARCHIVE_KEYS) {
      const pick = next(4);
      if (pick === 0) archives[k] = success(`p/${k}`);
      if (pick === 1) archives[k] = { status: 'pending' };
    }
    const failing = (path: string) => path.endsWith('pdf');
    const { sign } = recordingSigner(failing);
    const { body } = await call({ db: ownedDb(archives).db, query: { itemId: ITEM, archiveKeys: keys.join(',') }, opts: { sign } });
    for (const key of keys) {
      const single = await resolveAndSignArchive({
        db: ownedDb(archives).db,
        ownerUid: OWNER,
        itemId: ITEM,
        archiveKey: key,
        sign: recordingSigner(failing).sign,
        cache: null,
        now: () => NOW_MS,
      });
      const expected = single.ok
        ? {
            url: single.body.url,
            expires_at: single.body.expires_at,
            archive_key: single.body.archive_key,
            archive_source_key: single.body.archive_source_key,
          }
        : { status: single.status, error: single.error };
      assert.deepEqual(body.results[key], expected, key);
    }
  }
});

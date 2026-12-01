import assert from 'node:assert/strict';
import test from 'node:test';
import { gzipSync } from 'node:zlib';

import {
  MIN_TEXT_CHARS,
  archiveLocation,
  chooseSource,
  decodeSource,
  derivedObjectPath,
  extractArticle,
  isInterstitialText,
  parseDeriveArgs,
  readabilityEntry,
  stripHeavyMarkup,
  summarizeRows,
} from '../readability-derive.js';

const PARAGRAPH =
  'Rivers carve their valleys over thousands of years, and the shape of a valley tells the story of the water that made it. ';

function page(body: string): string {
  return `<!doctype html><html><head><title>Valleys</title><style>body{color:red}</style>
<script>window.tracker = 1;</script></head><body><nav>Home | About | Login</nav>
<article><h1>How rivers carve valleys</h1>${body}</article><footer>Copyright 2024</footer></body></html>`;
}

test('archiveLocation reads a gs:// path', () => {
  assert.deepEqual(
    archiveLocation({ status: 'success', gcs_path: 'gs://bucket-a/archives/x/singlefile/output.html.gz' }),
    { bucket: 'bucket-a', path: 'archives/x/singlefile/output.html.gz' }
  );
});

test('archiveLocation joins a Pocket-era bucket and relative path', () => {
  assert.deepEqual(
    archiveLocation({ status: 'success', gcs_bucket: 'bucket-b', gcs_path: 'archives/pocket_1/monolith/output.html.gz' }),
    { bucket: 'bucket-b', path: 'archives/pocket_1/monolith/output.html.gz' }
  );
});

test('archiveLocation refuses an entry that is not a stored success', () => {
  assert.equal(archiveLocation({ status: 'success', gcs_path: null, gcs_bucket: null }), undefined);
  assert.equal(archiveLocation({ status: 'uploading', gcs_path: 'gs://b/p' }), undefined);
  assert.equal(archiveLocation({ status: 'success', gcs_path: 'archives/p' }), undefined);
  assert.equal(archiveLocation(undefined), undefined);
});

test('chooseSource prefers the rendered page, then SingleFile, then Monolith', () => {
  const stored = (name: string) => ({ status: 'success', gcs_path: `gs://b/${name}` });
  assert.equal(chooseSource({ archives: { monolith: stored('m'), singlefile: stored('s'), rendered: stored('r') } })?.kind, 'rendered');
  assert.equal(chooseSource({ archives: { monolith: stored('m'), singlefile: stored('s') } })?.kind, 'singlefile');
  assert.equal(chooseSource({ archives: { monolith: stored('m'), pdf: stored('p') } })?.kind, 'monolith');
  assert.equal(chooseSource({ archives: { pdf: stored('p') } }), undefined);
  assert.equal(chooseSource(undefined), undefined);
});

test('derivedObjectPath is where the readability worker stores its markdown', () => {
  assert.equal(derivedObjectPath('abc'), 'archives/abc/readability/output.md.gz');
});

test('decodeSource gunzips bytes that are still gzip, and passes plain bytes through', () => {
  assert.equal(decodeSource(gzipSync(Buffer.from('<p>hello</p>'))), '<p>hello</p>');
  assert.equal(decodeSource(Buffer.from('<p>plain</p>')), '<p>plain</p>');
});

test('stripHeavyMarkup drops scripts, styles and inlined data, and keeps the text', () => {
  const html =
    '<style>.a{}</style><script>x()</script><img src="data:image/png;base64,AAAA"><div style="background:url(data:image/png;base64,BBBB)">Kept text</div>';
  const stripped = stripHeavyMarkup(html);
  assert.ok(!stripped.includes('base64'));
  assert.ok(!stripped.includes('x()'));
  assert.ok(stripped.includes('Kept text'));
});

test('extractArticle returns the article as the readability markdown', () => {
  const result = extractArticle(page(`<p>${PARAGRAPH.repeat(6)}</p><p>${PARAGRAPH.repeat(4)}</p>`));
  assert.equal(result.ok, true);
  if (!result.ok) return;
  assert.ok(result.markdown.startsWith('# '));
  assert.ok(result.markdown.includes('Rivers carve their valleys'));
  assert.ok(!result.markdown.includes('window.tracker'));
  assert.ok(result.textChars >= MIN_TEXT_CHARS);
});

test('extractArticle refuses a page with too little text', () => {
  const result = extractArticle(page('<p>Page not found.</p>'));
  assert.equal(result.ok, false);
});

test('readabilityEntry has the shape the archive gateway finalizes', () => {
  const entry = readabilityEntry({ bucket: 'b', path: 'archives/x/readability/output.md.gz' }, { compressed: 400, raw: 1000 }, new Date('2026-12-01T00:00:00.000Z'));
  assert.deepEqual(entry, {
    status: 'success',
    gcs_path: 'gs://b/archives/x/readability/output.md.gz',
    gcs_bucket: 'b',
    compressed_size: 400,
    compression_ratio: 0.4,
    created_at: '2026-12-01T00:00:00.000Z',
  });
});

test('parseDeriveArgs reads the rate and refuses a bad one', () => {
  const args = parseDeriveArgs(['--user', 'u1', '--rate', '2', '--apply']);
  assert.equal(args.rate, 2);
  assert.equal(args.apply, true);
  assert.equal(args.user, 'u1');
  assert.throws(() => parseDeriveArgs(['--user', 'u1', '--rate', '0']));
  assert.throws(() => parseDeriveArgs(['--user', 'u1', '--rate', '50']));
});

test('summarizeRows counts outcomes, reasons, sources and rows that fire no trigger', () => {
  const summary = summarizeRows([
    { itemId: 'a', sharedId: 'a', title: '', source: 'singlefile', outcome: 'written', triggersTagging: true },
    { itemId: 'b', sharedId: 'b', title: '', source: 'monolith', outcome: 'written', triggersTagging: false },
    { itemId: 'c', sharedId: 'c', title: '', outcome: 'skipped', reason: 'no_source' },
  ]);
  assert.deepEqual(summary.outcomes, { written: 2, skipped: 1 });
  assert.deepEqual(summary.reasons, { no_source: 1 });
  assert.deepEqual(summary.sources, { singlefile: 1, monolith: 1 });
  assert.deepEqual(summary.noTrigger, { written: 1 });
});

test('extractArticle refuses a browser error page saved in place of the article', () => {
  const html = `<html><head><title>Privacy error</title></head><body><div id="main-content"><h1>Your connection is not private</h1>
<p>${'Attackers might be trying to steal your information from example.com (for example, passwords, messages, or credit cards). '.repeat(8)}</p>
<p>NET::ERR_CERT_DATE_INVALID</p></div></body></html>`;
  const result = extractArticle(html);
  assert.equal(result.ok, false);
  if (!result.ok) assert.equal(result.reason, 'not_article');
});

test('isInterstitialText matches bot walls by title or opening, and keeps an article that quotes them', () => {
  assert.equal(isInterstitialText('archive.fo', 'One more step Please complete the security check to access archive.fo'), true);
  assert.equal(isInterstitialText('Just a moment...', 'anything'), true);
  assert.equal(isInterstitialText('Sorry, you have been blocked', 'This website is using a security service'), true);
  assert.equal(isInterstitialText('Page not found | Towards Data Science', 'Your home for data science'), true);
  assert.equal(isInterstitialText('Page not found - Salon.com', 'Copyright'), true);
  assert.equal(isInterstitialText('Page not found: a history of the 404', 'A long article.'), false);
  assert.equal(isInterstitialText('How TLS errors work', 'Browsers show "Your connection is not private" when a certificate fails.'), false);
  assert.equal(isInterstitialText('Privacy error handling in Rust', 'A long article.'), false);
});

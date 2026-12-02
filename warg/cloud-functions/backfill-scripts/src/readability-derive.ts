import { resolve } from 'node:path';
import process from 'node:process';
import { gunzipSync, gzipSync } from 'node:zlib';

import { Readability } from '@mozilla/readability';
import { getStorage } from 'firebase-admin/storage';
import type { DocumentData, Firestore } from 'firebase-admin/firestore';
import { parseHTML } from 'linkedom';
import { toMarkdown } from '@warg/shared/readability-markdown';
import { isChallengePage, isProxyErrorPage } from '@warg/shared/render-content';
import { readabilityGcsPath } from '@warg/user-triggers/dist/shared/tagging/decide.js';
import { recordDerivedReadabilityInTransaction, type GatewayArchiveEntry } from '@warg/article-writer';

import { sharedArticlesCollection, streamUserArticles } from './articles.js';
import { assertTargetEnv, getDb, isMain, parseArgs, requireProjectId, type CliArgs } from './firebase.js';
import { isDeleted } from './rederive.js';
import { userLabel, utcStamp, writeJsonReport } from './report.js';

/**
 * Writes a `readability` archive for the reader's articles that were archived
 * without one (the Pocket-era pipeline kept whole pages but not always their
 * Readability extract). It runs Readability over a stored whole-page archive,
 * exactly as the readability worker does over the rendered page, and stores
 * the same markdown at the same place. The tagging trigger then tags each
 * article as if Warg had just finished it.
 *
 * Dry run by default: it downloads and extracts but writes nothing.
 */

/** The whole-page archives Readability can read, best first: `rendered` is the page the worker reads. */
export const SOURCE_KINDS = ['rendered', 'singlefile', 'monolith'] as const;
export type SourceKind = (typeof SOURCE_KINDS)[number];

/** Less text than this is a stub, an error page or a paywall: no archive is written for it. */
export const MIN_TEXT_CHARS = 300;
/** A page larger than this after decompression is not parsed. */
export const MAX_SOURCE_BYTES = 80 * 1024 * 1024;
export const DEFAULT_RATE = 1;
const EXTRACT_CONCURRENCY = 4;
const PREVIEW_CHARS = 400;

export interface ObjectLocation {
  bucket: string;
  path: string;
}

function isRecord(value: unknown): value is Record<string, unknown> {
  return typeof value === 'object' && value !== null && !Array.isArray(value);
}

/**
 * Where an archive entry's object is. Warg writes `gs://<bucket>/<path>`; the
 * Pocket-era pipeline wrote the bucket in `gcs_bucket` and a relative path.
 */
export function archiveLocation(entry: unknown): ObjectLocation | undefined {
  if (!isRecord(entry) || entry['status'] !== 'success') return undefined;
  const path = entry['gcs_path'];
  if (typeof path !== 'string' || path === '') return undefined;
  const full = /^gs:\/\/([^/]+)\/(.+)$/.exec(path);
  if (full?.[1] && full[2]) return { bucket: full[1], path: full[2] };
  const bucket = entry['gcs_bucket'];
  if (path.startsWith('gs://') || typeof bucket !== 'string' || bucket === '') return undefined;
  return { bucket, path: path.replace(/^\/+/, '') };
}

/** The best whole-page archive of a shared article, or undefined when it has none. */
export function chooseSource(sharedArticle: DocumentData | undefined): (ObjectLocation & { kind: SourceKind }) | undefined {
  const archives = sharedArticle?.['archives'];
  if (!isRecord(archives)) return undefined;
  for (const kind of SOURCE_KINDS) {
    const location = archiveLocation(archives[kind]);
    if (location) return { kind, ...location };
  }
  return undefined;
}

/** The object the derived markdown goes to: where the readability worker's copy lives. */
export function derivedObjectPath(sharedId: string): string {
  return `archives/${sharedId}/readability/output.md.gz`;
}

/** The object's bytes as text, gunzipped when they are still gzip (an object stored without its encoding). */
export function decodeSource(bytes: Buffer): string {
  const raw = bytes.length > 2 && bytes[0] === 0x1f && bytes[1] === 0x8b ? gunzipSync(bytes) : bytes;
  return raw.toString('utf8');
}

/**
 * The page without what Readability throws away and what makes a saved page
 * large: scripts, styles and inlined `data:` resources. The text is untouched.
 */
export function stripHeavyMarkup(html: string): string {
  return html
    .replace(/<script\b[\s\S]*?<\/script>/gi, '')
    .replace(/<style\b[\s\S]*?<\/style>/gi, '')
    .replace(/\b(src|href|srcset|poster)\s*=\s*("data:[^"]*"|'data:[^']*')/gi, '$1=""')
    .replace(/url\(\s*(["']?)data:[^)]*\)/gi, 'none');
}

/** Titles of pages a browser or a bot wall shows in place of the article. */
const INTERSTITIAL_TITLE =
  /^\s*(privacy error|your connection is not private|this site can.t be reached|problem loading page|just a moment\.*|attention required!?.*|access denied|403 forbidden|404 not found|page not found|one more step|security check|are you a robot\??|(sorry, )?you have been blocked)\s*([|–—-]\s*[^|–—-]*)?$/i;
/** How such a page opens; matched only at the start of the text, so an article that quotes it is kept. */
const INTERSTITIAL_OPENING =
  /^\W*(one more step\b|please complete the security check|checking your browser before accessing|your connection is not private|enable javascript and cookies to continue|verify you are (a )?human|this site can.t be reached)/i;

/**
 * True when the extract is a browser error page or a bot wall that the
 * archiver saved in place of the article. A saved page has lost the vendor
 * scripts that `isChallengePage` looks for, so its title and opening words decide.
 */
export function isInterstitialText(title: string | undefined, text: string): boolean {
  return INTERSTITIAL_TITLE.test(title ?? '') || INTERSTITIAL_OPENING.test(text.slice(0, 300));
}

export type Extraction =
  | { ok: true; title: string | undefined; textChars: number; markdown: string }
  | { ok: false; reason: 'no_article' | 'too_short' | 'not_article'; textChars: number };

/** Readability over the page, as the readability worker runs it, and the markdown it stores. */
export function extractArticle(html: string): Extraction {
  if (isChallengePage(html) || isProxyErrorPage(html)) return { ok: false, reason: 'not_article', textChars: 0 };
  const { document } = parseHTML(stripHeavyMarkup(html));
  // linkedom's document is the DOM Readability walks; its types are linkedom's own.
  const article = new Readability(document as unknown as ConstructorParameters<typeof Readability>[0]).parse();
  if (!article) return { ok: false, reason: 'no_article', textChars: 0 };
  const text = (article.textContent ?? '').trim();
  if (text.length < MIN_TEXT_CHARS) return { ok: false, reason: 'too_short', textChars: text.length };
  if (isInterstitialText(article.title ?? undefined, text)) return { ok: false, reason: 'not_article', textChars: text.length };
  const markdown = toMarkdown({
    title: article.title ?? null,
    byline: article.byline ?? null,
    publishedTime: article.publishedTime ?? null,
    textContent: article.textContent ?? null,
  });
  return { ok: true, title: article.title ?? undefined, textChars: text.length, markdown };
}

/** The `archives.readability` entry, in the shape the archive gateway finalizes. */
export function readabilityEntry(
  location: ObjectLocation,
  sizes: { compressed: number; raw: number },
  now: Date
): GatewayArchiveEntry {
  return {
    status: 'success',
    gcs_path: `gs://${location.bucket}/${location.path}`,
    gcs_bucket: location.bucket,
    compressed_size: sizes.compressed,
    compression_ratio: sizes.raw > 0 ? Math.round((sizes.compressed / sizes.raw) * 1000) / 1000 : 1,
    created_at: now.toISOString(),
  };
}

export type RowOutcome = 'derived' | 'written' | 'skipped' | 'failed';
export type RowReason =
  | 'no_source'
  | 'no_article'
  | 'too_short'
  | 'not_article'
  | 'source_too_large'
  | 'already_readable'
  | 'error';

export interface DeriveRow {
  itemId: string;
  sharedId: string;
  title: string;
  source?: SourceKind;
  outcome: RowOutcome;
  reason?: RowReason;
  /** False when the article had a readability entry the tagger could not read, so the trigger does not fire. */
  triggersTagging?: boolean;
  textChars?: number;
  detail?: string;
  preview?: string;
}

interface Candidate {
  itemId: string;
  sharedId: string;
  title: string;
}

/** The reader's live, linked articles whose shared article has no readability text the tagger can read. */
async function findCandidates(db: Firestore, uid: string, limit: number): Promise<Candidate[]> {
  const linked: Candidate[] = [];
  for await (const doc of streamUserArticles(db, uid)) {
    const data = doc.data();
    const canonicalId = data['canonicalId'];
    if (isDeleted(data) || typeof canonicalId !== 'string' || canonicalId === '') continue;
    const title = typeof data['title'] === 'string' ? data['title'] : '';
    linked.push({ itemId: doc.id, sharedId: canonicalId, title });
  }
  const candidates: Candidate[] = [];
  for (let i = 0; i < linked.length && candidates.length < limit; i += 200) {
    const page = linked.slice(i, i + 200);
    const shared = await db.getAll(...page.map((c) => sharedArticlesCollection(db).doc(c.sharedId)));
    page.forEach((candidate, j) => {
      if (candidates.length < limit && readabilityGcsPath(shared[j]?.data()) === undefined) candidates.push(candidate);
    });
  }
  return candidates;
}

/** Waits so that calls to `next()` are at least `1 / rate` seconds apart. */
function pacer(rate: number): () => Promise<void> {
  const gapMs = 1000 / rate;
  let nextAt = 0;
  return async () => {
    const now = Date.now();
    const at = Math.max(now, nextAt);
    nextAt = at + gapMs;
    if (at > now) await new Promise((done) => setTimeout(done, at - now));
  };
}

async function download(location: ObjectLocation): Promise<Buffer> {
  const [bytes] = await getStorage().bucket(location.bucket).file(location.path).download();
  return bytes;
}

/** Stores the gzip markdown; an object already there from an earlier run is kept and reused. */
async function upload(location: ObjectLocation, gz: Buffer, source: SourceKind): Promise<number> {
  const file = getStorage().bucket(location.bucket).file(location.path);
  try {
    await file.save(gz, {
      resumable: false,
      contentType: 'text/markdown',
      metadata: { contentEncoding: 'gzip', metadata: { derived_from: source, derived_by: 'readability-derive' } },
      preconditionOpts: { ifGenerationMatch: 0 },
    });
    return gz.length;
  } catch (error) {
    if (!isRecord(error) || error['code'] !== 412) throw error;
    const [metadata] = await file.getMetadata();
    return Number(metadata.size ?? gz.length);
  }
}

/** Writes the entry unless the article became readable meanwhile (the live pipeline won the race). */
async function writeEntry(db: Firestore, sharedId: string, entry: GatewayArchiveEntry): Promise<'written' | 'already_readable'> {
  const ref = sharedArticlesCollection(db).doc(sharedId);
  return db.runTransaction(async (tx) => {
    const snapshot = await tx.get(ref);
    if (readabilityGcsPath(snapshot.data()) !== undefined) return 'already_readable';
    recordDerivedReadabilityInTransaction(tx, ref, entry);
    return 'written';
  });
}

async function deriveOne(
  db: Firestore,
  candidate: Candidate,
  apply: boolean,
  pace: () => Promise<void>
): Promise<DeriveRow> {
  const base = { itemId: candidate.itemId, sharedId: candidate.sharedId, title: candidate.title };
  const sharedData = (await sharedArticlesCollection(db).doc(candidate.sharedId).get()).data();
  const source = chooseSource(sharedData);
  if (!source) return { ...base, outcome: 'skipped', reason: 'no_source' };
  // An entry with status success already fired the readable trigger once; writing over it fires nothing.
  const triggersTagging = !(isRecord(sharedData?.['archives']) && isRecord(sharedData['archives']['readability'])
    && sharedData['archives']['readability']['status'] === 'success');
  try {
    const bytes = await download(source);
    const html = decodeSource(bytes);
    if (html.length > MAX_SOURCE_BYTES) return { ...base, source: source.kind, outcome: 'skipped', reason: 'source_too_large' };
    const extraction = extractArticle(html);
    if (!extraction.ok) {
      return { ...base, source: source.kind, outcome: 'skipped', reason: extraction.reason, textChars: extraction.textChars };
    }
    const row: DeriveRow = {
      ...base,
      source: source.kind,
      outcome: 'derived',
      triggersTagging,
      textChars: extraction.textChars,
      preview: extraction.markdown.slice(0, PREVIEW_CHARS),
    };
    if (!apply) return row;

    const raw = Buffer.from(extraction.markdown, 'utf8');
    const gz = gzipSync(raw);
    const target = { bucket: source.bucket, path: derivedObjectPath(candidate.sharedId) };
    const compressed = await upload(target, gz, source.kind);
    await pace();
    const written = await writeEntry(db, candidate.sharedId, readabilityEntry(target, { compressed, raw: raw.length }, new Date()));
    return written === 'written' ? { ...row, outcome: 'written' } : { ...row, outcome: 'skipped', reason: 'already_readable' };
  } catch (error) {
    return { ...base, source: source.kind, outcome: 'failed', reason: 'error', detail: error instanceof Error ? error.message : String(error) };
  }
}

export interface DeriveArgs extends CliArgs {
  rate: number;
  reportPath: string;
}

export function parseDeriveArgs(argv: readonly string[], now: Date = new Date()): DeriveArgs {
  const rest = [...argv];
  const take = (flag: string): string | undefined => {
    const at = rest.indexOf(flag);
    if (at === -1) return undefined;
    const value = rest[at + 1];
    if (value === undefined) throw new Error(`${flag} needs a value`);
    rest.splice(at, 2);
    return value;
  };
  const rateRaw = take('--rate');
  const reportRaw = take('--report');
  const rate = rateRaw === undefined ? DEFAULT_RATE : Number(rateRaw);
  if (!Number.isFinite(rate) || rate <= 0 || rate > 10) throw new Error(`--rate must be a number above 0 and at most 10, got "${rateRaw}"`);
  const reportPath = reportRaw === undefined
    ? resolve(process.cwd(), 'tmp', `readability-derive-${utcStamp(now)}.json`)
    : resolve(process.cwd(), reportRaw);
  return { ...parseArgs(rest), rate, reportPath };
}

/** The counts of the rows by outcome, reason and source. */
export function summarizeRows(rows: readonly DeriveRow[]): Record<string, Record<string, number>> {
  const count = (key: (row: DeriveRow) => string | undefined): Record<string, number> => {
    const counts: Record<string, number> = {};
    for (const row of rows) {
      const k = key(row);
      if (k !== undefined) counts[k] = (counts[k] ?? 0) + 1;
    }
    return counts;
  };
  return {
    outcomes: count((row) => row.outcome),
    reasons: count((row) => row.reason),
    sources: count((row) => (row.outcome === 'derived' || row.outcome === 'written' ? row.source : undefined)),
    noTrigger: count((row) => (row.triggersTagging === false ? row.outcome : undefined)),
  };
}

async function main(): Promise<void> {
  let args: DeriveArgs;
  try {
    args = parseDeriveArgs(process.argv.slice(2));
    requireProjectId();
  } catch (error) {
    console.error(`[readability-derive] ${error instanceof Error ? error.message : String(error)}`);
    process.exit(2);
  }
  if (args.apply) await assertTargetEnv(args.yes);

  const db = getDb();
  const candidates = await findCandidates(db, args.user, args.limit);
  console.log(JSON.stringify({ event: 'readability_derive_start', mode: args.apply ? 'apply' : 'dry-run', candidates: candidates.length }));

  const pace = pacer(args.rate);
  const rows: DeriveRow[] = new Array(candidates.length);
  let next = 0;
  let done = 0;
  const worker = async (): Promise<void> => {
    for (let index = next++; index < candidates.length; index = next++) {
      const candidate = candidates[index];
      if (!candidate) continue;
      rows[index] = await deriveOne(db, candidate, args.apply, pace);
      done++;
      if (done % 100 === 0) console.log(JSON.stringify({ event: 'readability_derive_progress', done, of: candidates.length }));
    }
  };
  await Promise.all(Array.from({ length: EXTRACT_CONCURRENCY }, worker));

  const summary = summarizeRows(rows);
  await writeJsonReport(args.reportPath, {
    mode: args.apply ? 'apply' : 'dry-run',
    user: userLabel(args.user),
    at: new Date().toISOString(),
    minTextChars: MIN_TEXT_CHARS,
    summary,
    rows,
  });
  console.log(JSON.stringify({ event: 'readability_derive_report', candidates: candidates.length, ...summary }));
  console.log(`[readability-derive] report: ${args.reportPath}`);
  process.exit(rows.some((row) => row.outcome === 'failed') ? 1 : 0);
}

if (isMain(import.meta.url)) {
  void main();
}

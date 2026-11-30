import { writeFile } from 'node:fs/promises';
import { resolve } from 'node:path';
import process from 'node:process';

import type { Firestore, QueryDocumentSnapshot } from 'firebase-admin/firestore';
import { readTaggingConfig, type TaggingConfig } from '@warg/user-triggers/dist/shared/tagging/config.js';
import { makeTaggingDeps } from '@warg/user-triggers/dist/shared/tagging/deps.js';
import {
  buildTagDescription,
  undescribedApprovedEntries,
  type DescriptionDeps,
} from '@warg/user-triggers/dist/shared/tagging/description.js';
import {
  readManualTags,
  readTaggingStatus,
  runTagging,
  type TaggingDeps,
} from '@warg/user-triggers/dist/shared/tagging/run.js';

import { sharedArticlesCollection, streamUserArticles, userArticlesCollection } from './articles.js';
import { isDeleted } from './rederive.js';
import { assertTargetEnv, getDb, isMain, parseArgs, requireProjectId, type CliArgs } from './firebase.js';
import { userLabel, utcStamp, writeJsonReport } from './report.js';
import { DEFAULT_POOL, runPool, type PoolOptions } from './tag-backfill-pool.js';
import {
  articleRow,
  descriptionRow,
  skipRow,
  summarize,
  type ArticleRow,
  type ArticleSkip,
  type DescriptionRow,
  renderMarkdown,
  type TagBackfillReport,
} from './tag-backfill-report.js';

/**
 * Tags one reader's existing library with the same tagging run as a new save.
 * Dry run by default: the run makes its reads and model calls and writes
 * nothing, and the report lists what it would write and what it would cost.
 * `--apply` first builds the description of every approved tag that has none,
 * then tags each article exactly as a live run would.
 *
 *   pnpm --filter @warg/backfill-scripts tag --user <uid> [--apply] [--limit N] [--yes]
 *     [--concurrency N] [--page-size N] [--report <path>]
 *
 * The report (under the gitignored tmp/ by default) names titles and tags and
 * stays on the operator machine; the stdout line carries counts only and names
 * the reader by a label, never by the uid.
 */

export interface DescriptionPhase {
  rows: DescriptionRow[];
  /** The descriptions a dry run built and did not store, by tag name. */
  descriptions: Map<string, string>;
  /** Apply mode: the tags whose description stayed `failed`; the run stops before tagging any article. */
  failed: string[];
}

/**
 * Phase 1: a description for each approved vocabulary entry that has none,
 * through the pool. A dry run keeps the descriptions in memory, so the article
 * phase scores with them; apply mode stores them first.
 */
export async function describeVocabulary(
  db: Firestore,
  uid: string,
  options: { apply: boolean },
  deps: DescriptionDeps,
  pool: PoolOptions
): Promise<DescriptionPhase> {
  const names = await undescribedApprovedEntries(db, uid);
  const results = await runPool(
    names,
    (name) => buildTagDescription({ db, uid, name, dryRun: !options.apply }, deps),
    pool
  );
  const phase: DescriptionPhase = { rows: [], descriptions: new Map(), failed: [] };
  results.forEach(({ result }, index) => {
    const name = names[index];
    if (name === undefined) return;
    phase.rows.push(descriptionRow(name, result));
    if (result.description !== undefined) phase.descriptions.set(name, result.description);
    if (options.apply && result.outcome === 'failed') phase.failed.push(name);
  });
  return phase;
}

export interface BackfillOptions {
  uid: string;
  apply: boolean;
  /** Articles read at most (Infinity for all). */
  limit: number;
  pageSize: number;
  pool: PoolOptions;
  /** The tagging configuration of the run; the script forces `enabled`. */
  config: TaggingConfig;
  nowMs?: () => number;
}

export interface BackfillResult {
  report: TagBackfillReport;
  /** Articles whose run was still retryable when its rounds ran out. */
  exhausted: number;
  /** Apply mode: a description failed, so no article was tagged. */
  stoppedBeforeTagging: boolean;
}

interface Candidate {
  itemId: string;
  title: string;
  canonicalId: string;
  manualTags: string[];
}

function text(value: unknown): string {
  return typeof value === 'string' ? value : '';
}

/**
 * Phase 1, then phase 2: each of the reader's articles, up to `limit`, read
 * page by page. An article that is deleted, not linked to a shared article,
 * or already tagged is reported and not run, so a second run resumes and never
 * tags an article twice. Every other article is run through the pool with the
 * tagging run of a live save, in the mode of the backfill.
 */
export async function backfillTags(db: Firestore, options: BackfillOptions, deps: TaggingDeps): Promise<BackfillResult> {
  const { uid, apply, config } = options;
  const nowMs = options.nowMs ?? Date.now;
  const runDeps: TaggingDeps = { ...deps, config: () => config, nowMs };
  const report = (rows: ArticleRow[], descriptions: DescriptionRow[], articlesInLibrary?: number): TagBackfillReport => ({
    mode: apply ? 'apply' : 'dry-run',
    user: userLabel(uid),
    at: new Date(nowMs()).toISOString(),
    config: {
      suggestThreshold: config.suggestThreshold,
      applyThreshold: config.applyThreshold,
      newTagThreshold: config.newTagThreshold,
      model: config.model,
      geminiModel: config.geminiModel,
    },
    summary: summarize({ rows, descriptions, bars: config, ...(articlesInLibrary === undefined ? {} : { articlesInLibrary }) }),
    descriptions,
    rows,
  });

  const phase = await describeVocabulary(db, uid, { apply }, runDeps, options.pool);
  if (phase.failed.length > 0) {
    return { report: report([], phase.rows), exhausted: 0, stoppedBeforeTagging: true };
  }

  // A run article holds its place in the order of the library until its run ends.
  const slots: Array<ArticleRow | undefined> = [];
  const candidates: Array<{ candidate: Candidate; row: number }> = [];
  // The status and manual tags of each article are read SCAN_BATCH at a time,
  // in parallel; the rows keep the order of the library.
  const scan = async (docs: QueryDocumentSnapshot[]): Promise<void> => {
    const scanned = await Promise.all(
      docs.map(async (doc) => {
        const data = doc.data();
        const [manualTags, status] = await Promise.all([
          readManualTags(db, uid, doc.id),
          readTaggingStatus(db, uid, doc.id),
        ]);
        return { doc, data, manualTags, status };
      })
    );
    for (const { doc, data, manualTags, status } of scanned) {
      const title = text(data['title']);
      const canonicalId = text(data['canonicalId']);
      let skip: ArticleSkip | undefined;
      if (isDeleted(data)) skip = 'deleted';
      else if (canonicalId === '') skip = 'unlinked';
      else if (status === 'tagged') skip = 'already_tagged';
      if (skip) {
        slots.push(skipRow({ itemId: doc.id, title, manualTags, skip }));
        continue;
      }
      candidates.push({ candidate: { itemId: doc.id, title, canonicalId, manualTags }, row: slots.length });
      slots.push(undefined);
    }
  };
  let read = 0;
  let batch: QueryDocumentSnapshot[] = [];
  for await (const doc of streamUserArticles(db, uid, options.pageSize)) {
    if (read >= options.limit) break;
    read++;
    batch.push(doc);
    if (batch.length >= SCAN_BATCH) {
      await scan(batch);
      batch = [];
    }
  }
  await scan(batch);

  const mode = apply ? 'write' : 'dry-run';
  const results = await runPool(
    candidates.map((c) => c.candidate),
    async (candidate, round) => {
      const shared = (await sharedArticlesCollection(db).doc(candidate.canonicalId).get()).data();
      return runTagging(
        {
          db,
          uid,
          itemId: candidate.itemId,
          sharedArticle: shared,
          trigger: 'backfill',
          attempt: round,
          mode,
          descriptions: phase.descriptions,
        },
        runDeps
      );
    },
    options.pool
  );
  let exhausted = 0;
  results.forEach(({ result, exhausted: out }, index) => {
    const entry = candidates[index];
    if (!entry) return;
    if (out) exhausted++;
    slots[entry.row] = articleRow({ ...entry.candidate, outcome: result });
  });
  const rows = slots.flatMap((row) => (row ? [row] : []));

  const articlesInLibrary = Number.isFinite(options.limit)
    ? (await userArticlesCollection(db, uid).count().get()).data().count
    : undefined;
  return { report: report(rows, phase.rows, articlesInLibrary), exhausted, stoppedBeforeTagging: false };
}

/** The keys the run needs, read from the operator's environment. */
export const KEY_NAMES = ['TYPESAFE_API_KEY', 'GEMINI_API_KEY'] as const;

/** Articles whose status and manual tags are read in parallel during the scan. */
const SCAN_BATCH = 20;
const DEFAULT_CONCURRENCY = 2;
const MAX_CONCURRENCY = 8;
const DEFAULT_PAGE_SIZE = 250;

export interface TagBackfillArgs extends CliArgs {
  readonly concurrency: number;
  readonly pageSize: number;
  /** The JSON report; the Markdown report sits beside it. */
  readonly reportPath: string;
}

/** Takes `flag <value>` out of `rest`, or undefined when the flag is absent. */
function takeValue(rest: string[], flag: string): string | undefined {
  const at = rest.indexOf(flag);
  if (at === -1) return undefined;
  const value = rest[at + 1];
  if (value === undefined || value.startsWith('--')) throw new Error(`${flag} needs a value`);
  rest.splice(at, 2);
  return value;
}

function integerIn(flag: string, raw: string, min: number, max: number): number {
  const value = Number(raw);
  if (!Number.isInteger(value) || value < min || value > max) {
    throw new Error(`${flag} must be a whole number from ${min} to ${max}, got "${raw}"`);
  }
  return value;
}

/** The backfill's flags: the shared `--user`, `--apply`, `--limit`, `--yes`, plus `--concurrency`, `--page-size` and `--report`. */
export function parseTagBackfillArgs(argv: readonly string[], now: Date = new Date()): TagBackfillArgs {
  const rest = [...argv];
  const concurrencyRaw = takeValue(rest, '--concurrency');
  const pageSizeRaw = takeValue(rest, '--page-size');
  const reportRaw = takeValue(rest, '--report');
  const concurrency =
    concurrencyRaw === undefined ? DEFAULT_CONCURRENCY : integerIn('--concurrency', concurrencyRaw, 1, MAX_CONCURRENCY);
  const pageSize = pageSizeRaw === undefined ? DEFAULT_PAGE_SIZE : integerIn('--page-size', pageSizeRaw, 1, 1000);
  const reportPath =
    reportRaw === undefined
      ? resolve(process.cwd(), 'tmp', `tag-backfill-${utcStamp(now)}.json`)
      : resolve(process.cwd(), reportRaw);
  return { ...parseArgs(rest), concurrency, pageSize, reportPath };
}

/** The Markdown report's path: the JSON path with `.md` in place of `.json`. */
export function markdownPath(reportPath: string): string {
  return reportPath.endsWith('.json') ? `${reportPath.slice(0, -'.json'.length)}.md` : `${reportPath}.md`;
}

/** The counts of a report, for the stdout line. */
export function reportLine(report: TagBackfillReport): Record<string, unknown> {
  const { summary } = report;
  return {
    event: 'tagging_backfill_report',
    mode: report.mode,
    user: report.user,
    articles: summary.articles,
    articles_run: summary.articlesRun,
    outcomes: summary.outcomes,
    reasons: summary.reasons,
    origins: summary.origins,
    descriptions: summary.descriptions,
    calibration_scored: summary.calibration.scored,
    tokens: summary.tokens,
    cost_usd: summary.costUsd.total,
    projected_cost_usd: summary.projection?.costUsd ?? null,
  };
}

/** 0 when done; 1 when some article stayed failed; 2 when a description failed in apply mode. */
export function exitCode(result: BackfillResult): number {
  if (result.stoppedBeforeTagging) return 2;
  const failed = result.report.rows.some((row) => row.outcome === 'failed');
  return failed || result.exhausted > 0 ? 1 : 0;
}

function refuse(message: string): never {
  console.error(`[tag-backfill] ${message}`);
  process.exit(2);
}

async function main(): Promise<void> {
  let args: TagBackfillArgs;
  let projectId: string;
  let config: TaggingConfig;
  try {
    args = parseTagBackfillArgs(process.argv.slice(2));
    projectId = requireProjectId();
    // The operator run is itself the explicit act: the triggers' kill switch does not gate it.
    config = { ...readTaggingConfig(), enabled: true };
  } catch (error) {
    refuse(error instanceof Error ? error.message : String(error));
  }
  for (const name of KEY_NAMES) {
    if (!process.env[name]) refuse(`set ${name} in the environment; the run makes model calls even in a dry run`);
  }

  const mode = args.apply ? 'APPLY' : 'dry-run';
  console.log(`[tag-backfill] mode=${mode} project=${projectId} user=${userLabel(args.user)} concurrency=${args.concurrency}`);
  console.log(
    `[tag-backfill] bars: suggest ${config.suggestThreshold}, apply ${config.applyThreshold}, new tag ${config.newTagThreshold}; models ${config.model}, ${config.geminiModel}`
  );
  // A dry run spends model tokens against real articles, so it waits too.
  await assertTargetEnv(args.yes);

  const deps = makeTaggingDeps({
    typesafeApiKey: () => process.env['TYPESAFE_API_KEY'] ?? '',
    geminiApiKey: () => process.env['GEMINI_API_KEY'] ?? '',
  });
  const result = await backfillTags(
    getDb(),
    {
      uid: args.user,
      apply: args.apply,
      limit: args.limit,
      pageSize: args.pageSize,
      config,
      pool: { ...DEFAULT_POOL, concurrency: args.concurrency, sleep: (ms) => new Promise((done) => setTimeout(done, ms)) },
    },
    deps
  );

  await writeJsonReport(args.reportPath, result.report);
  await writeFile(markdownPath(args.reportPath), renderMarkdown(result.report), 'utf8');
  console.log(JSON.stringify(reportLine(result.report)));
  console.log(`[tag-backfill] report: ${args.reportPath} and ${markdownPath(args.reportPath)}`);
  if (result.stoppedBeforeTagging) {
    console.error('[tag-backfill] a tag description failed, so no article was tagged; see the report');
  } else if (!args.apply) {
    console.log('[tag-backfill] dry run: review the report, then run again with --apply, or tune the bars first');
  }
  process.exitCode = exitCode(result);
}

if (isMain(import.meta.url)) {
  main().catch((error: unknown) => {
    console.error(error);
    process.exit(1);
  });
}

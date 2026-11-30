import type { Firestore } from 'firebase-admin/firestore';
import type { TaggingConfig } from '@warg/user-triggers/dist/shared/tagging/config.js';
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
import { userLabel } from './report.js';
import { runPool, type PoolOptions } from './tag-backfill-pool.js';
import {
  articleRow,
  descriptionRow,
  skipRow,
  summarize,
  type ArticleRow,
  type ArticleSkip,
  type DescriptionRow,
  type TagBackfillReport,
} from './tag-backfill-report.js';

/**
 * Tags one reader's existing library with the same tagging run as a new save.
 * Dry run by default: the run makes its reads and model calls and writes
 * nothing, and the report lists what it would write and what it would cost.
 * `--apply` first builds the description of every approved tag that has none,
 * then tags each article exactly as a live run would.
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
  let read = 0;
  for await (const doc of streamUserArticles(db, uid, options.pageSize)) {
    if (read >= options.limit) break;
    read++;
    const data = doc.data();
    const title = text(data['title']);
    const manualTags = await readManualTags(db, uid, doc.id);
    const canonicalId = text(data['canonicalId']);
    let skip: ArticleSkip | undefined;
    if (isDeleted(data)) skip = 'deleted';
    else if (canonicalId === '') skip = 'unlinked';
    else if ((await readTaggingStatus(db, uid, doc.id)) === 'tagged') skip = 'already_tagged';
    if (skip) {
      slots.push(skipRow({ itemId: doc.id, title, manualTags, skip }));
      continue;
    }
    candidates.push({ candidate: { itemId: doc.id, title, canonicalId, manualTags }, row: slots.length });
    slots.push(undefined);
  }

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

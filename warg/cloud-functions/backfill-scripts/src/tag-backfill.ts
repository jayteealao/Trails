import type { Firestore } from 'firebase-admin/firestore';
import {
  buildTagDescription,
  undescribedApprovedEntries,
  type DescriptionDeps,
} from '@warg/user-triggers/dist/shared/tagging/description.js';

import { runPool, type PoolOptions } from './tag-backfill-pool.js';
import { descriptionRow, type DescriptionRow } from './tag-backfill-report.js';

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

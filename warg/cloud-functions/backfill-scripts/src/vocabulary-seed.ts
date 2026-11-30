import { resolve } from 'node:path';
import process from 'node:process';

import type { Firestore } from 'firebase-admin/firestore';
import { seedVocabulary } from '@warg/user-triggers/dist/shared/tagging/vocabulary-seed.js';
import type { VocabularySeedResult } from '@warg/user-triggers/dist/shared/tagging/vocabulary-seed.js';

import { assertTargetEnv, getDb, isMain, parseArgs, requireProjectId } from './firebase.js';
import type { CliArgs } from './firebase.js';
import { userLabel, utcStamp, writeJsonReport } from './report.js';

/**
 * Seeds one reader's tag vocabulary from the tags on their articles: an
 * approved entry for each applied tag name that has none. A tagging run scores
 * only vocabulary names, so run this once per reader before tagging is turned
 * on. Dry run by default; `--apply` creates the entries and never changes an
 * existing one.
 *
 *   pnpm --filter @warg/backfill-scripts seed-vocabulary --user <uid> [--apply] [--limit N] [--yes] [--report <path>]
 *
 * The report file (under the gitignored tmp/ by default) lists the tag names
 * and stays on the operator machine; the stdout line carries counts only and
 * names the reader by a label, never by the uid.
 */

export interface SeedArgs extends CliArgs {
  readonly reportPath: string;
}

/** The seed's flags: the shared `--user`, `--apply`, `--limit`, `--yes`, plus `--report <path>`. */
export function parseSeedArgs(argv: readonly string[], now: Date = new Date()): SeedArgs {
  const rest = [...argv];
  let reportPath = resolve(process.cwd(), 'tmp', `vocabulary-seed-${utcStamp(now)}.json`);
  const at = rest.indexOf('--report');
  if (at !== -1) {
    const value = rest[at + 1];
    if (value === undefined || value.startsWith('--')) throw new Error('--report needs a path');
    reportPath = resolve(process.cwd(), value);
    rest.splice(at, 2);
  }
  return { ...parseArgs(rest), reportPath };
}

export interface SeedReport {
  mode: VocabularySeedResult['mode'];
  /** The reader, as a label of their uid. */
  user: string;
  at: string;
  result: VocabularySeedResult;
}

/** Runs the seed for `args.user` and writes the report file. */
export async function runVocabularySeed(
  db: Firestore,
  args: SeedArgs,
  options: { nowMs?: () => number } = {},
): Promise<VocabularySeedResult> {
  const nowMs = options.nowMs ?? Date.now;
  const limit = Number.isFinite(args.limit) ? args.limit : undefined;
  const result = await seedVocabulary(db, args.user, { apply: args.apply, limit, nowMs });
  const report: SeedReport = {
    mode: result.mode,
    user: userLabel(args.user),
    at: new Date(nowMs()).toISOString(),
    result,
  };
  await writeJsonReport(args.reportPath, report);
  return result;
}

/** The counts of a run, for the stdout line. */
function counts(result: VocabularySeedResult) {
  return {
    articles_scanned: result.articlesScanned,
    articles_deleted: result.articlesDeleted,
    distinct_names: result.distinctNames,
    would_create: result.wouldCreate.length,
    created: result.created.length,
    kept_approved: result.kept.approved,
    kept_pending: result.kept.pending,
    kept_other: result.kept.other,
    unusable: result.unusable,
    tombstone_only: result.tombstoneOnly,
    suggested_only: result.suggestedOnly,
  };
}

async function main(): Promise<void> {
  let args: SeedArgs;
  let projectId: string;
  try {
    args = parseSeedArgs(process.argv.slice(2));
    projectId = requireProjectId();
  } catch (error) {
    console.error(`[seed-vocabulary] ${error instanceof Error ? error.message : String(error)}`);
    process.exit(2);
  }

  const mode = args.apply ? 'APPLY' : 'dry-run';
  console.log(`[seed-vocabulary] mode=${mode} project=${projectId} user=${userLabel(args.user)}`);
  console.log(
    '[seed-vocabulary] while tagging is on, each created entry gets a description from the description trigger (one Gemini call per entry)',
  );
  await assertTargetEnv(args.yes);

  const result = await runVocabularySeed(getDb(), args);
  console.log(
    JSON.stringify({ event: 'tag_vocabulary_seed_report', mode: result.mode, user: userLabel(args.user), ...counts(result) }),
  );
  console.log(`[seed-vocabulary] report: ${args.reportPath}`);
  if (!args.apply) console.log('[seed-vocabulary] dry run: review the report, then run again with --apply');
}

if (isMain(import.meta.url)) {
  main().catch((error: unknown) => {
    console.error(error);
    process.exit(1);
  });
}

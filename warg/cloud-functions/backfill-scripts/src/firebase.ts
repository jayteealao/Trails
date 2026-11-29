import process from 'node:process';
import { pathToFileURL } from 'node:url';

import { getApps, initializeApp } from 'firebase-admin/app';
import { getFirestore } from 'firebase-admin/firestore';
import type { Firestore } from 'firebase-admin/firestore';

/**
 * The Firebase project these scripts target, from `BACKFILL_PROJECT_ID`. There
 * is no default and no fallback to the ambient gcloud or ADC project: a run
 * without it refuses to start and names the variable.
 */
export function requireProjectId(): string {
  const projectId = process.env['BACKFILL_PROJECT_ID'];
  if (!projectId) {
    throw new Error('set BACKFILL_PROJECT_ID to the Firebase project to target; refusing to guess the project');
  }
  return projectId;
}

/** Abort window before any write/delete against production. */
const PROD_ABORT_MS = 5_000;

export interface CliArgs {
  readonly user: string;
  readonly apply: boolean;
  readonly limit: number;
  readonly yes: boolean;
}

function readFlagValue(argv: readonly string[], flag: string): string | undefined {
  const idx = argv.indexOf(flag);
  if (idx === -1) return undefined;
  return argv[idx + 1];
}

/**
 * Parse the shared CLI surface. Dry-run is the default; `--apply` opts into
 * writes/deletes. `--user` overrides the target uid; `--limit` caps the article
 * scan; `--yes` skips the production abort window.
 */
export function parseArgs(argv: readonly string[] = process.argv.slice(2)): CliArgs {
  const apply = argv.includes('--apply');
  const yes = argv.includes('--yes');
  const userFlag = readFlagValue(argv, '--user');
  const user = userFlag ?? process.env['BACKFILL_USER_ID'];
  if (!user) {
    throw new Error('set --user or BACKFILL_USER_ID; refusing to guess the target user');
  }

  let limit = Number.POSITIVE_INFINITY;
  const limitRaw = readFlagValue(argv, '--limit');
  if (limitRaw !== undefined) {
    const parsed = Number(limitRaw);
    if (!Number.isFinite(parsed) || parsed <= 0) {
      throw new Error(`--limit must be a positive number, got "${limitRaw}"`);
    }
    limit = Math.floor(parsed);
  }

  return { user, apply, limit, yes };
}

/** Lazily initialize the Admin SDK (ADC, or the emulator when
 * `FIRESTORE_EMULATOR_HOST` is set) and return Firestore. Kept lazy so importing
 * a CLI module for its exported logic never touches credentials. */
export function getDb(): Firestore {
  if (getApps().length === 0) {
    // Pin the project from BACKFILL_PROJECT_ID on every path, so the script can
    // never silently target whatever project ambient ADC resolves to.
    // FIRESTORE_EMULATOR_HOST still routes the SDK to the emulator.
    initializeApp({ projectId: requireProjectId() });
  }
  return getFirestore();
}

function sleep(ms: number): Promise<void> {
  return new Promise((resolve) => setTimeout(resolve, ms));
}

/**
 * Make the write target explicit before any destructive operation. It refuses
 * to start without `BACKFILL_PROJECT_ID`. When the emulator host is set we
 * proceed immediately; against a real project we warn and wait a short abort
 * window (skippable with `--yes`).
 */
export async function assertTargetEnv(skipWait = false): Promise<void> {
  const projectId = requireProjectId();
  const emulator = process.env['FIRESTORE_EMULATOR_HOST'];
  if (emulator) {
    console.log(`[backfill-scripts] targeting EMULATOR ${emulator}`);
    return;
  }

  console.warn(
    `[backfill-scripts] targeting PRODUCTION ${projectId} — press Ctrl-C now to abort.`,
  );
  if (skipWait) return;

  for (let remaining = PROD_ABORT_MS / 1_000; remaining > 0; remaining -= 1) {
    process.stderr.write(`  continuing in ${remaining}s...\r`);
    await sleep(1_000);
  }
  process.stderr.write('\n');
}

/** True when `moduleUrl` is the entrypoint Node was invoked with. Lets a CLI
 * file export its logic for tests yet still run `main()` when executed directly. */
export function isMain(moduleUrl: string): boolean {
  const entry = process.argv[1];
  if (!entry) return false;
  return moduleUrl === pathToFileURL(entry).href;
}

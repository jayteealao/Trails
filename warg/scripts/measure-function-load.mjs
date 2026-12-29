// Times how long a built cloud function bundle takes to load, as a local
// stand-in for its cold start.
//
//   node scripts/measure-function-load.mjs <functionDir>... [--runs N]
//        [--ready <dirName>] [--expect-lazy <dirName>=<pkg>,<pkg>]
//
// Build each folder first (`pnpm run build:deploy`). Each run is a fresh Node
// process that times `await import(<functionDir>/dist-deploy/index.js)`; the
// first 3 runs warm the disk cache and are discarded. One JSON line per
// function gives the median, p95, min and max in milliseconds, the runs, the
// Node version and the bundle's static external imports.
//
// --ready <dirName> also times, for that function, the load plus the imports a
//   first request makes (firebase-admin/auth and @google-cloud/storage) in the
//   same process, so the cost moved from start-up to the first request shows.
// --expect-lazy <dirName>=<pkg>,... exits 1 when a named package is a static
//   import of that function's bundle, that is, when it loads at start-up.
import { spawnSync } from 'node:child_process';
import { existsSync, readFileSync } from 'node:fs';
import { basename, dirname, join, resolve } from 'node:path';
import { pathToFileURL } from 'node:url';

const WARM_UPS = 3;
const FIRST_REQUEST_IMPORTS = ['firebase-admin/auth', '@google-cloud/storage'];

/** The value at quantile p (0..1) of an ascending list, nearest-rank. */
export function quantile(sorted, p) {
  if (sorted.length === 0) throw new Error('quantile of an empty list');
  const rank = Math.ceil(p * sorted.length) - 1;
  return sorted[Math.min(sorted.length - 1, Math.max(0, rank))];
}

/** The modules a bundle imports at load: each top-level static `import ... from` or bare `import`. */
export function staticImports(source) {
  const found = new Set();
  const pattern = /^import\s*(?:[\w$*{}\s,]+?\s*from\s*)?["']([^"']+)["']/gm;
  for (const match of source.matchAll(pattern)) found.add(match[1]);
  return [...found].sort();
}

function parseArgs(argv) {
  const options = { dirs: [], runs: 21, ready: new Set(), expectLazy: new Map() };
  for (let i = 0; i < argv.length; i += 1) {
    const arg = argv[i];
    const value = () => {
      const next = argv[(i += 1)];
      if (next === undefined) throw new Error(`${arg} needs a value`);
      return next;
    };
    if (arg === '--runs') {
      options.runs = Number(value());
      if (!Number.isInteger(options.runs) || options.runs < 1) throw new Error('--runs must be a positive integer');
    } else if (arg === '--ready') {
      options.ready.add(value());
    } else if (arg === '--expect-lazy') {
      const [name, list] = value().split('=');
      if (!name || !list) throw new Error('--expect-lazy takes <dirName>=<pkg>,<pkg>');
      options.expectLazy.set(name, list.split(',').filter(Boolean));
    } else if (arg.startsWith('--')) {
      throw new Error(`unknown option ${arg}`);
    } else {
      options.dirs.push(arg);
    }
  }
  if (options.dirs.length === 0) throw new Error('name at least one function folder');
  return options;
}

/** Milliseconds of one fresh process that imports the bundle, then `extra`. */
function timeOnce(bundleUrl, cwd, extra) {
  const imports = [bundleUrl, ...extra].map((s) => `await import(${JSON.stringify(s)});`).join('');
  const child = `const t=performance.now();${imports}process.stderr.write('\\n'+String(performance.now()-t));process.exit(0)`;
  const run = spawnSync(process.execPath, ['--input-type=module', '-e', child], {
    cwd,
    encoding: 'utf8',
    stdio: ['ignore', 'ignore', 'pipe'],
  });
  if (run.status !== 0) throw new Error(`loading ${bundleUrl} failed:\n${run.stderr}`);
  const ms = Number(run.stderr.trim().split('\n').pop());
  if (!Number.isFinite(ms)) throw new Error(`no timing from ${bundleUrl}:\n${run.stderr}`);
  return ms;
}

function summarise(bundleUrl, cwd, runs, extra = []) {
  const ms = [];
  for (let i = 0; i < runs + WARM_UPS; i += 1) {
    const value = timeOnce(bundleUrl, cwd, extra);
    if (i >= WARM_UPS) ms.push(value);
  }
  ms.sort((a, b) => a - b);
  const round = (n) => Math.round(n * 10) / 10;
  return {
    median: round(quantile(ms, 0.5)),
    p95: round(quantile(ms, 0.95)),
    min: round(ms[0]),
    max: round(ms[ms.length - 1]),
  };
}

function main(argv) {
  const options = parseArgs(argv);
  let lazyViolations = 0;
  for (const dir of options.dirs) {
    const name = basename(resolve(dir));
    const bundle = join(resolve(dir), 'dist-deploy', 'index.js');
    if (!existsSync(bundle)) throw new Error(`${bundle} is missing: run pnpm run build:deploy in ${dir}`);
    const imports = staticImports(readFileSync(bundle, 'utf8'));
    const url = pathToFileURL(bundle).href;
    const cwd = dirname(bundle);
    const line = { function: name, ...summarise(url, cwd, options.runs), runs: options.runs, node: process.version, staticImports: imports };
    if (options.ready.has(name)) line.ready = summarise(url, cwd, options.runs, FIRST_REQUEST_IMPORTS);
    const eager = (options.expectLazy.get(name) ?? []).filter((pkg) => imports.includes(pkg));
    if (eager.length > 0) {
      line.eagerImports = eager;
      lazyViolations += 1;
    }
    console.log(JSON.stringify(line));
  }
  for (const name of options.expectLazy.keys()) {
    if (!options.dirs.some((dir) => basename(resolve(dir)) === name)) throw new Error(`--expect-lazy names ${name}, which was not measured`);
  }
  if (lazyViolations > 0) {
    console.error('measure-function-load: a package expected to load lazily is a static import (see eagerImports)');
    process.exit(1);
  }
}

if (process.argv[1] && import.meta.url === pathToFileURL(resolve(process.argv[1])).href) {
  try {
    main(process.argv.slice(2));
  } catch (err) {
    console.error(`measure-function-load: ${err.message}`);
    process.exit(1);
  }
}

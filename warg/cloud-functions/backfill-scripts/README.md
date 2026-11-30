# @warg/backfill-scripts

Operator-run Admin-SDK maintenance CLIs for the shared articles, their links
and the markers that open them. The Admin SDK bypasses Firestore security
rules, so these run as a trusted operator (via ADC), never as the app.

Seven scripts. Three are per-user (`marker-backfill`, `coverage-gate`,
`debug-logs-cleanup`) and share a small pure core (`keys` / `coverage` /
`classify`); two run over the whole project (`merge-pass-a`,
`rederive-pass-b`); and two tag a reader's library (`seed-vocabulary`,
`tag-backfill`):

| Script | What it does | Destructive? |
| ------ | ------------ | ------------ |
| `marker-backfill` | **Legacy.** Writes a `users/{uid}/articleMarkers/{key}` doc for every key of every one of the user's articles under the old key model (`itemId`, plus `resolvedId` when present and distinct). Writes **only missing** keys; preserves any existing marker's `source`/`createdAt`. The current marker key is the server-written `canonicalId` ([`shared-types/MarkerSchema.md`](../../../shared-types/MarkerSchema.md)), and `rederive-pass-b` is the current producer. | No — never deletes. |
| `coverage-gate` | **Legacy.** Asserts a marker exists for every key of the old key model. Prints the headline counts and exits non-zero on any gap. It authorized the read-rule flip, which is already live. | No — read-only. |
| `debug-logs-cleanup` | Deletes the legacy flat `debug_logs/{id}` docs left unreadable after the uid-scoped `debug_logs/{uid}/sessions/*` migration. Classifies by field shape **and** the absence of a `sessions` subcollection. | Yes — only on `--apply`, only on `legacy-flat` docs. |
| `merge-pass-a` | Merges shared articles that hold the same normalized URL: the oldest wins, takes the finished archives it lacks, and every user link moves to it; the others stay as stubs with `mergedInto`. Writes `normalizedUrl` on every shared article. Project-wide; takes no `--user`. See [Duplicate merge](#duplicate-merge). | No — never deletes. |
| `rederive-pass-b` | Re-derives the link (`canonicalId`) and the server marker of every non-deleted user article from its URL, with the save trigger's rule; creates a missing shared article through the trigger's link function. Skips deleted user articles. Project-wide; takes no `--user`. See [Link re-derive](#link-re-derive). | Deletes only markers no own URL derives, on `--apply`. |
| `seed-vocabulary` | Creates an approved entry in the reader's tag vocabulary (`users/{uid}/tagVocabulary/{name}`) for each tag name applied on one of their live articles that has none, so tagging runs score the reader's own tags. Never changes an existing entry. Per user. See [Vocabulary seed](#vocabulary-seed). | No — creates only, on `--apply`. |
| `tag-backfill` (`tag`) | Tags one reader's existing articles with the tagging run of a new save: builds the missing tag descriptions, then scores each article against the reader's vocabulary with Jev and proposes a new tag with Gemini when none fits. Dry run by default; the report lists what each article would get and what the run would cost. Per user. See [Tag backfill](#tag-backfill). | No — writes tag docs, pending entries and descriptions only, on `--apply`; never deletes, never writes a removed tag again. |

## Duplicate merge

`merge-pass-a` runs over the whole project, so it takes no `--user`. Its flags
are `--apply` (real run; omitted = dry run), `--yes`, `--report <path>` (default
`tmp/merge-pass-a-<UTC time>.json`, ignored by git) and `--page-size <n>`. The
report names users only by a short hash. The how-to, with what to check in the
report, is in [Merging duplicate shared articles](../../README.md#merging-duplicate-shared-articles).

## Link re-derive

`rederive-pass-b` also runs over the whole project and takes no `--user`. Run it
only after the duplicate merge: `--apply` refuses with exit code 2 until the
merge has finished. Its flags are `--apply` (real run; omitted = dry run),
`--yes`, `--report <path>` (default `tmp/rederive-pass-b-<UTC time>.json`,
ignored by git) and `--page-size <n>`. Exit code 1 means some writes met a
document that changed while it ran; run it again. When `--apply` creates a
shared article, it starts the archive of that article, so it needs
`GATEWAY_URL`, `PUBLIC_API_KEY`, `CF_ACCESS_CLIENT_ID` and
`CF_ACCESS_CLIENT_SECRET` in the environment. The how-to, with what to check
in the report, is in [Re-deriving article links](../../README.md#re-deriving-article-links-after-the-merge).

## Vocabulary seed

A tagging run scores only the names in the reader's tag vocabulary, and tags
the reader added before the vocabulary existed are not in it. `seed-vocabulary`
fills it from the tags already on the reader's articles. Run it once per reader
before turning tagging on (`TAGGING_ENABLED=true`); after that, the
`onArticleTagWritten` trigger adds each new tag the reader applies by hand.

```sh
pnpm --filter @warg/backfill-scripts build
export BACKFILL_PROJECT_ID=trails-e428e
pnpm --filter @warg/backfill-scripts seed-vocabulary --user <uid>          # dry run: read the report
pnpm --filter @warg/backfill-scripts seed-vocabulary --user <uid> --apply  # create the entries
```

- Flags: `--user <uid>` (required, or `BACKFILL_USER_ID`), `--apply` (create
  the entries; omitted = dry run, which writes nothing), `--limit <n>` (read at
  most n articles, for a sample), `--yes` (skip the production abort window),
  `--report <path>` (default `tmp/vocabulary-seed-<UTC time>.json`, ignored by
  git).
- Which names: every tag applied on a live article, by its exact name (a tag
  doc with no `state` counts as applied). A tag that is only suggested, or only
  removed or dismissed, gets no entry; a name that cannot be a document id
  (blank, with a `/`, `.`, `..`, `__…__`, over 1500 bytes) is skipped and
  counted; deleted articles are not read.
- An existing entry is never written: a pending proposal stays pending and a
  description stays as it is. A second run creates nothing.
- The report holds the counts and the names it would create (or created), and
  names the reader only by a short hash. It stays on your machine. The stdout
  line `tag_vocabulary_seed_report` carries counts only.
- While tagging is on, each created entry gets its description from the
  description trigger: one Gemini call per entry. Seeding before tagging is on
  avoids that; the tagging backfill describes the entries later.
- Exit code 2 means the run refused to start (no user or no project).

## Tag backfill

The tagging triggers tag an article when it is saved or becomes readable, so
the articles a reader saved before tagging existed have no tags from it.
`tag-backfill` runs the same tagging run over one reader's library. Seed the
reader's vocabulary first (above): the run scores only vocabulary names.

The run calls both models, in a dry run too, so it needs both keys. Read them
from Secret Manager into the shell (never into a file that git sees), and take
the bars and models from the tagging functions' own env file:

```sh
pnpm --filter @warg/backfill-scripts build
cd cloud-functions/backfill-scripts
export BACKFILL_PROJECT_ID=trails-e428e
export TYPESAFE_API_KEY="$(gcloud secrets versions access latest --secret TYPESAFE_API_KEY --project trails-e428e)"
export GEMINI_API_KEY="$(gcloud secrets versions access latest --secret GEMINI_API_KEY --project trails-e428e)"
# 1. dry run on a sample: read the report, check the cost projection and the calibration
node --env-file=../user-triggers/.env dist/tag-backfill.js --user <uid> --limit 50
# 2. dry run of the whole library, then apply
node --env-file=../user-triggers/.env dist/tag-backfill.js --user <uid>
node --env-file=../user-triggers/.env dist/tag-backfill.js --user <uid> --apply
```

(Add `--env-file=.env` before the other one when you keep `BACKFILL_PROJECT_ID`
there. `pnpm --filter @warg/backfill-scripts tag ...` runs the same script with
the settings of the shell only.)

- Flags: `--user <uid>` (required, or `BACKFILL_USER_ID`), `--apply` (write;
  omitted = dry run, which makes the reads and model calls and writes nothing,
  not even the status docs), `--limit <n>` (read at most n articles; the report
  then projects the cost to the whole library), `--yes` (skip the production
  abort window, which a dry run also waits out, as it spends tokens),
  `--concurrency <n>` (articles at once, 1 to 8, default 2), `--page-size <n>`
  (articles read per page, default 250), `--report <path>` (default
  `tmp/tag-backfill-<UTC time>.json`, with the Markdown report beside it as
  `.md`; both ignored by git).
- Order: first a description for every approved entry that has none (a dry
  run keeps them in memory and scores with them), then the articles. With
  `--apply`, a description that fails stops the run before any article is
  tagged; an entry that no article carries gets none and the run goes on.
- Which articles: every article of the reader, except deleted ones, ones not
  linked to a shared article yet, and ones whose tagging status is already
  `tagged` (so a second run resumes where the first stopped and never tags an
  article twice). An article whose text is not readable yet is reported
  `skipped` / `no_readability_text`. The kill switch `TAGGING_ENABLED` does not
  apply: the operator run is the explicit act.
- Busy models: the model clients retry each request three times; when a run
  still fails because a model service is busy or down, every worker pauses
  (30 s, doubling to at most 10 min while it stays busy) and the article is
  tried again, up to four times in all. It then stays `failed` with the
  reason, and a later run picks it up.
- The report, per article: the reader's manual tags, the score and decision of
  each tag (applied, suggested, unchanged suggestion, tombstone respected, kept,
  below the bar), the writes it would make (or made), the Gemini proposal and
  its outcome, and the cost. Totals: outcomes and reasons, tags by origin
  (manual, auto, Gemini written / below the bar / duplicate / rejected), counts
  per tag, the calibration of the bars (where the scores of the reader's own
  tags fall against the suggest, apply and new-tag bars: a low share at the
  apply bar means the bar is too high for this reader), and the tokens and
  cost. The cost is an estimate at the rates named in
  `src/tag-backfill-report.ts`; a call whose reply carried no token count is
  counted at four characters per token. The report names titles and tags, so
  it stays on your machine; the stdout line `tagging_backfill_report` carries
  counts only, and both name the reader only by a short hash.
- To tune the bars, change them in `../user-triggers/.env`, dry-run again and
  compare the calibration; deploy the functions with the same values.
- Exit codes: 0 done; 1 some article stayed `failed` (run again later); 2 the
  run refused to start (no user, no project, a missing key, a bad flag or
  setting) or, with `--apply`, a description failed and no article was tagged.

## Preconditions

1. **`BACKFILL_PROJECT_ID`** names the Firebase project to target. It is
   required on every path, the emulator included: there is no default and no
   fallback to the gcloud or ADC project, and a run without it refuses to start
   and names the variable (`src/firebase.ts`, `requireProjectId()`).

2. **Application Default Credentials** with access to that project:

   ```sh
   gcloud auth application-default login
   ```

   `initializeApp()` gets the project from `BACKFILL_PROJECT_ID` and no
   credential argument, so it picks up ADC. Without it, the first Firestore
   call fails with an auth error (not a bug in these scripts).

   For a local run against the emulator, copy `.env.example` to `.env` and
   load it: `node --env-file=.env dist/<script>.js`.

3. **Node 22** and a built `dist/` (the scripts are plain compiled JS):

   ```sh
   pnpm --filter @warg/backfill-scripts build
   ```

## Prod vs. emulator targeting

Every write/delete script calls `assertTargetEnv()` before touching data:

- If `FIRESTORE_EMULATOR_HOST` is set, it logs `targeting EMULATOR <host>` and
  proceeds immediately.
- Otherwise it logs `targeting PRODUCTION <BACKFILL_PROJECT_ID>` and waits **5 seconds**
  (Ctrl-C to abort) before continuing. Pass `--yes` to skip the wait in a
  non-interactive context.

Never hardcode `FIRESTORE_EMULATOR_HOST`; set it in the environment when you
want the emulator.

## CLI flags

The three per-user scripts (`marker-backfill`, `coverage-gate`,
`debug-logs-cleanup`) accept the flags below. `merge-pass-a` and
`rederive-pass-b` take no `--user` and no `--limit`; their flags are listed in
their own sections above.

- `--user <uid>` — target user (**required** — no default). Pass the uid
  explicitly, or export `BACKFILL_USER_ID=<uid>` in the environment. Omitting
  both causes the script to exit with a clear error.
- `--apply` — perform writes/deletes. **Omitted = dry-run** (the default): the
  script reports exact counts and a sample of affected keys/ids without
  changing anything.
- `--limit <n>` — cap the number of articles scanned (backfill / gate), for a
  quick sample run.

## Dry-run-first workflow

```sh
# 0. build
pnpm --filter @warg/backfill-scripts build

# Set the target uid (or pass --user <uid> to each command below)
export BACKFILL_USER_ID=<your-uid>

# 1. backfill — review counts first, then apply
node dist/marker-backfill.js                 # dry-run: prints wouldWrite / alreadyPresent
node dist/marker-backfill.js --apply         # writes only the missing markers

# 2. gate — must exit 0 before the read-rule flip is deployed
node dist/coverage-gate.js                   # exits 0 when covered, 1 on any gap
                                             # (--limit is rejected by the gate)

# 3. cleanup — review, then apply, then confirm 0 remain
node dist/debug-logs-cleanup.js              # dry-run: legacy-flat count + sample ids
node dist/debug-logs-cleanup.js --apply      # recursiveDelete each legacy-flat doc
node dist/debug-logs-cleanup.js              # dry-run again: expect 0
```

## Deploy ordering (important)

Merging `firebase/**` deploys nothing: the rules deploy only through the Warg
deploy script, `pnpm run deploy -- --functions-only --with-rules` (or
`--rules-only`) from `warg/`; see [`firebase/README.md`](../../../firebase/README.md#deploying).
The tightened `articles` read rule is already live. A rules change that relies on
the server-owned link (`canonicalId`) or its marker must deploy after
`rederive-pass-b --apply` has written them for existing articles; the scripts
here are safe to run at any time. The same holds for the `dashboardApi` reads,
which follow `canonicalId`: they ship only after a production `rederive-pass-b`
dry run reports `linkAdds=0 linkChanges=0 linkClears=0 errors=0`. The deploy
script checks this: it reads the newest `tmp/rederive-pass-b-*.json` report of
this package and holds `dashboard-api` back until that report is clean
(`warg/README.md`, Link check).

## Tests

```sh
# pure unit tests (no emulator, CI-safe) — key derivation, coverage, classifier
pnpm --filter @warg/backfill-scripts test

# emulator integration tests (local / on-demand) — real writes, gate exit codes,
# cleanup targeting. Boots the Firestore emulator on the shared port (8080).
firebase emulators:exec --only firestore --project=demo-trails \
  --config=../../../firebase/firebase.json \
  'pnpm --filter @warg/backfill-scripts test:integration'
```

The integration suite defaults `FIRESTORE_EMULATOR_HOST` to `127.0.0.1:8080`
when unset, so it also runs against an already-running emulator with no extra
environment setup.

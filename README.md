# Trails monorepo

Two stacks that together form the Trails read-it-later app:

| Directory | Stack | Purpose |
| --- | --- | --- |
| [`android/`](./android/) | Kotlin + Jetpack Compose, Gradle 9.3.1 (AGP 9.1.1) | Android client — saves URLs from the share sheet, stores articles in Room, syncs via Firestore. **Search** returns sanitized FTS results (special characters and operators are handled correctly before reaching the database). **Restore** streams articles page-by-page with constant memory — large libraries no longer risk OOM. |
| [`warg/`](./warg/) | TypeScript + Cloudflare Workers, pnpm workspace | URL-to-archive pipeline — multi-renderer extraction (SingleFile, Readability, Monolith, Puppeteer), persists artifacts to GCS and metadata to Firestore. |
| [`firebase/`](./firebase/) | Firebase config | `firestore.rules`, `storage.rules`, project alias. Cross-stack source of truth. |
| [`shared-types/`](./shared-types/) | Markdown + Node | Canonical schemas + CI drift check between client and backend. |

## How the stacks connect

- Both write to the **same Firebase project** (`trails-e428e`).
- When the user saves a URL, the Trails app writes it to Firestore at `users/{uid}/articles/{itemId}`. The app never calls Warg directly.
- The `onUserArticleSave` Cloud Function ([`warg/cloud-functions/user-triggers/src/index.ts`](./warg/cloud-functions/user-triggers/src/index.ts)) fires on that create, links the user article to a shared article (its `canonicalId`) and calls the Warg gateway's `POST /begin`. The `retryArchive` callable in the same file starts a retry the same way.
- Warg writes archive metadata + artifact pointers into the shared article `articles/{canonicalId}` in Firestore.
- Trails reads back via `fetchWargMetadata()` — the contract is enforced by [`shared-types/WargMetadata.md`](./shared-types/WargMetadata.md).

```
[ Android share sheet ]
        │ URL
        ▼
[ android/ Trails app ]
        │ writes users/{uid}/articles/{itemId}
        │ (and later reads the archive metadata + artifacts back)
        ▼
[ Firebase project trails-e428e ]  ◀── writes articles/{canonicalId} ──┐
        │ onCreate                                                     │
        ▼                                                              │
[ warg/ onUserArticleSave (user-triggers) ]                            │
        │ POST /begin                                                  │
        ▼                                                              │
[ warg/ gateway ] ──▶ [ warg/ workflow → renderers → GCS ] ────────────┘

[ firebase/ firestore.rules + storage.rules ] ── rules apply to the Firebase project
```

## Quick start

On Windows, see [Developing on Windows](./docs/runbooks/windows-dev.md) for the shell, Gradle wrapper, pnpm/cf, search and emulator setup.

Android:
```sh
cd android
cp local.properties.example local.properties   # then fill in signing keys
./gradlew assembleDebug
```

Warg:
```sh
cd warg
pnpm install
pnpm -r run typecheck
pnpm --filter gateway dev
```

Firebase rules:
```sh
cd firebase
firebase deploy --only firestore:rules,storage
```

## CI

`.github/workflows/` runs path-filtered builds — a PR touching only `android/` won't trigger Warg's pipeline and vice versa.

- `pr-build-check.yml` — Android debug APK on PRs touching `android/` / `firebase/` / `shared-types/`
- `release-on-tag.yml` — Android release build + GitHub Release on `v*` tags
- `manual-release.yml` — Android release build via workflow_dispatch
- `warg-ci.yml` — on PRs and main pushes touching `warg/` / `firebase/` / `shared-types/` / `.github/`: pnpm install, lint, typecheck, unit tests, the worker dry-run deploys, the worker-config, key and function-bundle checks, the deploy-script harness, the shared-types drift check, the workflow lint, and the Firestore-emulator integration suites (link triggers, merge and re-derive passes)
- `firebase-rules.yml` — Firestore and Storage rules tests on the emulators, on PRs and main pushes touching `firebase/`. It deploys nothing: the rules deploy only through `warg/scripts/deploy.sh` (`--with-rules` or `--rules-only`; see `firebase/README.md`)

## Git history

This repo merged two previously-separate repositories on 2026-05-16 using
`git subtree`. Tracing history across that boundary needs slightly
different commands than usual:

| Goal | Command |
| --- | --- |
| Files moved from old Trails root → `android/` | `git log --follow android/<path>` (rename detection works fine) |
| Files imported from old Warg repo → `warg/` | `git log <warg-side-parent> -- workers/<old-path>` |
| Full unified history graph | `git log --graph --oneline --all` |

The subtree merge commit (`5f2db83`) is the join point; everything before
it on the Warg side appears in the second parent.

## Authoring guidance

Claude / agent guidance:

- [`AGENTS.md`](./AGENTS.md) — repo-wide agent guidance (`CLAUDE.md` imports it)
- [`android/README.md`](./android/README.md) — Android build, test and conventions
- [`warg/CLAUDE.md`](./warg/CLAUDE.md) — TypeScript / Cloudflare Workers conventions

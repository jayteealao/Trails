/**
 * Cross-stack schema drift check.
 *
 * Verifies six contracts:
 *  1. The canonical metadata field names of `shared-types/WargMetadata.md`
 *     ("## Firestore field names (snake_case)") appear, as property keys
 *     (`name:` or `name?:`), in each metadata producer, checked and named on
 *     its own: the gcs worker metadata builder (warg/workers/gcs/src/metadata.ts),
 *     the gcs worker finalize request (warg/workers/gcs/src/types.ts), the
 *     archive gateway finalize request
 *     (warg/cloud-functions/archive-gateway/src/types.ts) and the article
 *     writer's stored metadata (warg/packages/article-writer/src/shared-article.ts);
 *     and, as string
 *     literal map keys, in the Trails consumer (ArchiveService.kt). A field a
 *     file does not carry on purpose is a row of "## Accepted differences" in
 *     the same doc, with a reason; a row with no reason, an unknown field or
 *     file, or a field the file now has, fails the check.
 *  2. The marker contract in `shared-types/MarkerSchema.md`
 *     (users/{uid}/articleMarkers/{key}) — its collection name and the field
 *     names of its "Firestore field names" table appear as whole tokens in
 *     every server marker producer (the Warg backfill key module and the
 *     user-article trigger's link module).
 *  3. The server-owned link contract — the app is not a marker producer
 *     (no `articleMarkers` token in its backup or archive code), never carries
 *     a `canonicalId` token in its backup or its Article model, and reads the
 *     "canonicalId" string key in ArchiveService.kt; the doc's "Server-owned
 *     link fields" table lists it.
 *  4. The user article the app writes (users/{uid}/articles/{id}) — every
 *     field of "## User article fields read by the server" in
 *     `shared-types/WargMetadata.md` is a whole string literal in the app's
 *     user-article wire type (UserArticleWire.kt), which also carries no
 *     `canonicalId` and no `articleMarkers` token, and each file of its
 *     "Read by" column exists and names its field as a whole token. An absent
 *     or empty section fails the check.
 *  5. The archive kinds — every row of "## Archive kinds" in
 *     `shared-types/WargMetadata.md`: its archive key is a whole string
 *     literal in the archive gateway kind map, the article writer archive keys,
 *     the dashboard signed-URL keys and, when its App column is `yes`, the app
 *     archive types (ArchiveType.kt); its artifact kind is a whole string
 *     literal in the shared artifact kinds and the archive gateway kind map.
 *     Every `'kind': 'key'` pair of the gateway's `KIND_TO_ARCHIVE_KEY` must be
 *     a row. An absent or empty section fails the check. The persist order the
 *     section states is proved by the workflow tests, not here.
 *  6. The tag contract in `shared-types/TagSchema.md` (the tag docs, the tag
 *     vocabulary and the tagging status): every field of its three field
 *     tables is a property key in the Warg contract module
 *     (warg/packages/shared/src/tag-contract.ts) and a whole string literal in
 *     the app wire names (TagWire.kt); every value of "## Values" and every
 *     name of "## Paths" is a whole string literal in both. The rules
 *     (firebase/firestore.rules) name every tag doc, legacy and vocabulary
 *     field, every tag and vocabulary state and `manual` as string literals,
 *     and the tags, tagVocabulary and tagging collections as whole tokens. An
 *     absent or empty section fails the check and names it.
 *
 * Every match is of a whole name: a field never counts as present inside a
 * longer word (`title` in `subtitle`). It is still a text check, not a parser:
 * it won't catch deeper semantic drift (type changes, nullability mismatches).
 *
 * Run from monorepo root:
 *   node --experimental-strip-types shared-types/check-drift.ts
 * or against another tree with the same layout (the fixture test does this):
 *   node --experimental-strip-types shared-types/check-drift.ts --root <dir>
 *
 * Exit codes:
 *   0  — every contract holds
 *   1  — drift detected (missing fields or canonical doc unparseable)
 */

import { existsSync, readFileSync } from 'node:fs';
import { resolve, dirname } from 'node:path';
import { fileURLToPath } from 'node:url';
import process from 'node:process';

const here = dirname(fileURLToPath(import.meta.url));

// The tree to check: the repo by default, or `--root <dir>` (resolved against
// the working directory), so a fixture tree with the same layout can be checked.
function parseRoot(argv: readonly string[]): string {
  const at = argv.indexOf('--root');
  if (at < 0) return resolve(here, '..');
  const value = argv[at + 1];
  if (value === undefined || value.startsWith('--')) {
    console.error('[drift] usage: check-drift.ts [--root <dir>]');
    process.exit(1);
  }
  return resolve(process.cwd(), value);
}

const repoRoot = parseRoot(process.argv.slice(2));

// Every path below is relative to the checked tree; messages print it as is.
const CANONICAL_DOC = 'shared-types/WargMetadata.md';
// The metadata producers, each checked and named on its own: the gcs worker
// builds the map and types the finalize request; the archive gateway receives
// that request; the article writer types the metadata it stores on the
// article document.
const METADATA_PRODUCERS: readonly { path: string; role: string }[] = [
  { path: 'warg/workers/gcs/src/metadata.ts', role: 'gcs worker metadata builder' },
  { path: 'warg/workers/gcs/src/types.ts', role: 'gcs worker finalize request' },
  {
    path: 'warg/cloud-functions/archive-gateway/src/types.ts',
    role: 'archive gateway finalize request',
  },
  {
    path: 'warg/packages/article-writer/src/shared-article.ts',
    role: 'article writer stored metadata',
  },
];
const TRAILS_SOURCE =
  'android/app/src/main/java/com/jayteealao/trails/data/archive/ArchiveService.kt';

// Marker contract: users/{uid}/articleMarkers/{key} — see MarkerSchema.md.
const MARKER_DOC = 'shared-types/MarkerSchema.md';
const MARKER_COLLECTION = 'articleMarkers';
const CANONICAL_ID_FIELD = 'canonicalId';
// Server marker producer: the Warg Admin-SDK backfill. Its pure key module is
// the source of truth for the collection name + field body it writes.
const WARG_MARKER_BACKFILL = 'warg/cloud-functions/backfill-scripts/src/keys.ts';
// Server marker producer: the Warg user-article trigger, which writes the
// marker in the same transaction as canonicalId.
const WARG_MARKER_TRIGGER = 'warg/cloud-functions/user-triggers/src/link.ts';
// The app's backup writer and its Article model: neither may write markers or
// carry the server-owned canonicalId.
const TRAILS_BACKUP_WRITER =
  'android/app/src/main/java/com/jayteealao/trails/services/firestore/FirestoreBackupService.kt';
const TRAILS_ARTICLE_MODEL =
  'android/app/src/main/java/com/jayteealao/trails/data/local/database/Article.kt';
// The app file where the backup writes and the restore reads the stored names
// of the user article.
const TRAILS_USER_ARTICLE_WIRE =
  'android/app/src/main/java/com/jayteealao/trails/services/firestore/UserArticleWire.kt';

// Archive kinds: the lists that name each archive key or artifact kind.
const ARCHIVE_GATEWAY_TYPES = 'warg/cloud-functions/archive-gateway/src/types.ts';
const ARCHIVE_KEY_LISTS: readonly { path: string; role: string; appOnly: boolean }[] = [
  { path: ARCHIVE_GATEWAY_TYPES, role: 'archive gateway kind map', appOnly: false },
  { path: 'warg/packages/article-writer/src/fields.ts', role: 'article writer archive keys', appOnly: false },
  { path: 'warg/cloud-functions/dashboard-api/src/types.ts', role: 'dashboard signed-URL keys', appOnly: false },
  {
    path: 'android/app/src/main/java/com/jayteealao/trails/data/archive/ArchiveType.kt',
    role: 'app archive types',
    appOnly: true,
  },
];
const ARTIFACT_KIND_LISTS: readonly { path: string; role: string }[] = [
  { path: 'warg/packages/shared/src/types.ts', role: 'shared artifact kinds' },
  { path: ARCHIVE_GATEWAY_TYPES, role: 'archive gateway kind map' },
];

function readFile(relativePath: string): string {
  try {
    return readFileSync(resolve(repoRoot, relativePath), 'utf8');
  } catch (err) {
    console.error(`[drift] could not read ${relativePath}: ${(err as Error).message}`);
    process.exit(1);
  }
}

// Whole-name matchers. A name never matches inside a longer word: `title` is
// not found in `subtitle`, and `byline` is not found in `bylines`.
function escapeRegExp(name: string): string {
  return name.replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
}

// The name as a whole identifier token.
function hasToken(src: string, name: string): boolean {
  return new RegExp(`(?<![A-Za-z0-9_$])${escapeRegExp(name)}(?![A-Za-z0-9_$])`).test(src);
}

// The name as an object or type property key (`name:` or `name?:`), not as a
// member access such as `readability.name`.
function hasPropertyKey(src: string, name: string): boolean {
  return new RegExp(`(?<![A-Za-z0-9_$.])${escapeRegExp(name)}\\??\\s*:`).test(src);
}

// The name as a whole string literal (`"name"` or `'name'`), such as a map key.
function hasStringLiteral(src: string, name: string): boolean {
  return new RegExp(`(["'])${escapeRegExp(name)}\\1`).test(src);
}

const METADATA_FIELDS_HEADING = 'Firestore field names (snake_case)';
const ACCEPTED_DIFFERENCES_HEADING = 'Accepted differences';
const USER_ARTICLE_FIELDS_HEADING = 'User article fields read by the server';
const ARCHIVE_KINDS_HEADING = 'Archive kinds';

function extractCanonicalFields(md: string): string[] {
  // Pull names from the first table column of the metadata section only: lines
  // that look like "| `field_name` | ..." — backticks delimit the field name.
  // The other tables of the doc (the articles document fields) are not metadata.
  const fields: string[] = [];
  for (const line of sectionLines(md, METADATA_FIELDS_HEADING)) {
    const match = line.match(/^\|\s*`([a-z_][a-z0-9_]*)`\s*\|/);
    if (match) fields.push(match[1]);
  }
  if (fields.length === 0) {
    console.error(`[drift] no fields parsed from WargMetadata.md "## ${METADATA_FIELDS_HEADING}" — table format changed?`);
    process.exit(1);
  }
  return fields;
}

// Lines of one "## <heading>" section of a markdown doc, up to the next "## ".
function sectionLines(md: string, heading: string): string[] {
  const lines = md.split(/\r?\n/);
  const start = lines.findIndex((line) => line.trim() === `## ${heading}`);
  if (start < 0) return [];
  const rest = lines.slice(start + 1);
  const end = rest.findIndex((line) => line.startsWith('## '));
  return end < 0 ? rest : rest.slice(0, end);
}

// Field names of the first-column table rows in one section. Marker and link
// field names are camelCase (e.g. `createdAt`), so the parser allows uppercase
// letters — unlike the snake_case WargMetadata fields.
function extractSectionFields(md: string, heading: string): string[] {
  const fields: string[] = [];
  for (const line of sectionLines(md, heading)) {
    const match = line.match(/^\|\s*`([a-zA-Z_][a-zA-Z0-9_]*)`\s*\|/);
    if (match) fields.push(match[1]);
  }
  if (fields.length === 0) {
    console.error(`[drift] no fields parsed from MarkerSchema.md "## ${heading}" — table format changed?`);
    process.exit(1);
  }
  return fields;
}

interface AcceptedDifference {
  field: string;
  path: string;
  reason: string;
}

// Rows of "## Accepted differences": | `field` | `repo-relative path` | reason |.
// An absent section means no accepted difference.
function extractAcceptedDifferences(md: string): AcceptedDifference[] {
  const rows: AcceptedDifference[] = [];
  for (const line of sectionLines(md, ACCEPTED_DIFFERENCES_HEADING)) {
    const match = line.match(/^\|\s*`([^`]+)`\s*\|\s*`([^`]+)`\s*\|(.*)\|\s*$/);
    if (match) rows.push({ field: match[1], path: match[2], reason: match[3].trim() });
  }
  return rows;
}

// First-column field names of "## User article fields read by the server". An
// absent or empty section is drift: the app's wire names would go unchecked.
function extractUserArticleFields(md: string): string[] {
  const fields: string[] = [];
  for (const line of sectionLines(md, USER_ARTICLE_FIELDS_HEADING)) {
    const match = line.match(/^\|\s*`([a-zA-Z_][a-zA-Z0-9_]*)`\s*\|/);
    if (match) fields.push(match[1]);
  }
  if (fields.length === 0) {
    console.error(`[drift] no fields parsed from ${CANONICAL_DOC} "## ${USER_ARTICLE_FIELDS_HEADING}" — section missing or table format changed?`);
    process.exit(1);
  }
  return fields;
}

// The reader files of each row of "## User article fields read by the server":
// the backticked paths of its "Read by" column, relative to warg/cloud-functions
// or to warg/ (`packages/...`). A backticked name with no slash, such as a
// function name, is not a path.
function extractUserArticleReaders(md: string): { field: string; paths: string[] }[] {
  const rows: { field: string; paths: string[] }[] = [];
  for (const line of sectionLines(md, USER_ARTICLE_FIELDS_HEADING)) {
    const match = line.match(/^\|\s*`([a-zA-Z_][a-zA-Z0-9_]*)`\s*\|(.*)\|\s*$/);
    if (!match) continue;
    const paths = [...match[2].matchAll(/`([^`]+)`/g)].map((m) => m[1]).filter((p) => p.includes('/'));
    rows.push({ field: match[1], paths });
  }
  return rows;
}

interface ArchiveKind {
  key: string;
  kind: string;
  // The App column: `yes` when the app names the key, or `no: <reason>`.
  app: string;
}

// Rows of "## Archive kinds": | `key` | `kind` | path | text | order | app |.
// An absent or empty section is drift: the archive lists would go unchecked.
function extractArchiveKinds(md: string): ArchiveKind[] {
  const rows: ArchiveKind[] = [];
  for (const line of sectionLines(md, ARCHIVE_KINDS_HEADING)) {
    const match = line.match(/^\|\s*`([a-z_][a-z0-9_]*)`\s*\|\s*`([^`]+)`\s*\|(.*)\|\s*$/);
    if (!match) continue;
    const cells = match[3].split('|');
    rows.push({ key: match[1], kind: match[2], app: (cells[3] ?? '').trim() });
  }
  if (rows.length === 0) {
    console.error(`[drift] no archive kinds parsed from ${CANONICAL_DOC} "## ${ARCHIVE_KINDS_HEADING}" — section missing or table format changed?`);
    process.exit(1);
  }
  return rows;
}

// The `'kind': 'key'` pairs of the `KIND_TO_ARCHIVE_KEY = { ... }` literal, or
// undefined when the file has no such literal.
function extractKindToArchiveKey(src: string): { kind: string; key: string }[] | undefined {
  const literal = src.match(/KIND_TO_ARCHIVE_KEY\b[^=]*=\s*\{([^}]*)\}/);
  if (!literal) return undefined;
  return [...literal[1].matchAll(/['"]([^'"]+)['"]\s*:\s*['"]([^'"]+)['"]/g)].map((m) => ({ kind: m[1], key: m[2] }));
}

function readerPath(listed: string): string {
  return listed.startsWith('packages/') ? `warg/${listed}` : `warg/cloud-functions/${listed}`;
}

function extractMarkerFields(md: string): string[] {
  return extractSectionFields(md, 'Firestore field names');
}

function extractLinkFields(md: string): string[] {
  return extractSectionFields(md, 'Server-owned link fields');
}

function findMissing(
  src: string,
  names: readonly string[],
  has: (src: string, name: string) => boolean,
): string[] {
  return names.filter((name) => !has(src, name));
}

// Assert one marker producer names the collection and every field as whole
// tokens. Returns true if drift was detected for that producer.
function checkMarkerProducer(path: string, markerFields: readonly string[]): boolean {
  const src = readFile(path);
  let drift = false;

  if (!hasToken(src, MARKER_COLLECTION)) {
    console.error(
      `[drift] ${path} does not reference the marker collection "${MARKER_COLLECTION}".`,
    );
    drift = true;
  }

  const missing = findMissing(src, markerFields, hasToken);
  if (missing.length > 0) {
    console.error(`[drift] ${path} is missing marker field name(s): ${missing.join(', ')}`);
    drift = true;
  }

  return drift;
}

// Returns true if marker-contract drift was detected in any producer.
function checkMarkerContract(): boolean {
  const markerFields = extractMarkerFields(readFile(MARKER_DOC));
  console.log(`[drift] marker fields: ${markerFields.join(', ')}`);

  // Every server producer must agree on the path + field names.
  const backfillDrift = checkMarkerProducer(WARG_MARKER_BACKFILL, markerFields);
  const triggerDrift = checkMarkerProducer(WARG_MARKER_TRIGGER, markerFields);
  return backfillDrift || triggerDrift;
}

// Returns true if the app breaks the server-owned link contract: it must not
// write markers or carry canonicalId, and it must read canonicalId.
function checkTrailsLinkContract(): boolean {
  const linkFields = extractLinkFields(readFile(MARKER_DOC));
  console.log(`[drift] server-owned link fields: ${linkFields.join(', ')}`);

  const backupSrc = readFile(TRAILS_BACKUP_WRITER);
  const archiveSrc = readFile(TRAILS_SOURCE);
  const articleSrc = readFile(TRAILS_ARTICLE_MODEL);
  const wireSrc = readFile(TRAILS_USER_ARTICLE_WIRE);
  let drift = false;

  for (const [path, src] of [
    [TRAILS_BACKUP_WRITER, backupSrc],
    [TRAILS_SOURCE, archiveSrc],
    [TRAILS_USER_ARTICLE_WIRE, wireSrc],
  ] as const) {
    if (hasToken(src, MARKER_COLLECTION)) {
      console.error(`[drift] ${path} references "${MARKER_COLLECTION}"; the app must not write markers.`);
      drift = true;
    }
  }
  for (const [path, src] of [
    [TRAILS_BACKUP_WRITER, backupSrc],
    [TRAILS_ARTICLE_MODEL, articleSrc],
    [TRAILS_USER_ARTICLE_WIRE, wireSrc],
  ] as const) {
    if (hasToken(src, CANONICAL_ID_FIELD)) {
      console.error(`[drift] ${path} references "${CANONICAL_ID_FIELD}"; it is a server-owned field the app never stores or writes.`);
      drift = true;
    }
  }
  if (!hasStringLiteral(archiveSrc, CANONICAL_ID_FIELD)) {
    console.error(`[drift] ${TRAILS_SOURCE} does not read "${CANONICAL_ID_FIELD}".`);
    drift = true;
  }
  if (!linkFields.includes(CANONICAL_ID_FIELD)) {
    console.error(`[drift] ${MARKER_DOC} "## Server-owned link fields" does not list "${CANONICAL_ID_FIELD}".`);
    drift = true;
  }

  return drift;
}

// Returns true if the app's user-article wire type lacks a field the server reads.
function checkUserArticleWire(doc: string): boolean {
  const fields = extractUserArticleFields(doc);
  console.log(`[drift] user-article fields: ${fields.join(', ')}`);

  let drift = false;
  const missing = findMissing(readFile(TRAILS_USER_ARTICLE_WIRE), fields, hasStringLiteral);
  if (missing.length > 0) {
    console.error(
      `[drift] ${TRAILS_USER_ARTICLE_WIRE} (app user-article wire) is missing user-article field(s): ${missing.join(', ')}`,
    );
    drift = true;
  }

  // Each listed reader must exist and spell the field as a whole name, so a
  // reader that moves, goes away or stops naming the field fails the check.
  for (const row of extractUserArticleReaders(doc)) {
    for (const listed of row.paths) {
      const path = readerPath(listed);
      const where = `${CANONICAL_DOC} "## ${USER_ARTICLE_FIELDS_HEADING}" row \`${row.field}\``;
      if (!existsSync(resolve(repoRoot, path))) {
        console.error(`[drift] ${where} names ${listed}, but ${path} does not exist.`);
        drift = true;
      } else if (!hasToken(readFile(path), row.field)) {
        console.error(`[drift] ${where} names ${listed}, but ${path} does not name ${row.field}.`);
        drift = true;
      }
    }
  }
  return drift;
}

// Returns true if a list of archive keys or artifact kinds disagrees with
// "## Archive kinds".
function checkArchiveKinds(doc: string): boolean {
  const rows = extractArchiveKinds(doc);
  console.log(`[drift] archive keys: ${rows.map((row) => row.key).join(', ')}`);
  const section = `${CANONICAL_DOC} "## ${ARCHIVE_KINDS_HEADING}"`;
  let drift = false;

  for (const row of rows) {
    if (row.app !== 'yes' && !/^no:\s*\S/.test(row.app)) {
      console.error(`[drift] ${section} row \`${row.key}\` has App "${row.app}"; write yes, or no: <reason>.`);
      drift = true;
    }
  }

  for (const { path, role, appOnly } of ARCHIVE_KEY_LISTS) {
    const keys = rows.filter((row) => !appOnly || row.app === 'yes').map((row) => row.key);
    const missing = findMissing(readFile(path), keys, hasStringLiteral);
    if (missing.length > 0) {
      console.error(`[drift] ${path} (${role}) is missing archive key(s): ${missing.join(', ')}`);
      drift = true;
    }
  }
  for (const { path, role } of ARTIFACT_KIND_LISTS) {
    const missing = findMissing(readFile(path), rows.map((row) => row.kind), hasStringLiteral);
    if (missing.length > 0) {
      console.error(`[drift] ${path} (${role}) is missing artifact kind(s): ${missing.join(', ')}`);
      drift = true;
    }
  }

  // The gateway map writes Firestore: each of its pairs must be a row.
  const pairs = extractKindToArchiveKey(readFile(ARCHIVE_GATEWAY_TYPES));
  if (pairs === undefined) {
    console.error(`[drift] ${ARCHIVE_GATEWAY_TYPES} has no KIND_TO_ARCHIVE_KEY = { ... } literal to check.`);
    return true;
  }
  for (const pair of pairs) {
    if (!rows.some((row) => row.kind === pair.kind && row.key === pair.key)) {
      console.error(
        `[drift] ${ARCHIVE_GATEWAY_TYPES} maps '${pair.kind}' to archive key '${pair.key}', which is not a row of ${section}.`,
      );
      drift = true;
    }
  }
  return drift;
}

// Tag contract: the tag docs, the tag vocabulary and the tagging status — see
// TagSchema.md. Its readers: the Warg contract module, the app's wire names and
// the rules.
const TAG_DOC = 'shared-types/TagSchema.md';
const TAG_TS = 'warg/packages/shared/src/tag-contract.ts';
const TAG_KOTLIN = 'android/app/src/main/java/com/jayteealao/trails/services/firestore/TagWire.kt';
const RULES = 'firebase/firestore.rules';
const TAG_FIELD_HEADINGS = ['Tag doc fields', 'Tag vocabulary fields', 'Tagging status fields'] as const;
const TAG_LEGACY_HEADING = 'Legacy tag doc fields';
const TAG_PATHS_HEADING = 'Paths';
const TAG_VALUES_HEADING = 'Values';
// The groups of "## Values" (its Of column); each must have at least one value.
const TAG_VALUE_GROUPS = ['tag state', 'vocabulary state', 'origin', 'tagging status'] as const;
// The collections the rules must match as path segments.
const TAG_RULES_COLLECTIONS = ['tags', 'tagVocabulary', 'tagging'] as const;

// First-column names of one section of the tag doc, or undefined (after a
// message naming the section) when the section is absent or has no rows.
function tagSectionNames(md: string, heading: string): string[] | undefined {
  const names: string[] = [];
  for (const line of sectionLines(md, heading)) {
    const match = line.match(/^\|\s*`([a-zA-Z_][a-zA-Z0-9_]*)`\s*\|/);
    if (match) names.push(match[1]);
  }
  if (names.length === 0) {
    console.error(`[drift] no names parsed from ${TAG_DOC} "## ${heading}" — section missing or table format changed?`);
    return undefined;
  }
  return names;
}

// Rows of "## Values": | `value` | of | meaning |.
function tagValues(md: string): { value: string; of: string }[] {
  const rows: { value: string; of: string }[] = [];
  for (const line of sectionLines(md, TAG_VALUES_HEADING)) {
    const match = line.match(/^\|\s*`([a-zA-Z_][a-zA-Z0-9_]*)`\s*\|\s*([^|]*?)\s*\|/);
    if (match) rows.push({ value: match[1], of: match[2] });
  }
  return rows;
}

function reportTagMissing(path: string, role: string, kind: string, missing: readonly string[]): boolean {
  if (missing.length === 0) return false;
  console.error(`[drift] ${path} (${role}) is missing tag contract ${kind}(s): ${missing.join(', ')}`);
  return true;
}

// Returns true if a reader of the tag contract lacks one of its names, or if
// the doc's tables cannot be read.
function checkTagContract(): boolean {
  const doc = readFile(TAG_DOC);
  let drift = false;

  const [tagFields, vocabularyFields, statusFields] = TAG_FIELD_HEADINGS.map((heading) => tagSectionNames(doc, heading));
  const legacy = tagSectionNames(doc, TAG_LEGACY_HEADING);
  const paths = tagSectionNames(doc, TAG_PATHS_HEADING);
  const values = tagValues(doc);
  if (values.length === 0) {
    console.error(`[drift] no values parsed from ${TAG_DOC} "## ${TAG_VALUES_HEADING}" — section missing or table format changed?`);
    drift = true;
  }
  for (const group of TAG_VALUE_GROUPS) {
    if (values.length > 0 && !values.some((row) => row.of === group)) {
      console.error(`[drift] ${TAG_DOC} "## ${TAG_VALUES_HEADING}" has no value of "${group}".`);
      drift = true;
    }
  }
  for (const row of values) {
    if (!(TAG_VALUE_GROUPS as readonly string[]).includes(row.of)) {
      console.error(`[drift] ${TAG_DOC} "## ${TAG_VALUES_HEADING}" row \`${row.value}\` is of unknown "${row.of}".`);
      drift = true;
    }
  }
  if (
    tagFields === undefined ||
    vocabularyFields === undefined ||
    statusFields === undefined ||
    legacy === undefined ||
    paths === undefined
  ) {
    return true;
  }

  const fields = [...new Set([...tagFields, ...vocabularyFields, ...statusFields])];
  const allValues = [...new Set(values.map((row) => row.value))];
  console.log(`[drift] tag contract fields: ${fields.join(', ')}`);

  const ts = readFile(TAG_TS);
  const tsRole = 'Warg tag contract module';
  drift = reportTagMissing(TAG_TS, tsRole, 'field', findMissing(ts, fields, hasPropertyKey)) || drift;
  drift = reportTagMissing(TAG_TS, tsRole, 'value', findMissing(ts, allValues, hasStringLiteral)) || drift;
  drift = reportTagMissing(TAG_TS, tsRole, 'path name', findMissing(ts, paths, hasStringLiteral)) || drift;

  const kotlin = readFile(TAG_KOTLIN);
  const kotlinRole = 'app tag wire names';
  drift = reportTagMissing(TAG_KOTLIN, kotlinRole, 'field', findMissing(kotlin, fields, hasStringLiteral)) || drift;
  drift = reportTagMissing(TAG_KOTLIN, kotlinRole, 'value', findMissing(kotlin, allValues, hasStringLiteral)) || drift;
  drift = reportTagMissing(TAG_KOTLIN, kotlinRole, 'path name', findMissing(kotlin, paths, hasStringLiteral)) || drift;

  // The rules allowlist the tag doc and vocabulary fields and check the states;
  // the tagging status is server-only, so its fields are not named there.
  const rules = readFile(RULES);
  const rulesRole = 'Firestore rules';
  const rulesFields = [...new Set([...tagFields, ...legacy, ...vocabularyFields])];
  const rulesValues = [
    ...values.filter((row) => row.of === 'tag state' || row.of === 'vocabulary state').map((row) => row.value),
    'manual',
  ];
  drift = reportTagMissing(RULES, rulesRole, 'field', findMissing(rules, rulesFields, hasStringLiteral)) || drift;
  drift = reportTagMissing(RULES, rulesRole, 'value', findMissing(rules, rulesValues, hasStringLiteral)) || drift;
  drift =
    reportTagMissing(RULES, rulesRole, 'collection', findMissing(rules, TAG_RULES_COLLECTIONS, hasToken)) || drift;

  return drift;
}

// Returns true if a metadata file lacks a canonical field that no accepted
// difference covers, or if an accepted difference is malformed or stale.
function checkMetadataContract(canonical: readonly string[], doc: string): boolean {
  const files = [
    ...METADATA_PRODUCERS.map((producer) => ({ ...producer, has: hasPropertyKey })),
    { path: TRAILS_SOURCE, role: 'app metadata reader', has: hasStringLiteral },
  ];
  const sources = new Map(files.map((file) => [file.path, readFile(file.path)]));
  let drift = false;

  const accepted = extractAcceptedDifferences(doc);
  for (const row of accepted) {
    const file = files.find((f) => f.path === row.path);
    const where = `${CANONICAL_DOC} "## ${ACCEPTED_DIFFERENCES_HEADING}" row \`${row.field}\``;
    if (row.reason.length === 0) {
      console.error(`[drift] ${where} has no reason; every accepted difference states why.`);
      drift = true;
    }
    if (!canonical.includes(row.field)) {
      console.error(`[drift] ${where} names a field that is not in "## ${METADATA_FIELDS_HEADING}".`);
      drift = true;
    }
    if (file === undefined) {
      console.error(`[drift] ${where} names ${row.path}, which is not a metadata file the check reads.`);
      drift = true;
    } else if (file.has(sources.get(file.path) ?? '', row.field)) {
      console.error(
        `[drift] ${where} is stale: ${row.path} has ${row.field} now; remove the accepted-differences row.`,
      );
      drift = true;
    } else {
      console.log(`[drift] accepted difference: ${row.field} not in ${row.path} — ${row.reason}`);
    }
  }

  for (const { path, role, has } of files) {
    const exempt = new Set(accepted.filter((row) => row.path === path).map((row) => row.field));
    const required = canonical.filter((field) => !exempt.has(field));
    const missing = findMissing(sources.get(path) ?? '', required, has);
    if (missing.length > 0) {
      console.error(`[drift] ${path} (${role}) is missing canonical field(s): ${missing.join(', ')}`);
      drift = true;
    }
  }

  return drift;
}

function main(): void {
  const doc = readFile(CANONICAL_DOC);
  const canonical = extractCanonicalFields(doc);
  console.log(`[drift] canonical fields: ${canonical.join(', ')}`);

  let drift = false;
  if (checkMetadataContract(canonical, doc)) {
    drift = true;
  }

  // Marker contract (users/{uid}/articleMarkers/{key}).
  if (checkMarkerContract()) {
    drift = true;
  }

  // Server-owned link contract (canonicalId; the app is not a marker producer).
  if (checkTrailsLinkContract()) {
    drift = true;
  }

  // The user article the app writes: the names the server reads.
  if (checkUserArticleWire(doc)) {
    drift = true;
  }

  // The archive kinds: every list of archive keys and artifact kinds.
  if (checkArchiveKinds(doc)) {
    drift = true;
  }

  // The tag contract: the tag docs, vocabulary and tagging status.
  if (checkTagContract()) {
    drift = true;
  }

  if (drift) {
    console.error('[drift] FAIL — update shared-types/*.md or the affected source.');
    process.exit(1);
  }

  console.log('[drift] OK — metadata, marker, server-owned link, user-article, archive-kind and tag contracts intact.');
}

main();

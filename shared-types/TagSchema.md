# Canonical schema: article tags, the tag vocabulary and the tagging status

The tag data that the app and the Warg backend share. The app writes the tags a
person adds and removes by hand; the backend tags each saved article, proposes
new tags and records how each tagging run ended. Both stacks read and write the
same documents, so their names are fixed here.

Enforced by `shared-types/check-drift.ts`, which runs in CI through
`.github/workflows/shared-types-drift.yml` on changes under `android/`, `warg/`
and `shared-types/`. The check reads the first column of every table below and
requires each name in three places:

- the Warg contract module
  [`warg/packages/shared/src/tag-contract.ts`](../warg/packages/shared/src/tag-contract.ts)
  (fields as property keys; values and path names as string literals), which
  every Warg writer imports (`@warg/shared/tag-contract`);
- the app's wire names
  [`android/app/src/main/java/com/jayteealao/trails/services/firestore/TagWire.kt`](../android/app/src/main/java/com/jayteealao/trails/services/firestore/TagWire.kt)
  (every field, value and path name as a string literal);
- the rules [`firebase/firestore.rules`](../firebase/firestore.rules) (every tag
  doc field, legacy field and vocabulary field, every tag state and vocabulary
  state, and `manual`, as string literals; the three collection names as path
  segments).

All times are epoch milliseconds, stored as numbers (the unit of the app's
`timeUpdated`).

## Paths

| Name            | Path                                                   | Doc id |
| --------------- | ------------------------------------------------------ | ------ |
| `tags`          | `users/{uid}/articles/{itemId}/tags/{itemId}_{tag}`    | `{itemId}_{tag}`: the article id, an underscore, the tag name exactly as stored in `tag`. One doc per (article, tag). |
| `tagVocabulary` | `users/{uid}/tagVocabulary/{name}`                     | The tag name exactly; the rules require `name` to equal the id. Case-insensitive duplicate checks are the writers' job. |
| `tagging`       | `users/{uid}/articles/{itemId}/tagging/status`         | The collection of the per-article tagging status; it holds one doc. |
| `status`        | `users/{uid}/articles/{itemId}/tagging/status`         | The id of the tagging status doc. |

## Tag doc fields

`users/{uid}/articles/{itemId}/tags/{itemId}_{tag}`. **Renaming any of these
requires updating every reader and writer, and the rules and their tests, in the
same commit.**

| Field         | Type                 | Required                         | Written by |
| ------------- | -------------------- | -------------------------------- | ---------- |
| `itemId`      | string               | required                         | owner, server — the article id (`users/{uid}/articles/{itemId}`). |
| `tag`         | string               | required                         | owner, server — the tag name. |
| `state`       | string: tag state    | optional (absent reads `applied`) | owner, server — `applied`, `suggested` or `removed` (see Values). |
| `origin`      | string: origin       | optional (absent reads `manual`)  | owner may write only `manual`; the server writes `auto` and `gemini`. |
| `probability` | number, 0 to 1       | optional                         | server only — the score that applied or suggested the tag. The owner can never set or change it. |
| `updatedAt`   | number (epoch ms)    | optional                         | owner, server — the time of the last change of `state` or `origin`. |

## Legacy tag doc fields

Fields that today's app still writes on every tag doc (the old Pocket shape,
always `null`). The rules keep accepting them until the app stops writing them;
no reader uses them.

| Field    | Type        | Notes |
| -------- | ----------- | ----- |
| `sortId` | null or int | Pocket sort order; unused. |
| `type`   | null        | Pocket tag type; unused. |

## Tag vocabulary fields

`users/{uid}/tagVocabulary/{name}`: the tags a person has, the tags the
backend proposed, and the tags the person keeps out of automatic tagging. The
backend tags articles against the approved and pending entries.

| Field         | Type                     | Required | Written by |
| ------------- | ------------------------ | -------- | ---------- |
| `name`        | string                   | required | owner, server — equals the doc id. |
| `state`       | string: vocabulary state | required | owner, server — `approved`, `pending` or `excluded` (see Values). |
| `description` | string                   | optional | server only — a hidden description of what the tag means, built from the person's articles that carry it. Never shown in the app. |
| `origin`      | string: origin           | optional (absent reads `manual`) | owner may write only `manual`; the server writes `auto` and `gemini`. |
| `createdAt`   | number (epoch ms)        | optional | owner, server. |
| `updatedAt`   | number (epoch ms)        | optional | owner, server. |

## Tagging status fields

`users/{uid}/articles/{itemId}/tagging/status`: how the last tagging run of the
article ended. Server only; the owner may read it. The dashboard counts these
docs with one collection-group query on `tagging`.

| Field    | Type                  | Required | Notes |
| -------- | --------------------- | -------- | ----- |
| `status` | string: tagging status | required | `tagged`, `failed` or `skipped` (see Values). |
| `reason` | string                | optional | Why it failed or was skipped, such as `disabled`, `no_readability_text`, `not_a_page`, `inactive_reader`, `reader_not_listed`, `jev_unavailable` or `retry_exhausted`. Absent or empty when tagged. Never carries a tag name. |
| `at`     | number (epoch ms)     | required | The time of the write. |

## Values

| Value       | Of               | Meaning |
| ----------- | ---------------- | ------- |
| `applied`   | tag state        | The tag is on the article. |
| `suggested` | tag state        | The backend suggests the tag; the person approves (`applied`) or dismisses (`removed`) it. |
| `removed`   | tag state        | The tombstone: the person removed the tag or dismissed the suggestion. |
| `approved`  | vocabulary state | A tag the person has or approved. The backend may apply it. |
| `pending`   | vocabulary state | A tag the backend proposed that the person has not approved. The backend may only ever suggest it. |
| `excluded`  | vocabulary state | A tag the person has but keeps out of automatic tagging. The backend never scores, describes or proposes it; the person may still apply it by hand, which leaves it excluded. |
| `manual`    | origin           | Added by the person. |
| `auto`      | origin           | Applied or suggested by the backend from the person's vocabulary. |
| `gemini`    | origin           | A new tag the backend proposed. |
| `tagged`    | tagging status   | The run finished and wrote its result. |
| `failed`    | tagging status   | The run failed; `reason` says why. A later retry may succeed. |
| `skipped`   | tagging status   | The run did not tag the article; `reason` says why. |

## Reading legacy docs

Tag docs written before this contract carry only `itemId`, `tag`, `sortId` and
`type`. A reader treats a doc with no `state` as `applied` and a doc with no
`origin` as `manual`. A stored `state` or `origin` that is not one of the values
above is not a legacy doc: a reader rejects it instead of defaulting it.

## Tombstones

A removal is the same tag doc with `state: removed`; it is never a deleted doc
or a separate record. The tombstone keeps its `origin` and its `probability`, so
the share of automatic tags that people later remove can be read straight from
the tag docs. The backend never applies or suggests a tag again on an article
that holds its tombstone. Re-adding the tag by hand sets `state: applied` and
`origin: manual` on the same doc.

## Who writes what

The rules (`firebase/firestore.rules`) hold these lines:

- **Tag doc.** The owner reads and deletes it. The owner creates it with only
  the fields of the two tag tables above, a string `tag`, no `probability`,
  `origin` absent or `manual`, `state` absent or a tag state, and `updatedAt`
  absent or an integer. The owner updates it within the same fields, never
  changes `probability`, leaves `origin` as it is or sets it to `manual`, and
  keeps `state` a tag state. The server (Admin SDK) writes every field.
- **Tag vocabulary.** The owner reads, creates, updates and deletes their own
  entries, with only the fields of the vocabulary table, `name` equal to the doc
  id, `state` a vocabulary state, `origin` absent or `manual` (or unchanged on an
  update), and no `description` (unchanged on an update). The server writes
  every field. For each tag the reader applies by hand (and, once, for the
  tags already on their articles), the server creates an approved entry with
  `origin: manual` when the name has none; it never overwrites an existing
  entry.
- **Tagging status.** The owner reads it. No client writes it.
- Another user, or a signed-out client, reads and writes none of them.

## Ship order

The rules accept the exact tag docs that today's app writes (`itemId`, `tag`,
`sortId: null`, `type: null`, merge-written in the same batch as the article),
so the rules ship first, before any backend writer or app change.

App versions released before this contract read every doc under `tags` as an
applied tag and ignore `state`. Once the backend writes, such a version would
show a `suggested` doc as a real tag and bring back a `removed` tombstone on
its next restore. So `TAGGING_ENABLED` stays `false` until the app release that
reads `state` is the oldest version still in use (Trails has one reader, who
updates the app first); turn tagging on only after that release is installed.

## Adding or changing a field

1. Update the tables above.
2. Update `warg/packages/shared/src/tag-contract.ts` and every backend writer
   that imports it.
3. Update `TagWire.kt` and the app's reader and writer of the tag docs.
4. Update `firebase/firestore.rules` and `firebase/test/firestore-rules.test.ts`.
   A field the rules do not list locks the owner out of every doc that carries
   it, so a server field is added to the rules first.
5. Run `node --experimental-strip-types shared-types/check-drift.ts` locally.

# Fixture: the tag contract tables, as the drift check reads them

## Paths

| Name            | Path                                                   | Doc id |
| --------------- | ------------------------------------------------------ | ------ |
| `tags`          | `users/{uid}/articles/{itemId}/tags/{itemId}_{tag}`    | `{itemId}_{tag}`: the article id, an underscore, the tag name exactly as stored in `tag`. One doc per (article, tag). |
| `tagVocabulary` | `users/{uid}/tagVocabulary/{name}`                     | The tag name exactly; the rules require `name` to equal the id. Case-insensitive duplicate checks are the writers' job. |
| `tagging`       | `users/{uid}/articles/{itemId}/tagging/status`         | The collection of the per-article tagging status; it holds one doc. |
| `status`        | `users/{uid}/articles/{itemId}/tagging/status`         | The id of the tagging status doc. |

## Tag doc fields

| Field         | Type                 | Required                         | Written by |
| ------------- | -------------------- | -------------------------------- | ---------- |
| `itemId`      | string               | required                         | owner, server — the article id (`users/{uid}/articles/{itemId}`). |
| `tag`         | string               | required                         | owner, server — the tag name. |
| `state`       | string: tag state    | optional (absent reads `applied`) | owner, server — `applied`, `suggested` or `removed` (see Values). |
| `origin`      | string: origin       | optional (absent reads `manual`)  | owner may write only `manual`; the server writes `auto` and `gemini`. |
| `probability` | number, 0 to 1       | optional                         | server only — the score that applied or suggested the tag. The owner can never set or change it. |
| `updatedAt`   | number (epoch ms)    | optional                         | owner, server — the time of the last change of `state` or `origin`. |

## Legacy tag doc fields

| Field    | Type        | Notes |
| -------- | ----------- | ----- |
| `sortId` | null or int | Pocket sort order; unused. |
| `type`   | null        | Pocket tag type; unused. |

## Tag vocabulary fields

| Field         | Type                     | Required | Written by |
| ------------- | ------------------------ | -------- | ---------- |
| `name`        | string                   | required | owner, server — equals the doc id. |
| `state`       | string: vocabulary state | required | owner, server — `approved` or `pending` (see Values). |
| `description` | string                   | optional | server only — a hidden description of what the tag means, built from the person's articles that carry it. Never shown in the app. |
| `origin`      | string: origin           | optional (absent reads `manual`) | owner may write only `manual`; the server writes `auto` and `gemini`. |
| `createdAt`   | number (epoch ms)        | optional | owner, server. |
| `updatedAt`   | number (epoch ms)        | optional | owner, server. |

## Tagging status fields

| Field    | Type                  | Required | Notes |
| -------- | --------------------- | -------- | ----- |
| `status` | string: tagging status | required | `tagged`, `failed` or `skipped` (see Values). |
| `reason` | string                | optional | Why it failed or was skipped, such as `disabled`, `no_readability_text`, `jev_unavailable` or `retry_exhausted`. Absent or empty when tagged. Never carries a tag name. |
| `at`     | number (epoch ms)     | required | The time of the write. |

## Values

| Value       | Of               | Meaning |
| ----------- | ---------------- | ------- |
| `applied`   | tag state        | The tag is on the article. |
| `suggested` | tag state        | The backend suggests the tag; the person approves (`applied`) or dismisses (`removed`) it. |
| `removed`   | tag state        | The tombstone: the person removed the tag or dismissed the suggestion. |
| `approved`  | vocabulary state | A tag the person has or approved. The backend may apply it. |
| `pending`   | vocabulary state | A tag the backend proposed that the person has not approved. The backend may only ever suggest it. |
| `manual`    | origin           | Added by the person. |
| `auto`      | origin           | Applied or suggested by the backend from the person's vocabulary. |
| `gemini`    | origin           | A new tag the backend proposed. |
| `tagged`    | tagging status   | The run finished and wrote its result. |
| `failed`    | tagging status   | The run failed; `reason` says why. A later retry may succeed. |
| `skipped`   | tagging status   | The run did not tag the article; `reason` says why. |

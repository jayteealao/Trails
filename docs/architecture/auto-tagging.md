# How auto-tagging decides

Trails tags a saved article on the Warg backend, after the article's archive exists. This page explains how a tagging run decides what to write, and why it is built that way. Field names and states are in [`shared-types/TagSchema.md`](../../shared-types/TagSchema.md). The configuration keys are in the parameter table of [`warg/README.md`](../../warg/README.md).

## Judgments from a model, decisions in code

A run asks TypeSafe's Jev model typed yes/no questions (Nouls) about one article. Each answer is a probability. Code then decides what to write, using fixed bars. The model never decides what to write.

Keeping the decision in code means each rule is visible and tested (`decide.ts`). It also means changing a bar is a configuration change, not a prompt change.

One request per article carries every question. The article's title and readability text go only in the request's state, never in a question. So text inside an article cannot rewrite the questions.

- **One question per tag** in the reader's vocabulary: "Does the tag *x* fit `article`?" Its "yes" criterion is the tag's description, or "`article` is mainly about *x*" while the tag has no description yet.
- **`any_fit`**: does any of the reader's tags fit at all?
- **`is_page`**: is the text a web page, or a notice shown in its place (an error, a CAPTCHA, a login or cookie wall, a request to enable JavaScript)?

## The vocabulary is per reader

Tags are scored only against the reader's own vocabulary (`users/{uid}/tagVocabulary/{name}`). There is no shared or global tag list. Each entry has a state:

- **approved**: a tag the reader uses or approved. It can be applied.
- **pending**: a tag a model proposed and the reader has not approved yet. It can only ever be suggested.
- **excluded**: a tag the reader keeps out of automatic tagging. It is never scored.

A pending tag joins the candidate list straight away, so later articles can be suggested under it too. Capping it at "suggested" means no new tag reaches an article until the reader taps once to approve it.

## The bars

| Bar | Default | Effect |
|---|---|---|
| Apply | 0.7 | An approved tag at or above this bar is applied. |
| Suggest | 0.5 | An approved tag between the two bars is suggested, and so is a pending tag at or above this bar. Below it, nothing is written. |
| Page | 0.3 | Below it, the text is a notice, not a page: the run writes no tag and proposes none. |
| Any fit | 0.5 | Below it, the reader's tags don't fit, so the run asks Gemini for a new tag. |
| New tag | 0.9 | A proposed tag must score at least this high on the article to be suggested. |

The page bar is deliberately low. A missing answer, or one in the unsure band above the bar, keeps the tags: dropping the tags of a real article costs more than tagging an error page.

## Removal memory

A tag doc that the reader removed or dismissed is kept as a tombstone (`state: removed`). It is never written again for that article, whatever the score. A tag that is already applied is left alone, whatever its origin. A run only creates new tag docs, or upgrades a suggestion. So the server never undoes a choice the reader made.

## The Gemini fallback

Gemini proposes a new tag in two cases: the reader has no vocabulary yet, or none of the reader's tags fits. "None fits" means `any_fit` is below its bar, or no tag reached the suggest bar. Asking Jev `any_fit` directly, instead of counting zero tags, still lets an article that fits none of many tags get a new-tag idea.

The proposal is checked before anything is written:

1. The name is normalised and refused (never repaired) if it is empty, holds a comma or a slash, cannot be a Firestore doc id, or is too long. A name that duplicates one of the reader's tags is refused too.
2. Jev scores the proposed name on the article, using the name alone and never Gemini's description, so injected text cannot steer the score through the description.
3. A name at or above the new-tag bar is written as a suggestion, with a pending vocabulary entry.

Gemini also writes the hidden description of each tag, from up to five of the reader's articles under it. A description is capped at 150 characters, because every run sends every tag's description, and descriptions are most of a run's tokens.

## Who gets tagged

A run is skipped when tagging is off, when the reader is not on the `TAGGING_READERS` list (an empty list tags every reader), or when the reader has not used their account in the last 30 days. Each skip is recorded with its reason in the article's tagging status, so the dashboard can count it.

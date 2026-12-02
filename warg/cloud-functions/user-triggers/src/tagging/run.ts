import type { Firestore } from 'firebase-admin/firestore';
import {
  TAGGING_COLLECTION,
  TAGGING_STATUSES,
  TAGGING_STATUS_DOC,
  TAGS_COLLECTION,
  TAG_VOCABULARY_COLLECTION,
  SCORED_VOCABULARY_STATES,
  isUsableTagName,
  readTagOrigin,
  readTagState,
  tagDocId,
  type ArticleTagDoc,
  type TagVocabularyDoc,
  type TaggingStatus,
  type TaggingStatusDoc,
  type ScoredVocabularyState,
} from '@warg/shared/tag-contract';
import { isDuplicateName, normaliseTagName } from './candidate.js';
import { TaggingConfigError, readTaggingConfig, type TaggingConfig } from './config.js';
import { decideTag, isInactiveReader, isListedReader, isNotPage, noneFit, taggingStartGate } from './decide.js';
import { GeminiRejectedError, GeminiUnavailableError, type GeminiReply, type GeminiRequest } from './gemini-client.js';
import { buildProposalRequest, parseProposal } from './gemini-prompts.js';
import { JevRejectedError, JevUnavailableError, isTooLong, type JevAnswer, type JevRequest } from './jev-client.js';
import { logGeminiCall, logJevCall, logTaggingRun, redactDetail, type ProposalOutcome, type TaggingTrigger } from './log.js';
import {
  ANY_FIT_KEY,
  IS_PAGE_KEY,
  NEW_TAG_KEY,
  buildCandidateRequest,
  buildJevRequest,
  truncateText,
  type VocabularyEntry,
} from './questions.js';
import { TextUnavailableError } from './readability-text.js';

/**
 * One tagging run: one reader, one saved article. It scores every tag of the
 * reader's vocabulary against the article's readability text in one model
 * request, which also asks whether the text is a web page at all; when it is
 * clearly not (an error page, a bot wall), the run writes no tag, proposes
 * none, and is skipped as `not_a_page`. A request too long for the model is
 * sent again with half the text, a few times at most. When none of the tags fit (or there are none), it asks Gemini for
 * one new tag, scores that name with a second Jev request, and keeps it only
 * at or above the new-tag bar, as a suggestion and a pending vocabulary entry.
 * The tag docs, the new entry and the tagging status are written in one
 * transaction, so a failure anywhere writes nothing and a retry writes it all.
 *
 * The run writes only under users/{uid}/articles/{itemId}/tags,
 * users/{uid}/articles/{itemId}/tagging and users/{uid}/tagVocabulary. It never
 * writes the shared article or the user article, so a run, failed or not,
 * never changes the archive. A dry run (`mode: 'dry-run'`) makes the same
 * reads and model calls, writes nothing, and reports the writes it would make.
 */

export interface TaggingDeps {
  /** The configuration, read at call time (default: the deploy params). */
  config?: () => TaggingConfig;
  /** The readability text at a gs:// path. Throws `TextUnavailableError` when it cannot be read. */
  loadText: (gcsPath: string) => Promise<string>;
  /** One model request. Throws `JevUnavailableError`, `JevRejectedError` or `TaggingConfigError`. */
  askJev: (request: JevRequest, config: TaggingConfig) => Promise<JevAnswer>;
  /** One Gemini request. Throws `GeminiUnavailableError`, `GeminiRejectedError` or `TaggingConfigError`. */
  askGemini: (request: GeminiRequest, config: TaggingConfig) => Promise<GeminiReply>;
  /**
   * When the reader's account was last used (signed in or refreshed its
   * session), in ms, or undefined when the account does not exist. Absent: no
   * reader is treated as unused.
   */
  readerLastActiveMs?: (uid: string) => Promise<number | undefined>;
  nowMs?: () => number;
}

export interface TaggingInput {
  db: Firestore;
  uid: string;
  itemId: string;
  /** The shared article doc that the user article links to. */
  sharedArticle: Record<string, unknown> | undefined;
  trigger: TaggingTrigger;
  /** 1 on the first delivery of the event, 2 on a re-delivery. */
  attempt: number;
  /**
   * `write` (the default) writes the tag docs, the new entry and the status.
   * `dry-run` makes the same reads and model calls and writes nothing at all,
   * not even the status: its outcome's `writes` are the writes it would make.
   */
  mode?: 'write' | 'dry-run';
  /**
   * Descriptions by tag name for entries that have none stored (a dry run's
   * descriptions, built but not written). A stored description always wins.
   */
  descriptions?: ReadonlyMap<string, string>;
}

export interface TaggingCounts {
  vocabSize: number;
  vocabDropped: number;
  pendingCount: number;
  appliedCount: number;
  suggestedCount: number;
  tombstonedSkipped: number;
}

/** One document write that a run makes (or, in a dry run, would make). */
export type PlannedWrite =
  | { kind: 'tag'; docId: string; doc: ArticleTagDoc }
  | { kind: 'vocabulary'; name: string; doc: TagVocabularyDoc };

/**
 * What became of one scored tag: written as applied or suggested, an
 * unchanged suggestion left as it is, a tombstone respected, a tag already
 * applied kept, or a score below the suggest bar.
 */
export type ScoreDecision = 'applied' | 'suggested' | 'unchanged' | 'tombstoned' | 'kept' | 'below_bar';

/** One tag of the vocabulary as the run scored it. */
export interface TagScore {
  tag: string;
  vocabState: ScoredVocabularyState;
  probability?: number;
  decision: ScoreDecision;
}

/** The new-tag proposal of a run, when Gemini was asked. */
export interface ProposalSummary {
  outcome: ProposalOutcome;
  /** The normalised name, when the reply had a usable one. */
  name?: string;
  /** Jev's score of the name, when it was scored. */
  probability?: number;
}

/**
 * The model tokens a run spent, summed over its calls. A call whose reply
 * carried no count adds its characters to `unmeasuredChars` instead, so a
 * report can estimate the tokens.
 */
export interface ModelUsage {
  jevInputTokens: number;
  geminiPromptTokens: number;
  geminiOutputTokens: number;
  unmeasuredChars: { jevInput: number; geminiPrompt: number; geminiOutput: number };
}

export function emptyUsage(): ModelUsage {
  return {
    jevInputTokens: 0,
    geminiPromptTokens: 0,
    geminiOutputTokens: 0,
    unmeasuredChars: { jevInput: 0, geminiPrompt: 0, geminiOutput: 0 },
  };
}

/** Adds one Jev call to `usage`. */
export function addJevUsage(usage: ModelUsage, request: JevRequest, reply: JevAnswer): void {
  if (reply.usage.inputTokens !== undefined) usage.jevInputTokens += reply.usage.inputTokens;
  else usage.unmeasuredChars.jevInput += JSON.stringify(request).length;
}

/** Adds one Gemini call to `usage`. */
export function addGeminiUsage(usage: ModelUsage, request: GeminiRequest, reply: GeminiReply): void {
  if (reply.usage.promptTokens !== undefined) usage.geminiPromptTokens += reply.usage.promptTokens;
  else usage.unmeasuredChars.geminiPrompt += request.systemInstruction.length + request.userText.length;
  if (reply.usage.outputTokens !== undefined) usage.geminiOutputTokens += reply.usage.outputTokens;
  else usage.unmeasuredChars.geminiOutput += reply.text?.length ?? 0;
}

export interface TaggingOutcome {
  outcome: TaggingStatus;
  /** Why the run failed or was skipped; absent when tagged. Never a tag name. */
  reason?: string;
  /** A failure that a later delivery of the event may get past. */
  retryable: boolean;
  counts: TaggingCounts;
  /** Every tag the run scored, and what became of it (empty when it scored none). */
  scores: TagScore[];
  proposal?: ProposalSummary;
  /** Jev's answer to "is the text a web page?", when it gave one. */
  isPage?: number;
  /** How many times the text was halved to fit the model's context. */
  textShrinks: number;
  /** The writes the run made (none unless tagged); in a dry run, the writes it would make. */
  writes: PlannedWrite[];
  usage: ModelUsage;
}

/** At most this many times a request too long for the model goes again with half the text (60,000 characters down to 3,750). */
const MAX_TEXT_SHRINKS = 4;

const EMPTY_COUNTS: TaggingCounts = {
  vocabSize: 0,
  vocabDropped: 0,
  pendingCount: 0,
  appliedCount: 0,
  suggestedCount: 0,
  tombstonedSkipped: 0,
};

function isRecord(value: unknown): value is Record<string, unknown> {
  return typeof value === 'object' && value !== null && !Array.isArray(value);
}

function userArticleRef(db: Firestore, uid: string, itemId: string) {
  return db.collection('users').doc(uid).collection('articles').doc(itemId);
}

function statusRef(db: Firestore, uid: string, itemId: string) {
  return userArticleRef(db, uid, itemId).collection(TAGGING_COLLECTION).doc(TAGGING_STATUS_DOC);
}

function statusDoc(status: TaggingStatus, reason: string | undefined, at: number): TaggingStatusDoc {
  return reason === undefined ? { status, at } : { status, reason, at };
}

/** The stored tagging status of an article, when it has a readable one. */
export async function readTaggingStatus(db: Firestore, uid: string, itemId: string): Promise<TaggingStatus | undefined> {
  const status = (await statusRef(db, uid, itemId).get()).data()?.['status'];
  return TAGGING_STATUSES.find((s) => s === status);
}

/** The names of the tags that the reader applied by hand on an article (a legacy doc counts), sorted. */
export async function readManualTags(db: Firestore, uid: string, itemId: string): Promise<string[]> {
  const snap = await userArticleRef(db, uid, itemId).collection(TAGS_COLLECTION).get();
  return snap.docs
    .flatMap((doc) => {
      const data = doc.data();
      const tag = data['tag'];
      return readTagState(data) === 'applied' && readTagOrigin(data) === 'manual' && typeof tag === 'string' ? [tag] : [];
    })
    .sort();
}

/** Writes the tagging status of an article outside the run's transaction (a skip or a failure). */
export async function writeStatus(
  db: Firestore,
  uid: string,
  itemId: string,
  status: TaggingStatus,
  reason: string | undefined,
  at: number
): Promise<void> {
  // article-write-check: not-an-article (tagging status)
  await statusRef(db, uid, itemId).set(statusDoc(status, reason, at));
}

/**
 * The reader's vocabulary: every scored entry (approved or pending) with a
 * usable name, at most `maxTagsPerRun`, and the names of the excluded entries,
 * which are never scored but still count as names the reader has. An entry
 * with no stored description takes its description from `descriptions`, when
 * it has one there.
 */
async function readVocabulary(
  db: Firestore,
  uid: string,
  descriptions: ReadonlyMap<string, string> | undefined,
  maxTagsPerRun: number
): Promise<{ entries: VocabularyEntry[]; excluded: string[]; dropped: number }> {
  const snap = await db.collection('users').doc(uid).collection(TAG_VOCABULARY_COLLECTION).get();
  const entries: VocabularyEntry[] = [];
  const excluded: string[] = [];
  let dropped = 0;
  for (const doc of snap.docs) {
    const data = doc.data();
    const name = typeof data['name'] === 'string' ? data['name'] : doc.id;
    if (data['state'] === 'excluded') {
      excluded.push(name);
      continue;
    }
    const state = SCORED_VOCABULARY_STATES.find((s) => s === data['state']);
    if (!state || !isUsableTagName(name) || entries.length >= maxTagsPerRun) {
      dropped++;
      continue;
    }
    const stored = typeof data['description'] === 'string' && data['description'].trim() !== '' ? data['description'] : undefined;
    const description = stored ?? descriptions?.get(name);
    entries.push(description === undefined ? { name, state } : { name, state, description });
  }
  return { entries, excluded, dropped };
}

function articleTitle(sharedArticle: Record<string, unknown> | undefined): string {
  const metadata = sharedArticle?.['metadata'];
  const title = isRecord(metadata) ? metadata['title'] : undefined;
  return typeof title === 'string' ? title : '';
}

/** Why a model or text failure happened, as a status reason, and whether a later run may pass it. */
function classifyFailure(error: unknown): { reason: string; retryable: boolean } | undefined {
  if (error instanceof JevUnavailableError) return { reason: 'jev_unavailable', retryable: true };
  if (error instanceof TextUnavailableError) return { reason: 'text_unavailable', retryable: true };
  if (error instanceof GeminiUnavailableError) return { reason: 'gemini_unavailable', retryable: true };
  if (error instanceof JevRejectedError) return { reason: 'jev_rejected', retryable: false };
  if (error instanceof GeminiRejectedError) return { reason: 'gemini_rejected', retryable: false };
  if (error instanceof TaggingConfigError) return { reason: 'config_invalid', retryable: false };
  return undefined;
}

/** A proposed tag that passed every check that runs before the transaction. */
export interface Candidate {
  name: string;
  description: string;
  probability: number;
}

export interface PlanInput {
  itemId: string;
  /** The article's stored tag docs, by doc id. */
  existing: ReadonlyMap<string, Record<string, unknown>>;
  /** The question key of each scored tag. */
  keyToTag: ReadonlyMap<string, VocabularyEntry>;
  /** Jev's probability per question key. */
  answers: Readonly<Record<string, number>>;
  candidate?: Candidate;
  /** Whether the reader's vocabulary already has an entry named like the candidate. */
  vocabularyEntryExists: boolean;
  config: Pick<TaggingConfig, 'applyThreshold' | 'suggestThreshold'>;
  at: number;
}

export interface TagWritePlan {
  writes: PlannedWrite[];
  tally: Pick<TaggingCounts, 'appliedCount' | 'suggestedCount' | 'tombstonedSkipped'>;
  /** What became of the candidate, when there was one. */
  proposal?: 'written' | 'duplicate';
  scores: TagScore[];
}

/**
 * The writes of a run, decided from what is stored and what Jev answered:
 * one tag doc per scored tag that `decideTag` writes (an unchanged suggestion
 * is not written again, so a re-run does not touch the doc), and, for a
 * candidate that is not a duplicate, its suggested tag doc and its pending
 * vocabulary entry. Pure: the run applies the writes in its transaction, and a
 * dry run reports them.
 */
export function planTagWrites(input: PlanInput): TagWritePlan {
  const { itemId, existing, keyToTag, answers, candidate, vocabularyEntryExists, config, at } = input;
  const writes: PlannedWrite[] = [];
  const scores: TagScore[] = [];
  const tally = { appliedCount: 0, suggestedCount: 0, tombstonedSkipped: 0 };

  for (const [key, entry] of keyToTag) {
    const probability = answers[key];
    const score = (decision: ScoreDecision): TagScore =>
      probability === undefined
        ? { tag: entry.name, vocabState: entry.state, decision }
        : { tag: entry.name, vocabState: entry.state, probability, decision };
    const docId = tagDocId(itemId, entry.name);
    const stored = existing.get(docId);
    const decision = decideTag(stored, entry.state, probability, config);
    if ('skip' in decision) {
      if (decision.skip === 'tombstoned') tally.tombstonedSkipped++;
      scores.push(score(decision.skip));
      continue;
    }
    if (probability === undefined) continue;
    if (decision.write === 'applied') tally.appliedCount++;
    else tally.suggestedCount++;
    if (stored?.['state'] === decision.write && stored['origin'] === 'auto' && stored['probability'] === probability) {
      scores.push(score('unchanged'));
      continue;
    }
    scores.push(score(decision.write));
    writes.push({
      kind: 'tag',
      docId,
      doc: { itemId, tag: entry.name, state: decision.write, origin: 'auto', probability, updatedAt: at },
    });
  }

  let proposal: TagWritePlan['proposal'];
  if (candidate) {
    // A tag of that name on the article (a tombstone included), or an entry
    // of that exact name that the run did not score, makes it a duplicate.
    const articleTagNames = [...existing.values()].flatMap((data) =>
      typeof data['tag'] === 'string' ? [data['tag']] : []
    );
    if (vocabularyEntryExists || isDuplicateName(candidate.name, articleTagNames)) {
      proposal = 'duplicate';
    } else {
      writes.push({
        kind: 'tag',
        docId: tagDocId(itemId, candidate.name),
        doc: {
          itemId,
          tag: candidate.name,
          state: 'suggested',
          origin: 'gemini',
          probability: candidate.probability,
          updatedAt: at,
        },
      });
      writes.push({
        kind: 'vocabulary',
        name: candidate.name,
        doc: {
          name: candidate.name,
          state: 'pending',
          origin: 'gemini',
          description: candidate.description,
          createdAt: at,
          updatedAt: at,
        },
      });
      tally.suggestedCount++;
      proposal = 'written';
    }
  }
  return { writes, tally, ...(proposal === undefined ? {} : { proposal }), scores };
}

type OutcomeCore = Pick<TaggingOutcome, 'outcome' | 'reason' | 'retryable' | 'counts'>;

/**
 * Runs tagging for one reader and one saved article, and records the outcome
 * in the article's tagging status (except when the user article is gone).
 * Model, text and config failures become a `failed` status with a reason and
 * never throw; any other error (a Firestore error) is thrown to the trigger.
 */
export async function runTagging(input: TaggingInput, deps: TaggingDeps): Promise<TaggingOutcome> {
  const { db, uid, itemId, sharedArticle, trigger, attempt, descriptions } = input;
  const dryRun = input.mode === 'dry-run';
  const now = deps.nowMs ?? Date.now;
  const started = now();
  let counts: TaggingCounts = { ...EMPTY_COUNTS };
  let geminiCalled = false;
  let proposal: ProposalSummary | undefined;
  let scores: TagScore[] = [];
  let writes: PlannedWrite[] = [];
  let isPage: number | undefined = undefined;
  let textShrinks = 0;
  const usage = emptyUsage();

  const finish = async (core: OutcomeCore, writeTheStatus = true, detail?: string): Promise<TaggingOutcome> => {
    if (writeTheStatus && !dryRun && core.outcome !== 'tagged') {
      await writeStatus(db, uid, itemId, core.outcome, core.reason, now());
    }
    logTaggingRun({
      itemId,
      uid,
      trigger,
      outcome: core.outcome,
      ...(core.reason === undefined ? {} : { reason: core.reason }),
      attempt,
      ...core.counts,
      geminiCalled,
      ...(proposal === undefined ? {} : { proposalOutcome: proposal.outcome }),
      durationMs: now() - started,
      retryable: core.retryable,
      ...(detail === undefined ? {} : { detail }),
      usage,
      ...(isPage === undefined ? {} : { isPage }),
      textShrinks,
    });
    return {
      ...core,
      scores,
      ...(proposal === undefined ? {} : { proposal }),
      ...(isPage === undefined ? {} : { isPage }),
      textShrinks,
      writes,
      usage,
    };
  };
  const fail = (error: unknown) => {
    const failure = classifyFailure(error);
    if (!failure) throw error;
    return finish({ outcome: 'failed', reason: failure.reason, retryable: failure.retryable, counts }, true, redactDetail(error));
  };

  let config: TaggingConfig;
  try {
    config = (deps.config ?? readTaggingConfig)();
  } catch (error) {
    return fail(error);
  }

  // A disabled run reads nothing else: no vocabulary, no text, no model call.
  const gate = taggingStartGate(config, sharedArticle);
  if ('skip' in gate) return finish({ outcome: 'skipped', reason: gate.skip, retryable: false, counts });

  // A reader missing from TAGGING_READERS (when it lists any) is not tagged.
  if (!isListedReader(uid, config.readers)) {
    return finish({ outcome: 'skipped', reason: 'reader_not_listed', retryable: false, counts });
  }

  // An unused account (no sign-in or session for activeDays) is not tagged:
  // nothing is read and no model is asked, so it spends nothing.
  if (deps.readerLastActiveMs && isInactiveReader(await deps.readerLastActiveMs(uid), now(), config.activeDays)) {
    return finish({ outcome: 'skipped', reason: 'inactive_reader', retryable: false, counts });
  }

  const vocabulary = await readVocabulary(db, uid, descriptions, config.maxTagsPerRun);
  /** Every name the reader has, excluded ones included: a proposal must not repeat one. */
  const knownNames = [...vocabulary.entries.map((entry) => entry.name), ...vocabulary.excluded];
  counts = {
    ...counts,
    vocabSize: vocabulary.entries.length,
    vocabDropped: vocabulary.dropped,
    pendingCount: vocabulary.entries.filter((e) => e.state === 'pending').length,
  };

  let text: string;
  try {
    text = truncateText(await deps.loadText(gate.gcsPath), config.maxTextChars);
  } catch (error) {
    return fail(error);
  }

  /** The text every model call reads; halved when the first request is too long for the model. */
  let article = { title: articleTitle(sharedArticle), text };

  /**
   * One Jev request; a failure is logged as a `jev_call` and thrown on. A 2xx
   * reply with no usable answer to any question (a changed reply shape, or
   * every value out of range) is a rejection too, so it never reads as "no
   * tag fits" and never leads to a Gemini proposal.
   */
  const ask = async (request: JevRequest): Promise<JevAnswer> => {
    const callLog = { itemId, model: config.model, questionCount: Object.keys(request.questions).length, inputChars: article.text.length };
    let reply: JevAnswer;
    try {
      reply = await deps.askJev(request, config);
      logJevCall({ ...callLog, status: reply.status, retries: reply.retries, latencyMs: reply.latencyMs });
      addJevUsage(usage, request, reply);
    } catch (error) {
      if (error instanceof JevUnavailableError || error instanceof JevRejectedError) {
        logJevCall({ ...callLog, status: error.status, retries: error.retries, latencyMs: error.latencyMs });
      }
      throw error;
    }
    const asked = Object.keys(request.questions);
    if (asked.length > 0 && asked.every((key) => reply.answers[key] === undefined)) {
      throw new JevRejectedError(reply.status, `the reply answered none of ${asked.length} questions`, reply.retries, reply.latencyMs);
    }
    return reply;
  };

  // One request scores every tag and asks whether the text is a web page; an
  // empty vocabulary asks only that. The model's context is counted in tokens,
  // and dense text (code, tables, non-Latin scripts) can pass the character cap
  // and still not fit, so a request refused as too long goes again with half
  // the text. The candidate request that may follow has one question and the
  // same text, so it fits once this one does.
  const { keyToTag } = buildJevRequest(config.model, article, vocabulary.entries);
  let answers: Record<string, number>;
  for (;;) {
    try {
      answers = (await ask(buildJevRequest(config.model, article, vocabulary.entries).request)).answers;
      break;
    } catch (error) {
      if (!isTooLong(error) || textShrinks >= MAX_TEXT_SHRINKS) return fail(error);
      textShrinks++;
      article = { ...article, text: truncateText(article.text, Math.floor(article.text.length / 2)) };
    }
  }

  isPage = answers[IS_PAGE_KEY];
  if (isNotPage(isPage, config.pageThreshold)) {
    return finish({ outcome: 'skipped', reason: 'not_a_page', retryable: false, counts });
  }

  let candidate: Candidate | undefined;
  let geminiReply: GeminiReply | undefined;
  const proposalLog = { itemId, purpose: 'propose' as const, model: config.geminiModel };
  if (
    noneFit({
      vocabularySize: vocabulary.entries.length,
      anyFit: answers[ANY_FIT_KEY],
      probabilities: [...keyToTag.keys()].map((key) => answers[key]),
      suggestThreshold: config.suggestThreshold,
      anyFitThreshold: config.anyFitThreshold,
    })
  ) {
    geminiCalled = true;
    const request = buildProposalRequest(article, knownNames);
    try {
      geminiReply = await deps.askGemini(request, config);
    } catch (error) {
      if (error instanceof GeminiUnavailableError || error instanceof GeminiRejectedError) {
        logGeminiCall({ ...proposalLog, status: error.status, retries: error.retries, latencyMs: error.latencyMs });
      }
      return fail(error);
    }
    const reply = geminiReply;
    addGeminiUsage(usage, request, reply);
    try {
      const judged = await judgeProposal(reply, article, knownNames, config, ask);
      if ('outcome' in judged) proposal = judged;
      else candidate = judged;
    } catch (error) {
      logGeminiCall({ ...proposalLog, status: reply.status, retries: reply.retries, latencyMs: reply.latencyMs });
      return fail(error);
    }
  }

  const planInput = { itemId, keyToTag, answers, candidate, config };
  const written = dryRun
    ? await planWithoutWriting(db, uid, planInput, now())
    : await db.runTransaction(async (tx) => {
        const articleSnap = await tx.get(userArticleRef(db, uid, itemId));
        if (!articleSnap.exists) return undefined;
        const tagsRef = userArticleRef(db, uid, itemId).collection(TAGS_COLLECTION);
        const existing = new Map((await tx.get(tagsRef)).docs.map((doc) => [doc.id, doc.data()]));
        const vocabularyEntryExists = candidate ? (await tx.get(vocabularyRef(db, uid, candidate.name))).exists : false;
        const at = now();
        const plan = planTagWrites({ ...planInput, existing, vocabularyEntryExists, at });
        for (const write of plan.writes) {
          if (write.kind === 'tag') {
            // article-write-check: not-an-article (tag doc)
            tx.set(tagsRef.doc(write.docId), write.doc);
          } else {
            // article-write-check: not-an-article (tag vocabulary)
            tx.set(vocabularyRef(db, uid, write.name), write.doc);
          }
        }
        // article-write-check: not-an-article (tagging status)
        tx.set(statusRef(db, uid, itemId), statusDoc('tagged', undefined, at));
        return plan;
      });

  if (candidate && written?.proposal !== undefined) {
    proposal = { outcome: written.proposal, name: candidate.name, probability: candidate.probability };
  }
  if (geminiReply) {
    logGeminiCall({
      ...proposalLog,
      status: geminiReply.status,
      retries: geminiReply.retries,
      latencyMs: geminiReply.latencyMs,
      ...(proposal === undefined ? {} : { proposalOutcome: proposal.outcome }),
    });
  }
  if (!written) {
    return finish({ outcome: 'skipped', reason: 'article_deleted', retryable: false, counts }, false);
  }
  counts = { ...counts, ...written.tally };
  scores = written.scores;
  writes = written.writes;
  return finish({ outcome: 'tagged', retryable: false, counts });
}

/**
 * The plan of a dry run: the same reads as the transaction of a write run,
 * made as plain reads, and no write. Undefined when the user article is gone.
 */
async function planWithoutWriting(
  db: Firestore,
  uid: string,
  input: Omit<PlanInput, 'existing' | 'vocabularyEntryExists' | 'at'>,
  at: number
): Promise<TagWritePlan | undefined> {
  const article = userArticleRef(db, uid, input.itemId);
  if (!(await article.get()).exists) return undefined;
  const existing = new Map((await article.collection(TAGS_COLLECTION).get()).docs.map((doc) => [doc.id, doc.data()]));
  const vocabularyEntryExists = input.candidate ? (await vocabularyRef(db, uid, input.candidate.name).get()).exists : false;
  return planTagWrites({ ...input, existing, vocabularyEntryExists, at });
}

function vocabularyRef(db: Firestore, uid: string, name: string) {
  return db.collection('users').doc(uid).collection(TAG_VOCABULARY_COLLECTION).doc(name);
}

/**
 * The checks of a proposal before anything is written, in order: a usable
 * reply, a safe name, not a spelling of a name the reader has (excluded names
 * included), and a Jev score of the name at or above the new-tag bar. A Jev
 * failure is thrown.
 */
async function judgeProposal(
  reply: GeminiReply,
  article: { title: string; text: string },
  knownNames: readonly string[],
  config: TaggingConfig,
  ask: (request: JevRequest) => Promise<JevAnswer>
): Promise<Candidate | ProposalSummary> {
  const proposal = parseProposal(reply);
  if ('invalid' in proposal) return { outcome: 'rejected' };
  const normalised = normaliseTagName(proposal.tag, config.tagNameMaxChars);
  if ('reject' in normalised) return { outcome: 'rejected' };
  const { name } = normalised;
  if (isDuplicateName(name, knownNames)) return { outcome: 'duplicate', name };
  const scored = await ask(buildCandidateRequest(config.model, article, name));
  const probability = scored.answers[NEW_TAG_KEY];
  if (probability === undefined) return { outcome: 'below_bar', name };
  if (probability < config.newTagThreshold) return { outcome: 'below_bar', name, probability };
  return { name, description: proposal.description, probability };
}

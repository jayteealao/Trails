import type { Firestore } from 'firebase-admin/firestore';
import {
  TAGGING_COLLECTION,
  TAGGING_STATUS_DOC,
  TAGS_COLLECTION,
  TAG_VOCABULARY_COLLECTION,
  VOCABULARY_STATES,
  tagDocId,
  type ArticleTagDoc,
  type TagVocabularyDoc,
  type TaggingStatus,
  type TaggingStatusDoc,
} from '@warg/shared/tag-contract';
import { isDuplicateName, normaliseTagName } from './candidate.js';
import { TaggingConfigError, readTaggingConfig, type TaggingConfig } from './config.js';
import { decideTag, noneFit, taggingStartGate } from './decide.js';
import { GeminiRejectedError, GeminiUnavailableError, type GeminiReply, type GeminiRequest } from './gemini-client.js';
import { buildProposalRequest, parseProposal } from './gemini-prompts.js';
import { JevRejectedError, JevUnavailableError, type JevAnswer, type JevRequest } from './jev-client.js';
import { logGeminiCall, logJevCall, logTaggingRun, type ProposalOutcome, type TaggingTrigger } from './log.js';
import {
  ANY_FIT_KEY,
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
 * request. When none of the tags fit (or there are none), it asks Gemini for
 * one new tag, scores that name with a second Jev request, and keeps it only
 * at or above the new-tag bar, as a suggestion and a pending vocabulary entry.
 * The tag docs, the new entry and the tagging status are written in one
 * transaction, so a failure anywhere writes nothing and a retry writes it all.
 *
 * The run writes only under users/{uid}/articles/{itemId}/tags,
 * users/{uid}/articles/{itemId}/tagging and users/{uid}/tagVocabulary. It never
 * writes the shared article or the user article, so a run, failed or not,
 * never changes the archive.
 */

/** At most this many vocabulary entries are scored in one run, so one transaction holds every write. */
export const MAX_TAGS_PER_RUN = 400;

export interface TaggingDeps {
  /** The configuration, read at call time (default: the deploy params). */
  config?: () => TaggingConfig;
  /** The readability text at a gs:// path. Throws `TextUnavailableError` when it cannot be read. */
  loadText: (gcsPath: string) => Promise<string>;
  /** One model request. Throws `JevUnavailableError`, `JevRejectedError` or `TaggingConfigError`. */
  askJev: (request: JevRequest, config: TaggingConfig) => Promise<JevAnswer>;
  /** One Gemini request. Throws `GeminiUnavailableError`, `GeminiRejectedError` or `TaggingConfigError`. */
  askGemini: (request: GeminiRequest, config: TaggingConfig) => Promise<GeminiReply>;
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
}

export interface TaggingCounts {
  vocabSize: number;
  vocabDropped: number;
  pendingCount: number;
  appliedCount: number;
  suggestedCount: number;
  tombstonedSkipped: number;
}

export interface TaggingOutcome {
  outcome: TaggingStatus;
  /** Why the run failed or was skipped; absent when tagged. Never a tag name. */
  reason?: string;
  /** A failure that a later delivery of the event may get past. */
  retryable: boolean;
  counts: TaggingCounts;
}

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

/** A name that can be part of a Firestore doc id: not empty, no slash, not `.` or `..`. */
function isUsableTagName(name: string): boolean {
  return name.trim() !== '' && !name.includes('/') && name !== '.' && name !== '..';
}

/** The reader's vocabulary: every entry with a usable name and state, at most `MAX_TAGS_PER_RUN`. */
async function readVocabulary(db: Firestore, uid: string): Promise<{ entries: VocabularyEntry[]; dropped: number }> {
  const snap = await db.collection('users').doc(uid).collection(TAG_VOCABULARY_COLLECTION).get();
  const entries: VocabularyEntry[] = [];
  let dropped = 0;
  for (const doc of snap.docs) {
    const data = doc.data();
    const name = typeof data['name'] === 'string' ? data['name'] : doc.id;
    const state = VOCABULARY_STATES.find((s) => s === data['state']);
    if (!state || !isUsableTagName(name) || entries.length >= MAX_TAGS_PER_RUN) {
      dropped++;
      continue;
    }
    const description = typeof data['description'] === 'string' ? data['description'] : undefined;
    entries.push(description === undefined ? { name, state } : { name, state, description });
  }
  return { entries, dropped };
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

/**
 * Runs tagging for one reader and one saved article, and records the outcome
 * in the article's tagging status (except when the user article is gone).
 * Model, text and config failures become a `failed` status with a reason and
 * never throw; any other error (a Firestore error) is thrown to the trigger.
 */
export async function runTagging(input: TaggingInput, deps: TaggingDeps): Promise<TaggingOutcome> {
  const { db, uid, itemId, sharedArticle, trigger, attempt } = input;
  const now = deps.nowMs ?? Date.now;
  const started = now();
  let counts: TaggingCounts = { ...EMPTY_COUNTS };
  let geminiCalled = false;
  let proposalOutcome: ProposalOutcome | undefined;

  const finish = async (outcome: TaggingOutcome, writeTheStatus = true): Promise<TaggingOutcome> => {
    if (writeTheStatus && outcome.outcome !== 'tagged') {
      await writeStatus(db, uid, itemId, outcome.outcome, outcome.reason, now());
    }
    logTaggingRun({
      itemId,
      uid,
      trigger,
      outcome: outcome.outcome,
      ...(outcome.reason === undefined ? {} : { reason: outcome.reason }),
      attempt,
      ...outcome.counts,
      geminiCalled,
      ...(proposalOutcome === undefined ? {} : { proposalOutcome }),
      durationMs: now() - started,
    });
    return outcome;
  };
  const fail = (error: unknown) => {
    const failure = classifyFailure(error);
    if (!failure) throw error;
    return finish({ outcome: 'failed', reason: failure.reason, retryable: failure.retryable, counts });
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

  const vocabulary = await readVocabulary(db, uid);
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

  const article = { title: articleTitle(sharedArticle), text };

  /** One Jev request; a failure is logged as a `jev_call` and thrown on. */
  const ask = async (request: JevRequest): Promise<JevAnswer> => {
    const callLog = { itemId, model: config.model, questionCount: Object.keys(request.questions).length, inputChars: text.length };
    try {
      const reply = await deps.askJev(request, config);
      logJevCall({ ...callLog, status: reply.status, retries: reply.retries, latencyMs: reply.latencyMs });
      return reply;
    } catch (error) {
      if (error instanceof JevUnavailableError || error instanceof JevRejectedError) {
        logJevCall({ ...callLog, status: error.status, retries: error.retries, latencyMs: error.latencyMs });
      }
      throw error;
    }
  };

  // An empty vocabulary has no tag to score: the run goes straight to a proposal.
  let keyToTag = new Map<string, VocabularyEntry>();
  let answers: Record<string, number> = {};
  if (vocabulary.entries.length > 0) {
    const built = buildJevRequest(config.model, article, vocabulary.entries);
    keyToTag = built.keyToTag;
    try {
      answers = (await ask(built.request)).answers;
    } catch (error) {
      return fail(error);
    }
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
    })
  ) {
    geminiCalled = true;
    try {
      geminiReply = await deps.askGemini(
        buildProposalRequest(article, vocabulary.entries.map((entry) => entry.name)),
        config
      );
    } catch (error) {
      if (error instanceof GeminiUnavailableError || error instanceof GeminiRejectedError) {
        logGeminiCall({ ...proposalLog, status: error.status, retries: error.retries, latencyMs: error.latencyMs });
      }
      return fail(error);
    }
    const reply = geminiReply;
    try {
      const judged = await judgeProposal(reply, article, vocabulary.entries, config, ask);
      if ('outcome' in judged) proposalOutcome = judged.outcome;
      else candidate = judged;
    } catch (error) {
      logGeminiCall({ ...proposalLog, status: reply.status, retries: reply.retries, latencyMs: reply.latencyMs });
      return fail(error);
    }
  }

  const written = await db.runTransaction(async (tx) => {
    const articleSnap = await tx.get(userArticleRef(db, uid, itemId));
    if (!articleSnap.exists) return undefined;
    const tagsRef = userArticleRef(db, uid, itemId).collection(TAGS_COLLECTION);
    const existing = new Map((await tx.get(tagsRef)).docs.map((doc) => [doc.id, doc.data()]));
    const vocabularyRef = candidate
      ? db.collection('users').doc(uid).collection(TAG_VOCABULARY_COLLECTION).doc(candidate.name)
      : undefined;
    const vocabularyEntryExists = vocabularyRef ? (await tx.get(vocabularyRef)).exists : false;
    const at = now();
    const tally = { appliedCount: 0, suggestedCount: 0, tombstonedSkipped: 0 };

    for (const [key, entry] of keyToTag) {
      const probability = answers[key];
      const docId = tagDocId(itemId, entry.name);
      const stored = existing.get(docId);
      const decision = decideTag(stored, entry.state, probability, config);
      if ('skip' in decision) {
        if (decision.skip === 'tombstoned') tally.tombstonedSkipped++;
        continue;
      }
      if (probability === undefined) continue;
      if (decision.write === 'applied') tally.appliedCount++;
      else tally.suggestedCount++;
      // An unchanged suggestion is not written again, so a re-run does not touch the doc.
      if (stored?.['state'] === decision.write && stored['origin'] === 'auto' && stored['probability'] === probability) {
        continue;
      }
      const doc: ArticleTagDoc = { itemId, tag: entry.name, state: decision.write, origin: 'auto', probability, updatedAt: at };
      // article-write-check: not-an-article (tag doc)
      tx.set(tagsRef.doc(docId), doc);
    }

    let proposal: ProposalOutcome | undefined;
    if (candidate && vocabularyRef) {
      // A tag of that name on the article (a tombstone included), or an entry
      // of that exact name that the run did not score, makes it a duplicate.
      const articleTagNames = [...existing.values()].flatMap((data) =>
        typeof data['tag'] === 'string' ? [data['tag']] : []
      );
      if (vocabularyEntryExists || isDuplicateName(candidate.name, articleTagNames)) {
        proposal = 'duplicate';
      } else {
        const tagDoc: ArticleTagDoc = {
          itemId,
          tag: candidate.name,
          state: 'suggested',
          origin: 'gemini',
          probability: candidate.probability,
          updatedAt: at,
        };
        const vocabularyEntry: TagVocabularyDoc = {
          name: candidate.name,
          state: 'pending',
          origin: 'gemini',
          description: candidate.description,
          createdAt: at,
          updatedAt: at,
        };
        // article-write-check: not-an-article (tag doc)
        tx.set(tagsRef.doc(tagDocId(itemId, candidate.name)), tagDoc);
        // article-write-check: not-an-article (tag vocabulary)
        tx.set(vocabularyRef, vocabularyEntry);
        tally.suggestedCount++;
        proposal = 'written';
      }
    }
    // article-write-check: not-an-article (tagging status)
    tx.set(statusRef(db, uid, itemId), statusDoc('tagged', undefined, at));
    return { tally, proposal };
  });

  if (written?.proposal !== undefined) proposalOutcome = written.proposal;
  if (geminiReply) {
    logGeminiCall({
      ...proposalLog,
      status: geminiReply.status,
      retries: geminiReply.retries,
      latencyMs: geminiReply.latencyMs,
      ...(proposalOutcome === undefined ? {} : { proposalOutcome }),
    });
  }
  if (!written) {
    return finish({ outcome: 'skipped', reason: 'article_deleted', retryable: false, counts }, false);
  }
  counts = { ...counts, ...written.tally };
  return finish({ outcome: 'tagged', retryable: false, counts });
}

/** A proposed tag that passed every check that runs before the transaction. */
interface Candidate {
  name: string;
  description: string;
  probability: number;
}

/**
 * The checks of a proposal before anything is written, in order: a usable
 * reply, a safe name, not a spelling of a vocabulary name, and a Jev score of
 * the name at or above the new-tag bar. A Jev failure is thrown.
 */
async function judgeProposal(
  reply: GeminiReply,
  article: { title: string; text: string },
  entries: readonly VocabularyEntry[],
  config: TaggingConfig,
  ask: (request: JevRequest) => Promise<JevAnswer>
): Promise<Candidate | { outcome: ProposalOutcome }> {
  const proposal = parseProposal(reply);
  if ('invalid' in proposal) return { outcome: 'rejected' };
  const normalised = normaliseTagName(proposal.tag, config.tagNameMaxChars);
  if ('reject' in normalised) return { outcome: 'rejected' };
  const { name } = normalised;
  if (isDuplicateName(name, entries.map((entry) => entry.name))) return { outcome: 'duplicate' };
  const scored = await ask(buildCandidateRequest(config.model, article, name));
  const probability = scored.answers[NEW_TAG_KEY];
  if (probability === undefined || probability < config.newTagThreshold) return { outcome: 'below_bar' };
  return { name, description: proposal.description, probability };
}

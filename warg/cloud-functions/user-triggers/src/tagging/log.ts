import { createHash } from 'node:crypto';

/**
 * The tagging signals: one JSON line per event on Cloud Logging. A line names
 * the item id and a short hash of the uid, never the raw uid, and never the
 * article text, title, URL, a tag name, a description, a prompt, a reply or
 * an API key; the signatures below have no place for any of them, and the one
 * that takes a tag name hashes it.
 */

export type TaggingTrigger = 'archive_complete' | 'save_existing' | 'retry' | 'backfill';

function shortHash(value: string): string {
  return createHash('sha256').update(value).digest('hex').slice(0, 12);
}

/** The first 12 hex characters of the uid's SHA-256. */
export function uidHash(uid: string): string {
  return shortHash(uid);
}

/** The first 12 hex characters of the tag name's SHA-256: a log line never names a tag. */
export function tagHash(name: string): string {
  return shortHash(name);
}

/**
 * The message of a failure, safe for a log line: any Firestore path under
 * `users/` loses its ids (a uid, an item id or a tag name), and the text is
 * cut to 300 characters. Config errors name only the bad param, model and
 * text errors only a status, so nothing else in them is private.
 */
export function redactDetail(error: unknown): string {
  const message = error instanceof Error ? `${error.name}: ${error.message}` : String(error);
  return message.replace(/users\/[^\s'"`]+/g, 'users/<redacted>').slice(0, 300);
}

/** What became of a new-tag proposal. */
export type ProposalOutcome = 'written' | 'below_bar' | 'duplicate' | 'rejected';

/** What became of a description build. */
export type DescriptionBuildOutcome = 'built' | 'no_sources' | 'already_described' | 'over_budget' | 'rejected' | 'failed';

function emit(severity: 'INFO' | 'WARNING' | 'ERROR', fields: Record<string, unknown>): void {
  const line = JSON.stringify({ severity, ...fields });
  if (severity === 'ERROR') console.error(line);
  else console.log(line);
}

/** Whether a trigger scheduled a run for one saver, and why not. */
export function logTaggingScheduled(fields: {
  itemId: string;
  uid: string;
  trigger: TaggingTrigger;
  scheduled: boolean;
  skipReason?: string;
}): void {
  emit('INFO', {
    event: 'tagging_scheduled',
    item_id: fields.itemId,
    uid_hash: uidHash(fields.uid),
    trigger: fields.trigger,
    scheduled: fields.scheduled,
    skip_reason: fields.skipReason ?? null,
  });
}

/** One model request. `status` is the HTTP status, `timeout` or `network`. */
export function logJevCall(fields: {
  itemId: string;
  model: string;
  questionCount: number;
  inputChars: number;
  status: number | string;
  retries: number;
  latencyMs: number;
}): void {
  const ok = typeof fields.status === 'number' && fields.status >= 200 && fields.status < 300;
  emit(ok ? 'INFO' : 'WARNING', {
    event: 'jev_call',
    item_id: fields.itemId,
    model: fields.model,
    question_count: fields.questionCount,
    input_chars: fields.inputChars,
    status: fields.status,
    retries: fields.retries,
    latency_ms: fields.latencyMs,
  });
}

/** One Gemini request. `itemId` is absent for a description; `status` is the HTTP status, `timeout` or `network`. */
export function logGeminiCall(fields: {
  itemId?: string;
  purpose: 'propose' | 'describe';
  model: string;
  status: number | string;
  retries: number;
  latencyMs: number;
  proposalOutcome?: ProposalOutcome;
}): void {
  const ok = typeof fields.status === 'number' && fields.status >= 200 && fields.status < 300;
  emit(ok ? 'INFO' : 'WARNING', {
    event: 'gemini_call',
    item_id: fields.itemId ?? null,
    purpose: fields.purpose,
    model: fields.model,
    status: fields.status,
    retries: fields.retries,
    latency_ms: fields.latencyMs,
    proposal_outcome: fields.proposalOutcome ?? null,
  });
}

/** One description build of a vocabulary entry. The name is hashed here and never logged. */
export function logTagDescriptionBuilt(fields: {
  uid: string;
  name: string;
  sourceArticleCount: number;
  chars: number;
  outcome: DescriptionBuildOutcome;
  /** Why a failed build failed, from `redactDetail`. */
  detail?: string;
}): void {
  emit(fields.outcome === 'failed' ? 'ERROR' : 'INFO', {
    event: 'tag_description_built',
    tag_hash: tagHash(fields.name),
    uid_hash: uidHash(fields.uid),
    source_article_count: fields.sourceArticleCount,
    chars: fields.chars,
    outcome: fields.outcome,
    detail: fields.detail ?? null,
  });
}

/**
 * A failed run is an ERROR only when it needs someone to act (a rejection, a
 * bad config, the retry window spent). A passing failure that the platform
 * delivers again is a WARNING, so an alert on ERROR does not fire on every
 * short model outage.
 */
function runSeverity(outcome: 'tagged' | 'failed' | 'skipped', retryable: boolean | undefined): 'INFO' | 'WARNING' | 'ERROR' {
  if (outcome !== 'failed') return 'INFO';
  return retryable ? 'WARNING' : 'ERROR';
}

/** The end of one run. */
export function logTaggingRun(fields: {
  itemId: string;
  uid: string;
  trigger: TaggingTrigger;
  outcome: 'tagged' | 'failed' | 'skipped';
  reason?: string;
  attempt: number;
  vocabSize: number;
  /** Vocabulary entries left out: an unusable name or state, or beyond the cap of one run. */
  vocabDropped: number;
  pendingCount: number;
  appliedCount: number;
  suggestedCount: number;
  tombstonedSkipped: number;
  geminiCalled: boolean;
  proposalOutcome?: ProposalOutcome;
  durationMs: number;
  /** Whether a later delivery of the event may pass a failed run. */
  retryable?: boolean;
  /** Why a failed run failed, from `redactDetail`. */
  detail?: string;
  /** What the run's model calls consumed; the characters of calls whose reply gave no token count. */
  usage?: {
    jevInputTokens: number;
    geminiPromptTokens: number;
    geminiOutputTokens: number;
    unmeasuredChars: { jevInput: number; geminiPrompt: number; geminiOutput: number };
  };
  /** Jev's answer to "is the text a web page?", when the run asked it. */
  isPage?: number;
  /** How many times the text was halved to fit the model's context. */
  textShrinks?: number;
}): void {
  emit(runSeverity(fields.outcome, fields.retryable), {
    event: 'tagging_run',
    item_id: fields.itemId,
    uid_hash: uidHash(fields.uid),
    trigger: fields.trigger,
    outcome: fields.outcome,
    reason: fields.reason ?? null,
    attempt: fields.attempt,
    vocab_size: fields.vocabSize,
    vocab_dropped: fields.vocabDropped,
    pending_count: fields.pendingCount,
    applied_count: fields.appliedCount,
    suggested_count: fields.suggestedCount,
    tombstoned_skipped: fields.tombstonedSkipped,
    gemini_called: fields.geminiCalled,
    proposal_outcome: fields.proposalOutcome ?? null,
    duration_ms: fields.durationMs,
    detail: fields.detail ?? null,
    is_page: fields.isPage ?? null,
    text_shrinks: fields.textShrinks ?? 0,
    jev_input_tokens: fields.usage?.jevInputTokens ?? 0,
    gemini_prompt_tokens: fields.usage?.geminiPromptTokens ?? 0,
    gemini_output_tokens: fields.usage?.geminiOutputTokens ?? 0,
    unmeasured_chars:
      (fields.usage?.unmeasuredChars.jevInput ?? 0) +
      (fields.usage?.unmeasuredChars.geminiPrompt ?? 0) +
      (fields.usage?.unmeasuredChars.geminiOutput ?? 0),
  });
}

/** A run that kept failing for a passing reason until the retry window ended: someone has to look. */
export function logTaggingRetryExhausted(fields: { itemId: string; uid: string }): void {
  emit('ERROR', {
    event: 'tagging_retry_exhausted',
    item_id: fields.itemId,
    uid_hash: uidHash(fields.uid),
  });
}

/** Whether a manual tag of a reader created its vocabulary entry or found one. The name is hashed here and never logged. */
export function logTagVocabularySeeded(fields: {
  uid: string;
  name: string;
  source: 'article_tag';
  outcome: 'created' | 'kept';
}): void {
  emit('INFO', {
    event: 'tag_vocabulary_seeded',
    uid_hash: uidHash(fields.uid),
    tag_hash: tagHash(fields.name),
    source: fields.source,
    outcome: fields.outcome,
  });
}

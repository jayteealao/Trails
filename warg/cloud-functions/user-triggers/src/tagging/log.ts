import { createHash } from 'node:crypto';

/**
 * The tagging signals: one JSON line per event on Cloud Logging. A line names
 * the item id and a short hash of the uid, never the raw uid, and never the
 * article text, title, URL, a tag name, a description or the API key; the
 * signatures below have no place for any of them.
 */

export type TaggingTrigger = 'archive_complete' | 'save_existing' | 'retry' | 'backfill';

/** The first 12 hex characters of the uid's SHA-256. */
export function uidHash(uid: string): string {
  return createHash('sha256').update(uid).digest('hex').slice(0, 12);
}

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
  durationMs: number;
}): void {
  emit(fields.outcome === 'failed' ? 'ERROR' : 'INFO', {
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
    gemini_called: false,
    duration_ms: fields.durationMs,
  });
}

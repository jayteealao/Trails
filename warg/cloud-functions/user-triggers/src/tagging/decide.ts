import { readTagState, type ScoredVocabularyState } from '@warg/shared/tag-contract';

/**
 * The decisions of a tagging run, as pure functions: whether a run starts at
 * all, what a scored tag becomes on the article, and whether none of the
 * reader's tags fit so a new tag is proposed.
 */

export type StartSkip = 'disabled' | 'no_readability_text';

const DAY_MS = 24 * 60 * 60 * 1000;

function isRecord(value: unknown): value is Record<string, unknown> {
  return typeof value === 'object' && value !== null && !Array.isArray(value);
}

/**
 * The GCS path of the shared article's readability text, or undefined when the
 * archive has no successful readability entry with a `gs://` path (an older
 * archive, a failed or a pending extraction).
 */
export function readabilityGcsPath(sharedArticle: Record<string, unknown> | undefined): string | undefined {
  const archives = sharedArticle?.['archives'];
  const readability = isRecord(archives) ? archives['readability'] : undefined;
  if (!isRecord(readability) || readability['status'] !== 'success') return undefined;
  const path = readability['gcs_path'];
  return typeof path === 'string' && /^gs:\/\/[^/]+\/.+/.test(path) ? path : undefined;
}

/**
 * Whether a run goes ahead, checked in this order: the kill switch, then the
 * readability text. A skipped run makes no storage read and no model call. An
 * empty vocabulary still runs: it goes straight to a new-tag proposal.
 */
export function taggingStartGate(
  config: { enabled: boolean },
  sharedArticle: Record<string, unknown> | undefined
): { skip: StartSkip } | { run: true; gcsPath: string } {
  if (!config.enabled) return { skip: 'disabled' };
  const gcsPath = readabilityGcsPath(sharedArticle);
  if (!gcsPath) return { skip: 'no_readability_text' };
  return { run: true, gcsPath };
}

/**
 * Whether none of the reader's tags fit the article, so a new tag is
 * proposed: the vocabulary is empty, or the "does any tag fit?" answer is
 * below `anyFitThreshold`, or no tag (tombstoned or not) reaches the suggest bar. A missing
 * "any fit" answer decides nothing on its own; the bar still applies.
 */
export function noneFit(input: {
  vocabularySize: number;
  anyFit: number | undefined;
  probabilities: readonly (number | undefined)[];
  suggestThreshold: number;
  anyFitThreshold: number;
}): boolean {
  if (input.vocabularySize === 0) return true;
  if (input.anyFit !== undefined && input.anyFit < input.anyFitThreshold) return true;
  return !input.probabilities.some((p) => p !== undefined && Number.isFinite(p) && p >= input.suggestThreshold);
}

/**
 * Whether the text is not a web page at all (an error page, a bot check, a
 * login or cookie wall), so the run writes no tag and proposes none: the "is
 * it a web page?" answer is below `pageThreshold`. A missing answer, or one in
 * the unsure band above the bar, keeps the tags.
 */
export function isNotPage(isPage: number | undefined, pageThreshold: number): boolean {
  return isPage !== undefined && Number.isFinite(isPage) && isPage < pageThreshold;
}

/**
 * Whether a reader's account is unused: it was last seen (a sign-in or a
 * session refresh) more than `activeDays` days before `nowMs`, or it has no
 * account at all (`undefined`). An unused reader is not tagged.
 */
export function isInactiveReader(lastActiveMs: number | undefined, nowMs: number, activeDays: number): boolean {
  return lastActiveMs === undefined || nowMs - lastActiveMs > activeDays * DAY_MS;
}

/** Whether a reader may be tagged: the list is empty (every reader), or names them. */
export function isListedReader(uid: string, readers: readonly string[]): boolean {
  return readers.length === 0 || readers.includes(uid);
}

export interface Bars {
  applyThreshold: number;
  suggestThreshold: number;
}

export type TagDecision = { write: 'applied' | 'suggested' } | { skip: 'tombstoned' | 'kept' | 'below_bar' };

/**
 * What a scored tag becomes on the article.
 *
 * - A removed tag (the reader removed or dismissed it) is never written again.
 * - An applied tag, of any origin, or a stored state that cannot be read, is
 *   left as it is.
 * - Otherwise (no doc, or a suggestion): an approved tag at or above the apply
 *   bar is applied; an approved tag between the bars, or a pending tag at or
 *   above the suggest bar, is suggested; a pending tag is never applied.
 * - Below the suggest bar, or with no probability, nothing is written.
 */
export function decideTag(
  existing: Record<string, unknown> | undefined,
  vocabState: ScoredVocabularyState,
  probability: number | undefined,
  bars: Bars
): TagDecision {
  if (existing !== undefined) {
    const state = readTagState(existing);
    if (state === 'removed') return { skip: 'tombstoned' };
    if (state !== 'suggested') return { skip: 'kept' };
  }
  if (probability === undefined || !Number.isFinite(probability) || probability < bars.suggestThreshold) {
    return { skip: 'below_bar' };
  }
  if (vocabState === 'approved' && probability >= bars.applyThreshold) return { write: 'applied' };
  return { write: 'suggested' };
}

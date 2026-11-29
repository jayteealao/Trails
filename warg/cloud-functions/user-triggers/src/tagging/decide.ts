import { readTagState, type VocabularyState } from '@warg/shared/tag-contract';

/**
 * The two decisions of a tagging run, as pure functions: whether a run starts
 * at all, and what a scored tag becomes on the article.
 */

export type StartSkip = 'disabled' | 'no_readability_text' | 'empty_vocabulary';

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
 * readability text, then the vocabulary. A skipped run makes no storage read
 * and no model call.
 */
export function taggingStartGate(
  config: { enabled: boolean },
  sharedArticle: Record<string, unknown> | undefined,
  vocabularySize: number
): { skip: StartSkip } | { run: true; gcsPath: string } {
  if (!config.enabled) return { skip: 'disabled' };
  const gcsPath = readabilityGcsPath(sharedArticle);
  if (!gcsPath) return { skip: 'no_readability_text' };
  if (vocabularySize === 0) return { skip: 'empty_vocabulary' };
  return { run: true, gcsPath };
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
  vocabState: VocabularyState,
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

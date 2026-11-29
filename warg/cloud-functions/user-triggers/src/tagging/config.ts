import { defineBoolean, defineInt, defineString } from 'firebase-functions/params';

/**
 * The configuration of the article tagging run. Every value is a deploy param
 * with a default, so a change is a `.env` edit and a redeploy, never a code
 * change. Read the values only inside a run (`readTaggingConfig()`), never at
 * module load.
 *
 * firebase-functions has no float param, so the two bars are strings that
 * `readTaggingConfig()` parses and checks.
 */
export const TAGGING_DEFAULTS = {
  enabled: false,
  model: 'jev-1.14.0',
  applyThreshold: '0.7',
  suggestThreshold: '0.5',
  maxTextChars: 60_000,
  apiUrl: 'https://api.typesafe.ai',
} as const;

export const TAGGING_ENABLED = defineBoolean('TAGGING_ENABLED', {
  default: TAGGING_DEFAULTS.enabled,
  description: 'Kill switch of article tagging. When false, no article text is read and no tagging request is made.',
});
export const JEV_MODEL = defineString('JEV_MODEL', {
  default: TAGGING_DEFAULTS.model,
  description: 'The TypeSafe model that scores each tag of the reader against the article.',
});
export const TAG_APPLY_THRESHOLD = defineString('TAG_APPLY_THRESHOLD', {
  default: TAGGING_DEFAULTS.applyThreshold,
  description: 'Probability at or above which an approved tag is applied automatically (a number in (0, 1]).',
});
export const TAG_SUGGEST_THRESHOLD = defineString('TAG_SUGGEST_THRESHOLD', {
  default: TAGGING_DEFAULTS.suggestThreshold,
  description: 'Probability at or above which a tag is suggested (a number in (0, 1], below TAG_APPLY_THRESHOLD).',
});
export const TAGGING_MAX_TEXT_CHARS = defineInt('TAGGING_MAX_TEXT_CHARS', {
  default: TAGGING_DEFAULTS.maxTextChars,
  description: 'Characters of article text sent for tagging; longer text is cut at a word boundary.',
});
export const JEV_API_URL = defineString('JEV_API_URL', {
  default: TAGGING_DEFAULTS.apiUrl,
  description: 'Base URL of the TypeSafe API.',
});

/**
 * How long a tagging run that failed for a passing reason (the model service
 * busy or down, the article text unreadable) keeps being retried by
 * re-delivery of its event. After it the status says `retry_exhausted`.
 */
export const TAGGING_RETRY_WINDOW_MS = 6 * 60 * 60 * 1000;

export interface TaggingConfig {
  enabled: boolean;
  model: string;
  /** P at or above it applies an approved tag. */
  applyThreshold: number;
  /** P at or above it suggests a tag. Below `applyThreshold`. */
  suggestThreshold: number;
  maxTextChars: number;
  apiUrl: string;
}

/** A tagging param holds a value that the run cannot use. The message names the param. */
export class TaggingConfigError extends Error {
  constructor(message: string) {
    super(message);
    this.name = 'TaggingConfigError';
  }
}

function parseThreshold(name: string, raw: string): number {
  const value = Number(raw);
  if (raw.trim() === '' || !Number.isFinite(value) || value <= 0 || value > 1) {
    throw new TaggingConfigError(`${name} must be a number in (0, 1], found ${JSON.stringify(raw)}`);
  }
  return value;
}

/**
 * The tagging configuration, read now. A param with no value in the
 * environment (a local or emulator run; a deploy writes every default) takes
 * its default. Throws `TaggingConfigError` naming the param when a bar is not
 * a number in (0, 1], when the suggest bar is not below the apply bar, or when
 * the text cap is not a positive number.
 */
export function readTaggingConfig(): TaggingConfig {
  const apply = parseThreshold(TAG_APPLY_THRESHOLD.name, TAG_APPLY_THRESHOLD.value() || TAGGING_DEFAULTS.applyThreshold);
  const suggest = parseThreshold(
    TAG_SUGGEST_THRESHOLD.name,
    TAG_SUGGEST_THRESHOLD.value() || TAGGING_DEFAULTS.suggestThreshold
  );
  if (suggest >= apply) {
    throw new TaggingConfigError(
      `${TAG_SUGGEST_THRESHOLD.name} (${suggest}) must be below ${TAG_APPLY_THRESHOLD.name} (${apply})`
    );
  }
  const maxTextChars = TAGGING_MAX_TEXT_CHARS.value() || TAGGING_DEFAULTS.maxTextChars;
  if (!Number.isInteger(maxTextChars) || maxTextChars <= 0) {
    throw new TaggingConfigError(`${TAGGING_MAX_TEXT_CHARS.name} must be a positive integer, found ${maxTextChars}`);
  }
  return {
    enabled: TAGGING_ENABLED.value(),
    model: JEV_MODEL.value() || TAGGING_DEFAULTS.model,
    applyThreshold: apply,
    suggestThreshold: suggest,
    maxTextChars,
    apiUrl: JEV_API_URL.value() || TAGGING_DEFAULTS.apiUrl,
  };
}

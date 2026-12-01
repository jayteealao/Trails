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
  geminiModel: 'gemini-3.5-flash-lite',
  geminiApiUrl: 'https://generativelanguage.googleapis.com',
  newTagThreshold: '0.9',
  tagNameMaxChars: 32,
  descriptionSourceArticles: 5,
  anyFitThreshold: '0.5',
  pageThreshold: '0.3',
  activeDays: 30,
  readers: '',
  maxTagsPerRun: 400,
  descriptionDailyLimit: 50,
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
export const GEMINI_MODEL = defineString('GEMINI_MODEL', {
  default: TAGGING_DEFAULTS.geminiModel,
  description: 'The Gemini model that proposes a new tag when none of the reader’s tags fit, and writes tag descriptions.',
});
export const GEMINI_API_URL = defineString('GEMINI_API_URL', {
  default: TAGGING_DEFAULTS.geminiApiUrl,
  description: 'Base URL of the Gemini API.',
});
export const NEW_TAG_THRESHOLD = defineString('NEW_TAG_THRESHOLD', {
  default: TAGGING_DEFAULTS.newTagThreshold,
  description: 'Probability at or above which a proposed new tag is suggested and joins the vocabulary as pending (a number in (0, 1]).',
});
export const TAG_NAME_MAX_CHARS = defineInt('TAG_NAME_MAX_CHARS', {
  default: TAGGING_DEFAULTS.tagNameMaxChars,
  description: 'The longest name, in characters, that a proposed new tag may have.',
});
export const DESCRIPTION_SOURCE_ARTICLES = defineInt('DESCRIPTION_SOURCE_ARTICLES', {
  default: TAGGING_DEFAULTS.descriptionSourceArticles,
  description: 'How many of the reader’s articles that carry a tag are read to write its description.',
});

export const ANY_FIT_THRESHOLD = defineString('ANY_FIT_THRESHOLD', {
  default: TAGGING_DEFAULTS.anyFitThreshold,
  description: 'Below this answer to "does any of the reader’s tags fit?" a new tag is proposed (a number in (0, 1]).',
});
export const PAGE_THRESHOLD = defineString('PAGE_THRESHOLD', {
  default: TAGGING_DEFAULTS.pageThreshold,
  description:
    'Below this answer to "is the text a web page?" (not an error page or a bot wall) a run writes no tag and proposes none (a number in (0, 1]).',
});
export const TAGGING_ACTIVE_DAYS = defineInt('TAGGING_ACTIVE_DAYS', {
  default: TAGGING_DEFAULTS.activeDays,
  description:
    'A reader whose account has not been used (signed in or refreshed its session) for this many days is not tagged, so unused accounts spend nothing.',
});
export const TAGGING_READERS = defineString('TAGGING_READERS', {
  default: TAGGING_DEFAULTS.readers,
  description:
    'Comma-separated uids of the only readers who are tagged and get tag descriptions built. Empty tags every active reader.',
});
export const MAX_TAGS_PER_RUN = defineInt('MAX_TAGS_PER_RUN', {
  default: TAGGING_DEFAULTS.maxTagsPerRun,
  description: 'The most vocabulary entries scored in one run, so one transaction holds every write.',
});

export const DESCRIPTION_DAILY_LIMIT = defineInt('DESCRIPTION_DAILY_LIMIT', {
  default: TAGGING_DEFAULTS.descriptionDailyLimit,
  description: 'The most tag descriptions the vocabulary trigger builds for one reader in one UTC day.',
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
  geminiModel: string;
  geminiApiUrl: string;
  /** P at or above it suggests a proposed new tag and adds it to the vocabulary as pending. */
  newTagThreshold: number;
  tagNameMaxChars: number;
  descriptionSourceArticles: number;
  /** Below it, the answer to "does any tag fit?" is a no and a new tag is proposed. */
  anyFitThreshold: number;
  /** Below it, the answer to "is the text a web page?" is a no and the run writes no tag. */
  pageThreshold: number;
  /** A reader not seen for this many days is not tagged. */
  activeDays: number;
  /** The only readers tagged; empty means every reader. */
  readers: readonly string[];
  /** At most this many vocabulary entries are scored in one run. */
  maxTagsPerRun: number;
  /** At most this many descriptions are built by the trigger for one reader in a UTC day. */
  descriptionDailyLimit: number;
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

/** The uids of a comma-separated list, blanks dropped. */
function parseUidList(raw: string): string[] {
  return raw
    .split(',')
    .map((uid) => uid.trim())
    .filter((uid) => uid !== '');
}

function positiveInt(name: string, value: number): number {
  if (!Number.isInteger(value) || value <= 0) {
    throw new TaggingConfigError(`${name} must be a positive integer, found ${value}`);
  }
  return value;
}

/**
 * The tagging configuration, read now. A param with no value in the
 * environment (a local or emulator run; a deploy writes every default) takes
 * its default. Throws `TaggingConfigError` naming the param when a bar is not
 * a number in (0, 1], when the suggest bar is not below the apply bar, or when
 * a count or a cap is not a positive integer.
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
  const newTag = parseThreshold(NEW_TAG_THRESHOLD.name, NEW_TAG_THRESHOLD.value() || TAGGING_DEFAULTS.newTagThreshold);
  const maxTextChars = positiveInt(TAGGING_MAX_TEXT_CHARS.name, TAGGING_MAX_TEXT_CHARS.value() || TAGGING_DEFAULTS.maxTextChars);
  const tagNameMaxChars = positiveInt(
    TAG_NAME_MAX_CHARS.name,
    TAG_NAME_MAX_CHARS.value() || TAGGING_DEFAULTS.tagNameMaxChars
  );
  const descriptionSourceArticles = positiveInt(
    DESCRIPTION_SOURCE_ARTICLES.name,
    DESCRIPTION_SOURCE_ARTICLES.value() || TAGGING_DEFAULTS.descriptionSourceArticles
  );
  const anyFitThreshold = parseThreshold(
    ANY_FIT_THRESHOLD.name,
    ANY_FIT_THRESHOLD.value() || TAGGING_DEFAULTS.anyFitThreshold
  );
  const pageThreshold = parseThreshold(PAGE_THRESHOLD.name, PAGE_THRESHOLD.value() || TAGGING_DEFAULTS.pageThreshold);
  const activeDays = positiveInt(TAGGING_ACTIVE_DAYS.name, TAGGING_ACTIVE_DAYS.value() || TAGGING_DEFAULTS.activeDays);
  const maxTagsPerRun = positiveInt(MAX_TAGS_PER_RUN.name, MAX_TAGS_PER_RUN.value() || TAGGING_DEFAULTS.maxTagsPerRun);
  const descriptionDailyLimit = positiveInt(
    DESCRIPTION_DAILY_LIMIT.name,
    DESCRIPTION_DAILY_LIMIT.value() || TAGGING_DEFAULTS.descriptionDailyLimit
  );
  return {
    enabled: TAGGING_ENABLED.value(),
    model: JEV_MODEL.value() || TAGGING_DEFAULTS.model,
    applyThreshold: apply,
    suggestThreshold: suggest,
    maxTextChars,
    apiUrl: JEV_API_URL.value() || TAGGING_DEFAULTS.apiUrl,
    geminiModel: GEMINI_MODEL.value() || TAGGING_DEFAULTS.geminiModel,
    geminiApiUrl: GEMINI_API_URL.value() || TAGGING_DEFAULTS.geminiApiUrl,
    newTagThreshold: newTag,
    tagNameMaxChars,
    descriptionSourceArticles,
    anyFitThreshold,
    pageThreshold,
    activeDays,
    readers: parseUidList(TAGGING_READERS.value() || TAGGING_DEFAULTS.readers),
    maxTagsPerRun,
    descriptionDailyLimit,
  };
}

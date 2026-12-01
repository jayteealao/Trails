import test from 'node:test';
import assert from 'node:assert/strict';
import { TaggingConfigError, readTaggingConfig } from '../tagging/config.js';
import { isInactiveReader,
  isListedReader, isNotPage, decideTag, noneFit, taggingStartGate } from '../tagging/decide.js';

const bars = { applyThreshold: 0.7, suggestThreshold: 0.5 };
const READABLE = { archives: { readability: { status: 'success', gcs_path: 'gs://bucket/archives/a/readability/output.md.gz' } } };

// --- the truth table ---

test('a tombstone is never written again, whatever the probability or vocabulary state', () => {
  for (const state of ['approved', 'pending'] as const) {
    assert.deepEqual(decideTag({ state: 'removed', origin: 'auto', probability: 0.9 }, state, 0.95, bars), { skip: 'tombstoned' });
  }
});

test('an applied tag of any origin, a legacy doc with no state, or an unreadable state is kept', () => {
  assert.deepEqual(decideTag({ state: 'applied', origin: 'manual' }, 'approved', 0.95, bars), { skip: 'kept' });
  assert.deepEqual(decideTag({ state: 'applied', origin: 'auto' }, 'approved', 0.1, bars), { skip: 'kept' });
  assert.deepEqual(decideTag({ tag: 'js' }, 'approved', 0.95, bars), { skip: 'kept' });
  assert.deepEqual(decideTag({ state: 'weird' }, 'approved', 0.95, bars), { skip: 'kept' });
});

test('an approved tag at or above the apply bar is applied, with no doc or over a suggestion', () => {
  assert.deepEqual(decideTag(undefined, 'approved', 0.7, bars), { write: 'applied' });
  assert.deepEqual(decideTag(undefined, 'approved', 0.92, bars), { write: 'applied' });
  assert.deepEqual(decideTag({ state: 'suggested', origin: 'auto' }, 'approved', 0.8, bars), { write: 'applied' });
});

test('an approved tag between the bars is suggested', () => {
  assert.deepEqual(decideTag(undefined, 'approved', 0.5, bars), { write: 'suggested' });
  assert.deepEqual(decideTag(undefined, 'approved', 0.61, bars), { write: 'suggested' });
  assert.deepEqual(decideTag({ state: 'suggested' }, 'approved', 0.69, bars), { write: 'suggested' });
});

test('a pending tag at or above the suggest bar is suggested, never applied', () => {
  assert.deepEqual(decideTag(undefined, 'pending', 0.95, bars), { write: 'suggested' });
  assert.deepEqual(decideTag(undefined, 'pending', 0.5, bars), { write: 'suggested' });
});

test('below the suggest bar, or with no finite probability, nothing is written', () => {
  assert.deepEqual(decideTag(undefined, 'approved', 0.2, bars), { skip: 'below_bar' });
  assert.deepEqual(decideTag(undefined, 'pending', 0.49, bars), { skip: 'below_bar' });
  assert.deepEqual(decideTag(undefined, 'approved', undefined, bars), { skip: 'below_bar' });
  assert.deepEqual(decideTag({ state: 'suggested' }, 'approved', Number.NaN, bars), { skip: 'below_bar' });
});

// --- the start gate ---

test('the kill switch is checked first: a disabled run skips even with no text', () => {
  assert.deepEqual(taggingStartGate({ enabled: false }, undefined), { skip: 'disabled' });
  assert.deepEqual(taggingStartGate({ enabled: false }, READABLE), { skip: 'disabled' });
});

test('with no successful readability entry or no gs:// path the run skips before the vocabulary', () => {
  assert.deepEqual(taggingStartGate({ enabled: true }, {}), { skip: 'no_readability_text' });
  assert.deepEqual(
    taggingStartGate({ enabled: true }, { archives: { readability: { status: 'failed', gcs_path: 'gs://b/p' } } }),
    { skip: 'no_readability_text' }
  );
  assert.deepEqual(
    taggingStartGate({ enabled: true }, { archives: { readability: { status: 'success' } } }),
    { skip: 'no_readability_text' }
  );
});

test('a readable article goes ahead with the text path, whatever the vocabulary', () => {
  assert.deepEqual(taggingStartGate({ enabled: true }, READABLE), {
    run: true,
    gcsPath: 'gs://bucket/archives/a/readability/output.md.gz',
  });
});

// --- none fit ---

const fit = (anyFit: number | undefined, probabilities: (number | undefined)[], vocabularySize = probabilities.length) =>
  noneFit({ vocabularySize, anyFit, probabilities, suggestThreshold: 0.5, anyFitThreshold: 0.5 });

test('an empty vocabulary means none fit', () => {
  assert.equal(fit(undefined, [], 0), true);
});

test('an any_fit answer below 0.5 means none fit, whatever the tag scores', () => {
  assert.equal(fit(0.3, [0.9]), true);
});

test('with any_fit yes, none fit only when no tag reaches the suggest bar', () => {
  assert.equal(fit(0.8, [0.4, 0.2]), true);
  assert.equal(fit(0.8, [0.6, 0.2]), false);
  assert.equal(fit(0.8, [0.5]), false);
});

test('a missing any_fit answer decides nothing: the bar still applies', () => {
  assert.equal(fit(undefined, [0.6]), false);
  assert.equal(fit(undefined, [0.4, undefined]), true);
});

// --- the config ---

const NAMES = [
  'TAGGING_ENABLED',
  'JEV_MODEL',
  'TAG_APPLY_THRESHOLD',
  'TAG_SUGGEST_THRESHOLD',
  'TAGGING_MAX_TEXT_CHARS',
  'JEV_API_URL',
  'GEMINI_MODEL',
  'GEMINI_API_URL',
  'NEW_TAG_THRESHOLD',
  'TAG_NAME_MAX_CHARS',
  'DESCRIPTION_SOURCE_ARTICLES',
  'ANY_FIT_THRESHOLD',
  'PAGE_THRESHOLD',
  'TAGGING_ACTIVE_DAYS',
  'MAX_TAGS_PER_RUN',
  'DESCRIPTION_DAILY_LIMIT',
];

function withEnv(values: Record<string, string>, fn: () => void) {
  return () => {
    const saved = new Map(NAMES.map((n) => [n, process.env[n]]));
    try {
      for (const n of NAMES) Reflect.deleteProperty(process.env, n);
      Object.assign(process.env, values);
      fn();
    } finally {
      for (const [k, v] of saved) {
        if (v === undefined) Reflect.deleteProperty(process.env, k);
        else process.env[k] = v;
      }
    }
  };
}

test('with no values set the config is the defaults, with tagging off', withEnv({}, () => {
  assert.deepEqual(readTaggingConfig(), {
    enabled: false,
    model: 'jev-1.14.0',
    applyThreshold: 0.7,
    suggestThreshold: 0.5,
    maxTextChars: 60000,
    apiUrl: 'https://api.typesafe.ai',
    geminiModel: 'gemini-3.5-flash-lite',
    geminiApiUrl: 'https://generativelanguage.googleapis.com',
    newTagThreshold: 0.9,
    tagNameMaxChars: 32,
    descriptionSourceArticles: 5,
    anyFitThreshold: 0.5,
    pageThreshold: 0.3,
    activeDays: 30,
    readers: [],
    maxTagsPerRun: 400,
    descriptionDailyLimit: 50,
  });
}));

test(
  'set values are read at call time',
  withEnv({ TAGGING_ENABLED: 'true', TAG_APPLY_THRESHOLD: '0.8', TAG_SUGGEST_THRESHOLD: '0.4', TAGGING_MAX_TEXT_CHARS: '1000' }, () => {
    const config = readTaggingConfig();
    assert.equal(config.enabled, true);
    assert.equal(config.applyThreshold, 0.8);
    assert.equal(config.suggestThreshold, 0.4);
    assert.equal(config.maxTextChars, 1000);
  })
);

for (const [name, value] of [
  ['TAG_APPLY_THRESHOLD', 'high'],
  ['TAG_APPLY_THRESHOLD', '1.5'],
  ['TAG_SUGGEST_THRESHOLD', '0'],
  ['TAG_SUGGEST_THRESHOLD', '-0.2'],
  ['NEW_TAG_THRESHOLD', '1.2'],
  ['NEW_TAG_THRESHOLD', 'sure'],
  ['TAG_NAME_MAX_CHARS', '-1'],
  ['DESCRIPTION_SOURCE_ARTICLES', '-3'],
  ['ANY_FIT_THRESHOLD', '2'],
  ['PAGE_THRESHOLD', '0'],
  ['TAGGING_ACTIVE_DAYS', '-1'],
  ['MAX_TAGS_PER_RUN', '-5'],
  ['DESCRIPTION_DAILY_LIMIT', '-1'],
] as const) {
  test(`${name}=${value} throws TaggingConfigError naming the param`, withEnv({ [name]: value }, () => {
    assert.throws(() => readTaggingConfig(), (error: unknown) => {
      assert.ok(error instanceof TaggingConfigError);
      assert.match(error.message, new RegExp(name));
      return true;
    });
  }));
}

test('a suggest bar at or above the apply bar throws', withEnv({ TAG_APPLY_THRESHOLD: '0.6', TAG_SUGGEST_THRESHOLD: '0.6' }, () => {
  assert.throws(() => readTaggingConfig(), /TAG_SUGGEST_THRESHOLD \(0\.6\) must be below TAG_APPLY_THRESHOLD/);
}));

test('a negative text cap throws', withEnv({ TAGGING_MAX_TEXT_CHARS: '-5' }, () => {
  assert.throws(() => readTaggingConfig(), /TAGGING_MAX_TEXT_CHARS/);
}));

test('isNotPage is a web-page answer below the bar; an unsure, missing or bad answer keeps the tags', () => {
  assert.equal(isNotPage(0.05, 0.3), true);
  assert.equal(isNotPage(0.3, 0.3), false);
  assert.equal(isNotPage(0.5, 0.3), false);
  assert.equal(isNotPage(undefined, 0.3), false);
  assert.equal(isNotPage(Number.NaN, 0.3), false);
});

test('isInactiveReader: a reader not seen for more than activeDays, or with no account, is unused', () => {
  const now = Date.parse('2026-12-01T12:00:00Z');
  const day = 24 * 60 * 60 * 1000;
  assert.equal(isInactiveReader(now - 2 * 60 * 60 * 1000, now, 30), false);
  assert.equal(isInactiveReader(now - 30 * day, now, 30), false);
  assert.equal(isInactiveReader(now - 31 * day, now, 30), true);
  assert.equal(isInactiveReader(Date.parse('2026-03-11T03:11:41Z'), now, 30), true);
  assert.equal(isInactiveReader(undefined, now, 30), true);
});

test('isListedReader: an empty list tags every reader, a list only the readers it names', () => {
  assert.equal(isListedReader('u1', []), true);
  assert.equal(isListedReader('u1', ['u1']), true);
  assert.equal(isListedReader('u2', ['u1']), false);
});

test(
  'TAGGING_READERS is read as a list of uids, blanks and spaces dropped',
  withEnv({ TAGGING_READERS: ' u1, ,u2 ' }, () => {
    assert.deepEqual(readTaggingConfig().readers, ['u1', 'u2']);
  })
);

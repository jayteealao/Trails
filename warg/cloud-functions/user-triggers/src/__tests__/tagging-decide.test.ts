import test from 'node:test';
import assert from 'node:assert/strict';
import { TaggingConfigError, readTaggingConfig } from '../tagging/config.js';
import { decideTag, taggingStartGate } from '../tagging/decide.js';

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

test('the kill switch is checked first: a disabled run skips even with no text and no vocabulary', () => {
  assert.deepEqual(taggingStartGate({ enabled: false }, undefined, 0), { skip: 'disabled' });
  assert.deepEqual(taggingStartGate({ enabled: false }, READABLE, 3), { skip: 'disabled' });
});

test('with no successful readability entry or no gs:// path the run skips before the vocabulary', () => {
  assert.deepEqual(taggingStartGate({ enabled: true }, {}, 0), { skip: 'no_readability_text' });
  assert.deepEqual(
    taggingStartGate({ enabled: true }, { archives: { readability: { status: 'failed', gcs_path: 'gs://b/p' } } }, 3),
    { skip: 'no_readability_text' }
  );
  assert.deepEqual(
    taggingStartGate({ enabled: true }, { archives: { readability: { status: 'success' } } }, 3),
    { skip: 'no_readability_text' }
  );
});

test('an empty vocabulary skips; otherwise the run goes ahead with the text path', () => {
  assert.deepEqual(taggingStartGate({ enabled: true }, READABLE, 0), { skip: 'empty_vocabulary' });
  assert.deepEqual(taggingStartGate({ enabled: true }, READABLE, 2), {
    run: true,
    gcsPath: 'gs://bucket/archives/a/readability/output.md.gz',
  });
});

// --- the config ---

const NAMES = ['TAGGING_ENABLED', 'JEV_MODEL', 'TAG_APPLY_THRESHOLD', 'TAG_SUGGEST_THRESHOLD', 'TAGGING_MAX_TEXT_CHARS', 'JEV_API_URL'];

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

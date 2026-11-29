import test from 'node:test';
import assert from 'node:assert/strict';
import {
  GeminiRejectedError,
  GeminiUnavailableError,
  askGemini,
  type GeminiRequest,
} from '../tagging/gemini-client.js';

// The Gemini client against a scripted fetch: each call is recorded and
// answered by the next scripted step (a response, a thrown error, or a hang
// until abort). Reply bodies are synthetic, shaped per the documented
// generateContent reply.

const KEY = 'test-gemini-key-value';

type Step = { status: number; body: string } | { throws: Error } | 'hang';

interface Call {
  url: string;
  headers: Record<string, string>;
  body: unknown;
}

function scripted(steps: Step[]): { fetchImpl: typeof fetch; calls: Call[] } {
  const calls: Call[] = [];
  const queue = [...steps];
  const fetchImpl: typeof fetch = async (input, init) => {
    const headers: Record<string, string> = {};
    new Headers(init?.headers).forEach((value, name) => {
      headers[name] = value;
    });
    calls.push({ url: String(input), headers, body: typeof init?.body === 'string' ? JSON.parse(init.body) : undefined });
    const next = queue.shift();
    if (!next) throw new Error('unexpected fetch');
    if (next === 'hang') {
      return new Promise<Response>((_resolve, reject) => {
        init?.signal?.addEventListener('abort', () => reject(new Error('aborted')));
      });
    }
    if ('throws' in next) throw next.throws;
    return new Response(next.body, { status: next.status });
  };
  return { fetchImpl, calls };
}

const config = {
  apiUrl: 'https://gemini.test/',
  apiKey: KEY,
  model: 'gemini-3.5-flash-lite',
  timeoutMs: 50,
  maxAttempts: 3,
  backoffMs: 0,
};

const request: GeminiRequest = {
  systemInstruction: 'Reply with JSON only.',
  userText: '<article>\nTitle: T\n\nbody\n</article>',
  schema: { type: 'object', properties: { tag: { type: 'string' } }, required: ['tag'] },
};

const reply = (text: string, finishReason = 'STOP') => ({
  status: 200,
  body: JSON.stringify({
    candidates: [{ content: { role: 'model', parts: [{ text }] }, finishReason }],
    usageMetadata: { promptTokenCount: 120, candidatesTokenCount: 14 },
  }),
});

test('one POST to generateContent with the key in a header, the schema and no sampling params', async () => {
  const { fetchImpl, calls } = scripted([reply('{"tag":"zig"}')]);
  const answer = await askGemini(config, request, fetchImpl);

  assert.equal(calls.length, 1);
  const call = calls[0];
  assert.ok(call);
  assert.equal(call.url, 'https://gemini.test/v1beta/models/gemini-3.5-flash-lite:generateContent');
  assert.ok(!call.url.includes(KEY));
  assert.equal(call.headers['x-goog-api-key'], KEY);
  assert.deepEqual(call.body, {
    systemInstruction: { parts: [{ text: request.systemInstruction }] },
    contents: [{ role: 'user', parts: [{ text: request.userText }] }],
    generationConfig: {
      responseMimeType: 'application/json',
      responseJsonSchema: request.schema,
      thinkingConfig: { thinkingLevel: 'MINIMAL' },
    },
  });
  const generation = JSON.stringify(call.body);
  for (const name of ['temperature', 'topP', 'topK', 'thinkingBudget']) assert.ok(!generation.includes(name));

  assert.deepEqual(answer, {
    text: '{"tag":"zig"}',
    finishReason: 'STOP',
    usage: { promptTokens: 120, outputTokens: 14 },
    status: 200,
    retries: 0,
    latencyMs: answer.latencyMs,
  });
});

test('a 503 then a 200 answers with one retry', async () => {
  const { fetchImpl, calls } = scripted([{ status: 503, body: 'busy' }, reply('{}')]);
  const answer = await askGemini(config, request, fetchImpl);
  assert.equal(calls.length, 2);
  assert.equal(answer.retries, 1);
});

test('429 on every attempt throws GeminiUnavailableError after three attempts', async () => {
  const { fetchImpl, calls } = scripted([
    { status: 429, body: 'slow down' },
    { status: 429, body: 'slow down' },
    { status: 429, body: 'slow down' },
  ]);
  await assert.rejects(askGemini(config, request, fetchImpl), (error: unknown) => {
    assert.ok(error instanceof GeminiUnavailableError);
    assert.equal(error.status, 429);
    assert.equal(error.retries, 2);
    return true;
  });
  assert.equal(calls.length, 3);
});

test('a hang on every attempt is a timeout', async () => {
  const { fetchImpl } = scripted(['hang', 'hang', 'hang']);
  await assert.rejects(askGemini(config, request, fetchImpl), (error: unknown) => {
    assert.ok(error instanceof GeminiUnavailableError);
    assert.equal(error.status, 'timeout');
    return true;
  });
});

test('a 400 throws GeminiRejectedError at once, with no retry', async () => {
  const { fetchImpl, calls } = scripted([{ status: 400, body: 'bad schema' }]);
  await assert.rejects(askGemini(config, request, fetchImpl), (error: unknown) => {
    assert.ok(error instanceof GeminiRejectedError);
    assert.equal(error.status, 400);
    return true;
  });
  assert.equal(calls.length, 1);
});

test('a blocked prompt and a SAFETY stop are replies, not errors', async () => {
  const blocked = scripted([{ status: 200, body: JSON.stringify({ promptFeedback: { blockReason: 'SAFETY' } }) }]);
  const blockedAnswer = await askGemini(config, request, blocked.fetchImpl);
  assert.equal(blockedAnswer.blocked, 'SAFETY');
  assert.equal(blockedAnswer.text, undefined);

  const safety = scripted([reply('{"tag":"x"', 'SAFETY')]);
  const safetyAnswer = await askGemini(config, request, safety.fetchImpl);
  assert.equal(safetyAnswer.finishReason, 'SAFETY');
});

test('no error message carries the key, even when the service echoes it', async () => {
  const echo = `invalid key ${KEY}`;
  const rejected = scripted([{ status: 403, body: echo }]);
  await assert.rejects(askGemini(config, request, rejected.fetchImpl), (error: unknown) => {
    assert.ok(error instanceof Error);
    assert.ok(!error.message.includes(KEY));
    return true;
  });
  const network = scripted([{ throws: new Error(echo) }, { throws: new Error(echo) }, { throws: new Error(echo) }]);
  await assert.rejects(askGemini(config, request, network.fetchImpl), (error: unknown) => {
    assert.ok(error instanceof GeminiUnavailableError);
    assert.equal(error.status, 'network');
    assert.ok(!error.message.includes(KEY));
    return true;
  });
});

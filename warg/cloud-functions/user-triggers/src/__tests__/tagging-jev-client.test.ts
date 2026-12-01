import test from 'node:test';
import assert from 'node:assert/strict';
import { isTooLong, JevRejectedError, JevUnavailableError, askJev, type JevRequest } from '../tagging/jev-client.js';

// The Jev client against a scripted fetch: each call is recorded and answered
// by the next scripted step (a response, a thrown error, or a hang until abort).

const KEY = 'test-typesafe-key-value';

type Step = { status: number; body: string } | { throws: Error } | 'hang';

interface Call {
  url: string;
  method: string | undefined;
  headers: unknown;
  body: unknown;
}

function scripted(steps: Step[]): { fetchImpl: typeof fetch; calls: Call[] } {
  const calls: Call[] = [];
  const queue = [...steps];
  const fetchImpl: typeof fetch = async (input, init) => {
    calls.push({
      url: String(input),
      method: init?.method,
      headers: init?.headers,
      body: typeof init?.body === 'string' ? JSON.parse(init.body) : init?.body,
    });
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

const config = { apiUrl: 'https://jev.test/', apiKey: KEY, timeoutMs: 50, maxAttempts: 3, backoffMs: 0 };

const request: JevRequest = {
  model: 'jev-1.14.0',
  state: { article: { title: 'T', text: 'body' } },
  questions: {
    tag_0: { type: 'noul', instructions: 'Does the tag "a" fit `article`?', criteria: { true: 'yes', false: 'no' } },
    tag_1: { type: 'noul', instructions: 'Does the tag "b" fit `article`?', criteria: { true: 'yes', false: 'no' } },
  },
};

const ok = (answers: Record<string, unknown>) => ({
  status: 200,
  body: JSON.stringify({ answers, usage: { input_tokens: 42 } }),
});

test('a 200 answers with the probabilities after one POST to /v1/systemone with the key and the request', async () => {
  const { fetchImpl, calls } = scripted([ok({ tag_0: { noul: 0.9 }, tag_1: { noul: 0.1 } })]);
  const answer = await askJev(config, request, fetchImpl);
  assert.deepEqual(answer.answers, { tag_0: 0.9, tag_1: 0.1 });
  assert.deepEqual(answer.usage, { inputTokens: 42 });
  assert.equal(answer.status, 200);
  assert.equal(answer.retries, 0);
  assert.deepEqual(calls, [
    {
      url: 'https://jev.test/v1/systemone',
      method: 'POST',
      headers: { 'Content-Type': 'application/json', Authorization: `Bearer ${KEY}` },
      body: { model: request.model, state: request.state, questions: request.questions },
    },
  ]);
});

test('a 529 then a 200 succeeds with one retry', async () => {
  const { fetchImpl, calls } = scripted([{ status: 529, body: 'overloaded' }, ok({ tag_0: { noul: 0.5 } })]);
  const answer = await askJev(config, request, fetchImpl);
  assert.equal(answer.retries, 1);
  assert.deepEqual(answer.answers, { tag_0: 0.5 });
  assert.equal(calls.length, 2);
});

test('three 529s throw JevUnavailableError with the status after three attempts', async () => {
  const busy = { status: 529, body: 'overloaded' };
  const { fetchImpl, calls } = scripted([busy, busy, busy]);
  await assert.rejects(askJev(config, request, fetchImpl), (error: unknown) => {
    assert.ok(error instanceof JevUnavailableError);
    assert.equal(error.status, 529);
    assert.equal(error.retries, 2);
    return true;
  });
  assert.equal(calls.length, 3);
});

test('429, 408 and 503 are retried', async () => {
  const { fetchImpl, calls } = scripted([
    { status: 429, body: '' },
    { status: 408, body: '' },
    { status: 503, body: '' },
  ]);
  await assert.rejects(askJev(config, request, fetchImpl), JevUnavailableError);
  assert.equal(calls.length, 3);
});

test('an attempt with no reply within the timeout is aborted and reported as timeout', async () => {
  const { fetchImpl, calls } = scripted(['hang', 'hang', 'hang']);
  await assert.rejects(askJev(config, request, fetchImpl), (error: unknown) => {
    assert.ok(error instanceof JevUnavailableError);
    assert.equal(error.status, 'timeout');
    return true;
  });
  assert.equal(calls.length, 3);
});

test('a dropped connection is retried and reported as network', async () => {
  const { fetchImpl } = scripted([{ throws: new Error('ECONNRESET') }, { throws: new Error('ECONNRESET') }, { throws: new Error('ECONNRESET') }]);
  await assert.rejects(askJev(config, request, fetchImpl), (error: unknown) => {
    assert.ok(error instanceof JevUnavailableError);
    assert.equal(error.status, 'network');
    return true;
  });
});

test('a 400 throws JevRejectedError at once, with no retry', async () => {
  const { fetchImpl, calls } = scripted([{ status: 400, body: '{"error":"too many questions"}' }]);
  await assert.rejects(askJev(config, request, fetchImpl), (error: unknown) => {
    assert.ok(error instanceof JevRejectedError);
    assert.equal(error.status, 400);
    assert.match(error.message, /too many questions/);
    return true;
  });
  assert.equal(calls.length, 1);
});

test('an answer under a key that was not sent, or with a noul that is not a number in [0, 1], is dropped', async () => {
  const { fetchImpl } = scripted([
    ok({ tag_0: { noul: 'high' }, tag_1: { noul: 1.5 }, pwned: { noul: 0.99 }, tag_9: { noul: 0.8 } }),
  ]);
  const answer = await askJev(config, request, fetchImpl);
  assert.deepEqual(answer.answers, {});
});

test('the key never appears in an error message, even when the service echoes it', async () => {
  const echo = { status: 401, body: `bad key ${KEY}` };
  const { fetchImpl } = scripted([echo]);
  await assert.rejects(askJev(config, request, fetchImpl), (error: unknown) => {
    assert.ok(error instanceof JevRejectedError);
    assert.ok(!error.message.includes(KEY));
    assert.ok(!JSON.stringify(error).includes(KEY));
    return true;
  });
  const busy = { status: 503, body: `retry later ${KEY}` };
  const second = scripted([busy, busy, busy]);
  await assert.rejects(askJev(config, request, second.fetchImpl), (error: unknown) => {
    assert.ok(error instanceof Error && !error.message.includes(KEY));
    return true;
  });
});

test('isTooLong is a 400 whose body names max_tokens_exceeded, and nothing else', () => {
  assert.equal(isTooLong(new JevRejectedError(400, '{"detail":{"code":"max_tokens_exceeded"}}', 0, 1)), true);
  assert.equal(isTooLong(new JevRejectedError(400, '{"detail":"bad criteria"}', 0, 1)), false);
  assert.equal(isTooLong(new JevRejectedError(402, 'max_tokens_exceeded', 0, 1)), false);
  assert.equal(isTooLong(new JevUnavailableError(529, 'max_tokens_exceeded', 0, 1)), false);
  assert.equal(isTooLong(new Error('max_tokens_exceeded')), false);
});

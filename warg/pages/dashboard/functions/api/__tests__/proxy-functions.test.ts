import { describe, it, expect, vi, beforeEach } from 'vitest';

// --- Mock helpers ---

function createMockFetcher(handler: (input: any, init?: RequestInit) => Promise<Response>) {
  return { fetch: vi.fn(handler) };
}

function jsonResponse(data: unknown, status = 200): Response {
  return new Response(JSON.stringify(data), {
    status,
    headers: { 'Content-Type': 'application/json' },
  });
}

function errorResponse(text: string, status: number): Response {
  return new Response(text, { status });
}

function createRequest(url: string, options?: RequestInit): Request {
  return new Request(url, options);
}

function mockCall(fetchMock: { mock: { calls: unknown[][] } }, index = 0): [any, any] {
  return (fetchMock.mock.calls[index] ?? []) as [any, any];
}

// --- Stats proxy ---

describe('stats proxy', () => {
  it('forwards to LOGGER service binding with correct path and API key', async () => {
    const mockLogger = createMockFetcher(async () => jsonResponse({ total: 42 }));
    const env = { LOGGER: mockLogger, INTERNAL_API_KEY: 'test-key' } as any;

    const { onRequestGet } = await import('../stats.js');
    const request = createRequest('https://dashboard.example.com/api/stats');

    const response = await onRequestGet({ env, request, params: {} } as any);
    const data = (await response.json()) as { total: number };

    expect(data).toEqual({ total: 42 });
    expect(mockLogger.fetch).toHaveBeenCalledOnce();

    const [url, init] = mockCall(mockLogger.fetch);
    expect(url).toBe('https://logger/stats');
    expect((init.headers as Record<string, string>)['X-Internal-API-Key']).toBe('test-key');
  });

  it('returns error response when logger fails', async () => {
    const mockLogger = createMockFetcher(async () => errorResponse('Internal error', 500));
    const env = { LOGGER: mockLogger, INTERNAL_API_KEY: 'test-key' } as any;

    const { onRequestGet } = await import('../stats.js');
    const request = createRequest('https://dashboard.example.com/api/stats');

    const response = await onRequestGet({ env, request, params: {} } as any);

    expect(response.status).toBe(500);
    const data = (await response.json()) as { error: string };
    expect(data.error).toContain('Internal error');
  });
});

// --- Requests proxy ---

describe('requests proxy', () => {
  it('forwards query params to logger service binding', async () => {
    const mockLogger = createMockFetcher(async () => jsonResponse({ requests: [] }));
    const env = { LOGGER: mockLogger, INTERNAL_API_KEY: 'key' } as any;

    const { onRequestGet } = await import('../requests.js');
    const request = createRequest('https://dashboard.example.com/api/requests?domain=example.com&status=done&q=test&from=2026-01-01&to=2026-02-01&limit=10&offset=5');

    await onRequestGet({ env, request, params: {} } as any);

    const [url] = mockCall(mockLogger.fetch);
    const parsedUrl = new URL(url);
    expect(parsedUrl.pathname).toBe('/requests');
    expect(parsedUrl.searchParams.get('domain')).toBe('example.com');
    expect(parsedUrl.searchParams.get('status')).toBe('done');
    expect(parsedUrl.searchParams.get('q')).toBe('test');
    expect(parsedUrl.searchParams.get('from')).toBe('2026-01-01');
    expect(parsedUrl.searchParams.get('to')).toBe('2026-02-01');
    expect(parsedUrl.searchParams.get('limit')).toBe('10');
    expect(parsedUrl.searchParams.get('offset')).toBe('5');
  });

  it('omits unset query params', async () => {
    const mockLogger = createMockFetcher(async () => jsonResponse({ requests: [] }));
    const env = { LOGGER: mockLogger, INTERNAL_API_KEY: 'key' } as any;

    const { onRequestGet } = await import('../requests.js');
    const request = createRequest('https://dashboard.example.com/api/requests');

    await onRequestGet({ env, request, params: {} } as any);

    const [url] = mockCall(mockLogger.fetch);
    const parsedUrl = new URL(url);
    expect(parsedUrl.searchParams.has('domain')).toBe(false);
    expect(parsedUrl.searchParams.has('status')).toBe(false);
  });
});

// --- Request detail proxy ---

describe('[id] proxy', () => {
  it('forwards request ID in path', async () => {
    const mockLogger = createMockFetcher(async () => jsonResponse({ requestId: 'abc123' }));
    const env = { LOGGER: mockLogger, INTERNAL_API_KEY: 'key' } as any;

    const { onRequestGet } = await import('../[id].js');
    const request = createRequest('https://dashboard.example.com/api/abc123');

    await onRequestGet({ env, request, params: { id: 'abc123' } } as any);

    const [url] = mockCall(mockLogger.fetch);
    expect(url).toBe('https://logger/request/abc123');
  });

  it('returns 400 for missing request ID', async () => {
    const mockLogger = createMockFetcher(async () => jsonResponse({}));
    const env = { LOGGER: mockLogger, INTERNAL_API_KEY: 'key' } as any;

    const { onRequestGet } = await import('../[id].js');
    const request = createRequest('https://dashboard.example.com/api/');

    const response = await onRequestGet({ env, request, params: {} } as any);
    expect(response.status).toBe(400);
  });
});

// --- Begin proxy ---

describe('begin proxy', () => {
  beforeEach(() => {
    vi.restoreAllMocks();
  });

  it('enqueues article via dashboard-api when request_id is absent', async () => {
    const mockGateway = createMockFetcher(async () => jsonResponse({ requestId: 'unused' }));
    const env = {
      GATEWAY: mockGateway,
      DASHBOARD_API_URL: 'https://dashboard-api.example.com',
      DASHBOARD_API_KEY: 'dash-key',
      INTERNAL_API_KEY: 'internal-key',
    } as any;

    const fetchMock = vi.spyOn(globalThis, 'fetch').mockImplementation(async (input: any, init?: any) => {
      const url = String(input);
      if (url === 'https://dashboard-api.example.com/articles/enqueue') {
        expect(init?.method).toBe('POST');
        const headers = new Headers(init?.headers as HeadersInit);
        expect(headers.get('X-Internal-API-Key')).toBe('dash-key');
        expect(JSON.parse(String(init?.body))).toEqual({ url: 'https://example.com' });
        return jsonResponse({ itemId: 'item12345', queued: true, existed: false }, 201);
      }
      return errorResponse('Unexpected URL', 500);
    });

    const { onRequestPost } = await import('../begin.js');
    const request = createRequest('https://dashboard.example.com/api/begin', {
      method: 'POST',
      body: JSON.stringify({ url: 'https://example.com' }),
      headers: { 'Content-Type': 'application/json' },
    });

    const response = await onRequestPost({ env, request, params: {} } as any);
    const data = (await response.json()) as { requestId: string; itemId: string; queued: boolean; started: boolean };

    expect(response.status).toBe(200);
    expect(data).toMatchObject({
      requestId: 'item12345',
      itemId: 'item12345',
      queued: true,
      started: false,
    });
    expect(fetchMock).toHaveBeenCalledOnce();
    expect(mockGateway.fetch).not.toHaveBeenCalled();
  });

  it('bootstraps, starts gateway, then marks processing when request_id is present', async () => {
    const mockGateway = createMockFetcher(async () => jsonResponse({ requestId: 'abc12345' }, 201));
    const env = {
      GATEWAY: mockGateway,
      DASHBOARD_API_URL: 'https://dashboard-api.example.com',
      DASHBOARD_API_KEY: 'dash-key',
      INTERNAL_API_KEY: 'internal-key',
    } as any;

    const fetchMock = vi.spyOn(globalThis, 'fetch').mockImplementation(async (input: any, _init?: any) => {
      const url = String(input);
      if (url === 'https://dashboard-api.example.com/articles/abc12345/bootstrap') {
        return jsonResponse({
          itemId: 'abc12345',
          canonicalItemId: 'abc12345',
          created: false,
          patched: true,
        });
      }
      if (url === 'https://dashboard-api.example.com/articles/abc12345/mark-processing') {
        return jsonResponse({
          itemId: 'abc12345',
          canonicalItemId: 'abc12345',
          requestId: 'abc12345',
          updated: true,
        });
      }
      return errorResponse('Unexpected URL', 500);
    });

    const { onRequestPost } = await import('../begin.js');
    const request = createRequest('https://dashboard.example.com/api/begin', {
      method: 'POST',
      body: JSON.stringify({ url: 'https://example.com', request_id: 'abc12345' }),
      headers: { 'Content-Type': 'application/json' },
    });

    const response = await onRequestPost({ env, request, params: {} } as any);
    const data = (await response.json()) as { requestId: string; itemId: string; queued: boolean; started: boolean };

    expect(response.status).toBe(200);
    expect(data).toMatchObject({
      requestId: 'abc12345',
      itemId: 'abc12345',
      queued: false,
      started: true,
    });

    expect(fetchMock).toHaveBeenCalledTimes(2);
    const [gatewayUrl, gatewayInit] = mockCall(mockGateway.fetch);
    expect(gatewayUrl).toBe('https://gateway/begin');
    expect(gatewayInit.method).toBe('POST');
    expect((gatewayInit.headers as Record<string, string>)['X-Internal-API-Key']).toBe('internal-key');
    expect((gatewayInit.headers as Record<string, string>)['X-API-Key']).toBeUndefined();
    expect(JSON.parse(String(gatewayInit.body))).toEqual({
      url: 'https://example.com',
      request_id: 'abc12345',
    });
  });

  it('uses canonicalItemId from bootstrap as gateway request_id', async () => {
    const mockGateway = createMockFetcher(async () => jsonResponse({ requestId: 'canon99999' }, 201));
    const env = {
      GATEWAY: mockGateway,
      DASHBOARD_API_URL: 'https://dashboard-api.example.com',
      DASHBOARD_API_KEY: 'dash-key',
      INTERNAL_API_KEY: 'internal-key',
    } as any;

    vi.spyOn(globalThis, 'fetch').mockImplementation(async (input: any) => {
      const url = String(input);
      if (url === 'https://dashboard-api.example.com/articles/user12345/bootstrap') {
        return jsonResponse({
          itemId: 'user12345',
          canonicalItemId: 'canon99999',
          created: false,
          patched: true,
        });
      }
      if (url === 'https://dashboard-api.example.com/articles/user12345/mark-processing') {
        return jsonResponse({
          itemId: 'user12345',
          canonicalItemId: 'canon99999',
          requestId: 'canon99999',
          updated: true,
        });
      }
      return errorResponse('Unexpected URL', 500);
    });

    const { onRequestPost } = await import('../begin.js');
    const request = createRequest('https://dashboard.example.com/api/begin', {
      method: 'POST',
      body: JSON.stringify({ url: 'https://example.com', request_id: 'user12345' }),
      headers: { 'Content-Type': 'application/json' },
    });

    const response = await onRequestPost({ env, request, params: {} } as any);
    const data = (await response.json()) as {
      requestId: string;
      itemId: string;
      canonicalItemId: string;
    };

    expect(response.status).toBe(200);
    expect(data).toMatchObject({
      requestId: 'canon99999',
      itemId: 'user12345',
      canonicalItemId: 'canon99999',
    });

    const [, gatewayInit] = mockCall(mockGateway.fetch);
    expect(JSON.parse(String(gatewayInit.body))).toEqual({
      url: 'https://example.com',
      request_id: 'canon99999',
    });
  });

  it('skips gateway start when bootstrap links to an existing canonical article', async () => {
    const mockGateway = createMockFetcher(async () => jsonResponse({ requestId: 'unused' }, 201));
    const env = {
      GATEWAY: mockGateway,
      DASHBOARD_API_URL: 'https://dashboard-api.example.com',
      DASHBOARD_API_KEY: 'dash-key',
      INTERNAL_API_KEY: 'internal-key',
    } as any;

    const fetchMock = vi.spyOn(globalThis, 'fetch').mockImplementation(async (input: any) => {
      const url = String(input);
      if (url === 'https://dashboard-api.example.com/articles/user12345/bootstrap') {
        return jsonResponse({
          itemId: 'user12345',
          canonicalItemId: 'canon99999',
          created: false,
          patched: false,
          linkedExisting: true,
          shouldStart: false,
          existingRequestId: 'canon99999',
        });
      }
      return errorResponse('Unexpected URL', 500);
    });

    const { onRequestPost } = await import('../begin.js');
    const request = createRequest('https://dashboard.example.com/api/begin', {
      method: 'POST',
      body: JSON.stringify({ url: 'https://example.com', request_id: 'user12345' }),
      headers: { 'Content-Type': 'application/json' },
    });

    const response = await onRequestPost({ env, request, params: {} } as any);
    const data = (await response.json()) as {
      requestId: string;
      itemId: string;
      canonicalItemId: string;
      started: boolean;
      reused: boolean;
      linkedExisting: boolean;
    };

    expect(response.status).toBe(200);
    expect(data).toMatchObject({
      requestId: 'canon99999',
      itemId: 'user12345',
      canonicalItemId: 'canon99999',
      started: false,
      reused: true,
      linkedExisting: true,
    });
    expect(fetchMock).toHaveBeenCalledOnce();
    expect(mockGateway.fetch).not.toHaveBeenCalled();
  });

  it('fails when gateway returns workflow trigger warning', async () => {
    const mockGateway = createMockFetcher(async () =>
      jsonResponse({ requestId: 'abc12345', warning: 'Workflow trigger failed' }, 202)
    );
    const env = {
      GATEWAY: mockGateway,
      DASHBOARD_API_URL: 'https://dashboard-api.example.com',
      DASHBOARD_API_KEY: 'dash-key',
      INTERNAL_API_KEY: 'internal-key',
    } as any;

    const fetchMock = vi.spyOn(globalThis, 'fetch').mockImplementation(async (input: any) => {
      const url = String(input);
      if (url === 'https://dashboard-api.example.com/articles/abc12345/bootstrap') {
        return jsonResponse({
          itemId: 'abc12345',
          canonicalItemId: 'abc12345',
          created: false,
          patched: true,
        });
      }
      if (url === 'https://dashboard-api.example.com/articles/abc12345/mark-processing') {
        return errorResponse('mark-processing should not be called', 500);
      }
      return errorResponse('Unexpected URL', 500);
    });

    const { onRequestPost } = await import('../begin.js');
    const request = createRequest('https://dashboard.example.com/api/begin', {
      method: 'POST',
      body: JSON.stringify({ url: 'https://example.com', request_id: 'abc12345' }),
      headers: { 'Content-Type': 'application/json' },
    });

    const response = await onRequestPost({ env, request, params: {} } as any);
    const data = (await response.json()) as { error: string };

    expect(response.status).toBe(502);
    expect(data.error).toContain('workflow did not start');
    expect(fetchMock).toHaveBeenCalledOnce();
  });
});

// --- SSE stream proxy ---

describe('stream/[id] proxy', () => {
  it('forwards request ID and returns SSE content-type', async () => {
    const sseBody = new ReadableStream();
    const mockLogger = createMockFetcher(async () =>
      new Response(sseBody, {
        status: 200,
        headers: { 'Content-Type': 'text/event-stream' },
      })
    );
    const env = { LOGGER: mockLogger, INTERNAL_API_KEY: 'key' } as any;

    const { onRequestGet } = await import('../stream/[id].js');
    const request = createRequest('https://dashboard.example.com/api/stream/abc123');

    const response = await onRequestGet({ env, request, params: { id: 'abc123' } } as any);

    expect(response.status).toBe(200);
    expect(response.headers.get('Content-Type')).toBe('text/event-stream');

    const [url] = mockCall(mockLogger.fetch);
    expect(url).toBe('https://logger/request/abc123/stream');
  });

  it('forwards Last-Event-ID header for reconnection', async () => {
    const mockLogger = createMockFetcher(async () =>
      new Response(new ReadableStream(), {
        status: 200,
        headers: { 'Content-Type': 'text/event-stream' },
      })
    );
    const env = { LOGGER: mockLogger, INTERNAL_API_KEY: 'key' } as any;

    const { onRequestGet } = await import('../stream/[id].js');
    const request = createRequest('https://dashboard.example.com/api/stream/abc123', {
      headers: { 'Last-Event-ID': '42' },
    });

    await onRequestGet({ env, request, params: { id: 'abc123' } } as any);

    const [, init] = mockCall(mockLogger.fetch);
    expect(init.headers['Last-Event-ID']).toBe('42');
  });

  it('returns 404 when logger reports not found', async () => {
    const mockLogger = createMockFetcher(async () =>
      errorResponse('{"error":"Request not found"}', 404)
    );
    const env = { LOGGER: mockLogger, INTERNAL_API_KEY: 'key' } as any;

    const { onRequestGet } = await import('../stream/[id].js');
    const request = createRequest('https://dashboard.example.com/api/stream/missing');

    const response = await onRequestGet({ env, request, params: { id: 'missing' } } as any);

    expect(response.status).toBe(404);
  });

  it('returns 400 for missing request ID', async () => {
    const mockLogger = createMockFetcher(async () => jsonResponse({}));
    const env = { LOGGER: mockLogger, INTERNAL_API_KEY: 'key' } as any;

    const { onRequestGet } = await import('../stream/[id].js');
    const request = createRequest('https://dashboard.example.com/api/stream/');

    const response = await onRequestGet({ env, request, params: {} } as any);
    expect(response.status).toBe(400);
  });
});

// --- Batch proxy ---

describe('batch proxy', () => {
  it('POSTs to logger service binding', async () => {
    const mockLogger = createMockFetcher(async () => jsonResponse({ requests: [{ requestId: 'a' }] }));
    const env = { LOGGER: mockLogger, INTERNAL_API_KEY: 'key' } as any;

    const { onRequestPost } = await import('../batch.js');
    const request = createRequest('https://dashboard.example.com/api/batch', {
      method: 'POST',
      body: JSON.stringify({ requestIds: ['a', 'b'] }),
      headers: { 'Content-Type': 'application/json' },
    });

    const response = await onRequestPost({ env, request, params: {} } as any);
    const data = (await response.json()) as { requests: Array<{ requestId: string }> };

    expect(data.requests).toHaveLength(1);

    const [url, init] = mockCall(mockLogger.fetch);
    expect(url).toBe('https://logger/requests/batch');
    expect(init.method).toBe('POST');
    expect((init.headers as Record<string, string>)['X-Internal-API-Key']).toBe('key');
  });
});

// --- Inbox API ---

describe('inbox proxy', () => {
  beforeEach(() => {
    vi.restoreAllMocks();
  });

  it('merges logger + dashboard api results into inbox payload', async () => {
    const mockLogger = createMockFetcher(async () => jsonResponse({
      requests: [{ requestId: 'r1', url: 'https://a.com', stage: 'failed' }],
    }));
    const env = {
      LOGGER: mockLogger,
      DASHBOARD_API_URL: 'https://dashboard-api.example.com',
      DASHBOARD_API_KEY: 'dash-key',
      INTERNAL_API_KEY: 'internal-key',
    } as any;

    const fetchMock = vi.spyOn(globalThis, 'fetch').mockImplementation(async (input: any) => {
      const url = String(input);
      const parsed = new URL(url);
      if (parsed.pathname.endsWith('/stats/completed-today')) {
        return jsonResponse({ completedToday: 1, since: '2026-11-08T00:00:00.000Z' });
      }
      const filter = parsed.searchParams.get('filter');
      if (filter === 'failed') return jsonResponse({ articles: [{ item_id: 'a1' }] });
      if (filter === 'incomplete') return jsonResponse({ articles: [{ item_id: 'a2' }] });
      if (filter === 'processing') return jsonResponse({ articles: [{ item_id: 'a3' }] });
      return jsonResponse({ articles: [{ item_id: 'a4', created_at: new Date().toISOString() }] });
    });

    const { onRequestGet } = await import('../inbox.js');
    const request = createRequest('https://dashboard.example.com/api/inbox');
    const response = await onRequestGet({ env, request, params: {} } as any);
    const data = (await response.json()) as {
      needsAttention: {
        failedRequests: unknown[];
        failedArticles: unknown[];
        incompleteArticles: unknown[];
      };
      inProgress: { processingArticles: unknown[] };
    };

    expect(response.status).toBe(200);
    expect(data.needsAttention.failedRequests).toHaveLength(1);
    expect(data.needsAttention.failedArticles).toHaveLength(1);
    expect(data.needsAttention.incompleteArticles).toHaveLength(1);
    expect(data.inProgress.processingArticles).toHaveLength(1);
    expect(fetchMock).toHaveBeenCalled();
  });

  // Three articles completed moments ago: a rolling 24 h count over them
  // would give 3, so a different answer proves the count is passed through.
  const SINCE = '2026-11-08T00:00:00.000Z';

  function setupInbox(completedToday: () => Response) {
    const env = {
      LOGGER: createMockFetcher(async () => jsonResponse({ requests: [] })),
      DASHBOARD_API_URL: 'https://dashboard-api.example.com',
      DASHBOARD_API_KEY: 'dash-key',
      INTERNAL_API_KEY: 'internal-key',
    };
    const now = new Date().toISOString();
    const fetchMock = vi.spyOn(globalThis, 'fetch').mockImplementation(async (input: RequestInfo | URL) => {
      const parsed = new URL(String(input));
      if (parsed.pathname.endsWith('/stats/completed-today')) return completedToday();
      if (parsed.searchParams.get('filter') === 'complete') {
        return jsonResponse({
          articles: [
            { item_id: 'c1', created_at: now },
            { item_id: 'c2', created_at: now },
            { item_id: 'c3', created_at: now },
          ],
        });
      }
      return jsonResponse({ articles: [] });
    });
    return { env, fetchMock };
  }

  async function runInbox(env: ReturnType<typeof setupInbox>['env']) {
    const { onRequestGet } = await import('../inbox.js');
    const request = createRequest('https://dashboard.example.com/api/inbox');
    // sdlc-debt: a partial Pages context, cast like the other cases of this file; a typed context builder would remove it.
    return onRequestGet({ env, request, params: {} } as any);
  }

  it('passes the completed-today count from the dashboard api through unchanged', async () => {
    const { env, fetchMock } = setupInbox(() => jsonResponse({ completedToday: 7, since: SINCE }));

    const response = await runInbox(env);
    const data = (await response.json()) as { counts: { completedToday: number } };

    expect(response.status).toBe(200);
    expect(data.counts.completedToday).toBe(7);

    const calls = fetchMock.mock.calls.filter(
      ([input]) => new URL(String(input)).pathname === '/stats/completed-today'
    );
    expect(calls).toHaveLength(1);
    const [input, init] = calls[0] ?? [];
    expect(new URL(String(input)).origin).toBe('https://dashboard-api.example.com');
    expect(new Headers(init?.headers).get('X-Internal-API-Key')).toBe('dash-key');
  });

  it('shows a zero count from the dashboard api even when recent rows exist', async () => {
    const { env } = setupInbox(() => jsonResponse({ completedToday: 0, since: SINCE }));

    const response = await runInbox(env);
    const data = (await response.json()) as { counts: { completedToday: number } };

    expect(response.status).toBe(200);
    expect(data.counts.completedToday).toBe(0);
  });

  it('fails the inbox when the completed-today call fails, logging the upstream answer and not sending it', async () => {
    const error = vi.spyOn(console, 'error').mockImplementation(() => {});
    try {
      const { env } = setupInbox(() => errorResponse('boom', 500));

      const response = await runInbox(env);

      expect(response.status).toBe(500);
      expect(await response.json()).toEqual({ error: 'Completed-today lookup failed' });
      expect(JSON.stringify(error.mock.calls)).toContain('boom');
    } finally {
      error.mockRestore();
    }
  });

  it('fails the inbox when the completed-today answer has no count', async () => {
    const { env } = setupInbox(() => jsonResponse({ since: SINCE }));

    const response = await runInbox(env);

    expect(response.status).toBe(500);
  });
});

// --- Article retry endpoints ---

describe('article retry endpoints', () => {
  beforeEach(() => {
    vi.restoreAllMocks();
  });

  it('retry-missing derives step list and submits to gateway', async () => {
    const mockGateway = createMockFetcher(async () => jsonResponse({ requestId: 'abc123' }));
    const env = {
      GATEWAY: mockGateway,
      DASHBOARD_API_URL: 'https://dashboard-api.example.com',
      DASHBOARD_API_KEY: 'dash-key',
      INTERNAL_API_KEY: 'internal-key',
    } as any;

    vi.spyOn(globalThis, 'fetch').mockImplementation(async () =>
      jsonResponse({
        item_id: 'abc123',
        url: 'https://example.com',
        archives: [
          { key: 'rendered', status: 'failed' },
          { key: 'singlefile', status: 'success' },
          { key: 'markdown', status: 'absent' },
        ],
      })
    );

    const { onRequestPost } = await import('../articles/[itemId]/retry-missing.js');
    const request = createRequest('https://dashboard.example.com/api/articles/abc123/retry-missing', {
      method: 'POST',
    });

    const response = await onRequestPost({
      env,
      request,
      params: { itemId: 'abc123' },
    } as any);
    const body = (await response.json()) as { submitted: boolean };

    expect(response.status).toBe(200);
    expect(body.submitted).toBe(true);
    const [, init] = mockCall(mockGateway.fetch);
    const payload = JSON.parse(init.body);
    expect(payload.steps).toEqual(expect.arrayContaining(['render', 'readability']));
    expect(init.headers['X-Internal-API-Key']).toBe('internal-key');
  });

  it('retry-step forwards chosen step', async () => {
    const mockGateway = createMockFetcher(async () => jsonResponse({ requestId: 'abc123' }));
    const env = {
      GATEWAY: mockGateway,
      DASHBOARD_API_URL: 'https://dashboard-api.example.com',
      DASHBOARD_API_KEY: 'dash-key',
      INTERNAL_API_KEY: 'internal-key',
    } as any;

    vi.spyOn(globalThis, 'fetch').mockImplementation(async () =>
      jsonResponse({
        item_id: 'abc123',
        url: 'https://example.com',
        archives: [],
      })
    );

    const { onRequestPost } = await import('../articles/[itemId]/retry-step.js');
    const request = createRequest('https://dashboard.example.com/api/articles/abc123/retry-step', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ step: 'monolith' }),
    });

    const response = await onRequestPost({
      env,
      request,
      params: { itemId: 'abc123' },
    } as any);
    const body = (await response.json()) as { steps: string[] };

    expect(response.status).toBe(200);
    expect(body.steps).toEqual(['monolith']);
    const [, init] = mockCall(mockGateway.fetch);
    expect(init.headers['X-Internal-API-Key']).toBe('internal-key');
  });

  it('retry-full returns clear config error when INTERNAL_API_KEY is missing', async () => {
    const mockGateway = createMockFetcher(async () => jsonResponse({ requestId: 'abc123' }));
    const env = {
      GATEWAY: mockGateway,
      DASHBOARD_API_URL: 'https://dashboard-api.example.com',
      DASHBOARD_API_KEY: 'dash-key',
      INTERNAL_API_KEY: '',
    } as any;

    vi.spyOn(globalThis, 'fetch').mockImplementation(async () =>
      jsonResponse({
        item_id: 'abc123',
        url: 'https://example.com',
        archives: [],
      })
    );

    const { onRequestPost } = await import('../articles/[itemId]/retry-full.js');
    const request = createRequest('https://dashboard.example.com/api/articles/abc123/retry-full', {
      method: 'POST',
    });

    const response = await onRequestPost({
      env,
      request,
      params: { itemId: 'abc123' },
    } as any);
    const body = (await response.json()) as { error?: string };

    expect(response.status).toBe(500);
    expect(String(body.error || '')).toContain('INTERNAL_API_KEY');
    expect(mockGateway.fetch).not.toHaveBeenCalled();
  });
});

// --- Archive content proxy ---

describe('archive-content proxy', () => {
  beforeEach(() => {
    vi.restoreAllMocks();
  });

  it('fetches signed url via dashboard-api and streams archive bytes', async () => {
    const env = {
      DASHBOARD_API_URL: 'https://dashboard-api.example.com',
      DASHBOARD_API_KEY: 'dash-key',
      INTERNAL_API_KEY: 'internal-key',
    } as any;

    const fetchMock = vi.spyOn(globalThis, 'fetch').mockImplementation(async (input: any) => {
      const url = String(input);
      if (url.startsWith('https://dashboard-api.example.com/signed-url')) {
        return jsonResponse({
          url: 'https://signed.example.com/archive',
          archive_source_key: 'readability_json',
        });
      }
      if (url === 'https://signed.example.com/archive') {
        return new Response('archive-content', {
          status: 200,
          headers: { 'Content-Type': 'text/plain; charset=utf-8' },
        });
      }
      return errorResponse('Unexpected URL', 500);
    });

    const { onRequestGet } = await import('../archive-content.js');
    const request = createRequest(
      'https://dashboard.example.com/api/archive-content?itemId=abc12345&archiveKey=readability'
    );

    const response = await onRequestGet({ env, request, params: {} } as any);
    expect(response.status).toBe(200);
    expect(await response.text()).toBe('archive-content');
    expect(response.headers.get('X-Archive-Source-Key')).toBe('readability_json');
    expect(fetchMock).toHaveBeenCalledTimes(2);
  });

  it('returns 500 when DASHBOARD_API_KEY is not configured', async () => {
    const env = {
      DASHBOARD_API_URL: 'https://dashboard-api.example.com',
      DASHBOARD_API_KEY: '',
      INTERNAL_API_KEY: 'internal-key',
    } as any;

    const { onRequestGet } = await import('../archive-content.js');
    const request = createRequest(
      'https://dashboard.example.com/api/archive-content?itemId=abc12345&archiveKey=markdown'
    );

    const response = await onRequestGet({ env, request, params: {} } as any);
    expect(response.status).toBe(500);
    const body = (await response.json()) as { error?: string };
    expect(String(body.error || '')).toContain('DASHBOARD_API_KEY');
  });

  it('sends the dashboard key to dashboard-api, never the logger key', async () => {
    const env = {
      DASHBOARD_API_URL: 'https://dashboard-api.example.com',
      DASHBOARD_API_KEY: 'dash-key',
      INTERNAL_API_KEY: 'internal-key',
    } as any;

    const fetchMock = vi.spyOn(globalThis, 'fetch').mockImplementation(async (input: any) => {
      const url = String(input);
      if (url.startsWith('https://dashboard-api.example.com/signed-url')) {
        return jsonResponse({ url: 'https://signed.example.com/archive' });
      }
      return new Response('archive-content', { status: 200 });
    });

    const { onRequestGet } = await import('../archive-content.js');
    const request = createRequest(
      'https://dashboard.example.com/api/archive-content?itemId=abc12345&archiveKey=readability'
    );

    await onRequestGet({ env, request, params: {} } as any);
    const [, init] = mockCall(fetchMock);
    const headers = init.headers as Record<string, string>;
    expect(headers['X-Internal-API-Key']).toBe('dash-key');
    expect(Object.values(headers)).not.toContain('internal-key');
  });

  describe('sandbox content security policy', () => {
    const SCRIPTED_HTML = '<!doctype html><p>stored</p><script>window.__ran = true;</script>';

    async function serveArchive(query: string, upstreamType: string): Promise<Response> {
      const env = {
        DASHBOARD_API_URL: 'https://dashboard-api.example.com',
        DASHBOARD_API_KEY: 'dash-key',
      } as any;
      vi.spyOn(globalThis, 'fetch').mockImplementation(async (input: any) => {
        const url = String(input);
        if (url.startsWith('https://dashboard-api.example.com/signed-url')) {
          return jsonResponse({ url: 'https://signed.example.com/archive' });
        }
        return new Response(SCRIPTED_HTML, {
          status: 200,
          headers: { 'Content-Type': upstreamType },
        });
      });
      const { onRequestGet } = await import('../archive-content.js');
      const request = createRequest(
        `https://dashboard.example.com/api/archive-content?itemId=abc12345&${query}`
      );
      return onRequestGet({ env, request, params: {} } as any);
    }

    it('sandboxes a stored HTML archive without allowing scripts', async () => {
      const response = await serveArchive('archiveKey=rendered', 'text/html; charset=utf-8');
      expect(response.status).toBe(200);
      const csp = response.headers.get('Content-Security-Policy') ?? '';
      expect(csp).toContain('sandbox');
      expect(csp).not.toContain('allow-scripts');
    });

    it('serves the AI Markdown archive as text', async () => {
      const response = await serveArchive('archiveKey=ai_markdown', 'application/octet-stream');
      expect(response.status).toBe(200);
      expect(response.headers.get('Content-Type')).toBe('text/plain; charset=utf-8');
    });

    it.each(['singlefile', 'monolith', 'readability', 'markdown', 'screenshot'])(
      'sandboxes the %s archive served under its inferred type',
      async (archiveKey) => {
        const response = await serveArchive(`archiveKey=${archiveKey}`, 'application/octet-stream');
        expect(response.status).toBe(200);
        expect(response.headers.get('Content-Security-Policy')).toContain('sandbox');
      }
    );

    it('keeps the sandbox on a download', async () => {
      const response = await serveArchive('archiveKey=rendered&download=1', 'text/html');
      expect(response.headers.get('Content-Disposition')).toContain('attachment');
      expect(response.headers.get('Content-Security-Policy')).toContain('sandbox');
    });

    it('leaves a PDF unsandboxed so it opens inline', async () => {
      const response = await serveArchive('archiveKey=pdf', 'application/octet-stream');
      expect(response.status).toBe(200);
      expect(response.headers.get('Content-Type')).toBe('application/pdf');
      expect(response.headers.get('Content-Security-Policy')).toBeNull();
    });

    it('recognises a PDF media type with parameters and mixed case', async () => {
      const response = await serveArchive('archiveKey=pdf', 'Application/PDF; qs=0.9');
      expect(response.headers.get('Content-Security-Policy')).toBeNull();
    });

    it('sandboxes HTML served under the pdf key', async () => {
      const response = await serveArchive('archiveKey=pdf', 'text/html');
      expect(response.headers.get('Content-Security-Policy')).toContain('sandbox');
    });

    it('keeps the sandbox on another archive whose stored type says PDF', async () => {
      const response = await serveArchive('archiveKey=rendered', 'application/pdf');
      expect(response.headers.get('Content-Security-Policy')).toContain('sandbox');
    });

    it.each(['rendered', 'pdf', 'readability'])('tells the browser not to sniff the %s archive', async (archiveKey) => {
      const response = await serveArchive(`archiveKey=${archiveKey}`, 'application/octet-stream');
      expect(response.headers.get('X-Content-Type-Options')).toBe('nosniff');
    });
  });
});

// --- Dashboard list proxy (dashboard-api) ---

describe('dashboard-api proxy', () => {
  beforeEach(() => {
    vi.restoreAllMocks();
  });

  it('sends the dashboard key, never the logger key', async () => {
    const env = {
      DASHBOARD_API_URL: 'https://dashboard-api.example.com',
      DASHBOARD_API_KEY: 'dash-key',
      INTERNAL_API_KEY: 'internal-key',
    } as any;
    const fetchMock = vi.spyOn(globalThis, 'fetch').mockImplementation(async () =>
      jsonResponse({ articles: [] })
    );

    const { proxyToApi } = await import('../_proxy.js');
    const response = await proxyToApi(env, 'articles', '?page=1');

    expect(response.status).toBe(200);
    const [url, init] = mockCall(fetchMock);
    expect(String(url)).toBe('https://dashboard-api.example.com/articles?page=1');
    expect(init.headers['X-Internal-API-Key']).toBe('dash-key');
    expect(Object.values(init.headers)).not.toContain('internal-key');
  });

  it('returns 500 naming DASHBOARD_API_KEY when it is empty', async () => {
    const env = {
      DASHBOARD_API_URL: 'https://dashboard-api.example.com',
      DASHBOARD_API_KEY: '',
      INTERNAL_API_KEY: 'internal-key',
    } as any;
    const fetchMock = vi.spyOn(globalThis, 'fetch');

    const { proxyToApi } = await import('../_proxy.js');
    const response = await proxyToApi(env, 'articles');

    expect(response.status).toBe(500);
    const body = (await response.json()) as { error?: string };
    expect(String(body.error || '')).toContain('DASHBOARD_API_KEY');
    expect(fetchMock).not.toHaveBeenCalled();
  });
});

// --- Inbox key split ---

describe('inbox key split', () => {
  beforeEach(() => {
    vi.restoreAllMocks();
  });

  it('sends the dashboard key to dashboard-api and the internal key to the logger', async () => {
    const mockLogger = createMockFetcher(async () => jsonResponse({ requests: [] }));
    const env = {
      LOGGER: mockLogger,
      DASHBOARD_API_URL: 'https://dashboard-api.example.com',
      DASHBOARD_API_KEY: 'dash-key',
      INTERNAL_API_KEY: 'internal-key',
    } as any;
    const fetchMock = vi.spyOn(globalThis, 'fetch').mockImplementation(async (input: RequestInfo | URL) =>
      new URL(String(input)).pathname.endsWith('/stats/completed-today')
        ? jsonResponse({ completedToday: 0, since: '2026-11-08T00:00:00.000Z' })
        : jsonResponse({ articles: [] })
    );

    const { onRequestGet } = await import('../inbox.js');
    const request = createRequest('https://dashboard.example.com/api/inbox');
    const response = await onRequestGet({ env, request, params: {} } as any);

    expect(response.status).toBe(200);
    expect(fetchMock.mock.calls.length).toBeGreaterThan(0);
    for (const [, init] of fetchMock.mock.calls as [unknown, any][]) {
      expect(init.headers['X-Internal-API-Key']).toBe('dash-key');
    }
    const [, loggerInit] = mockCall(mockLogger.fetch);
    expect(loggerInit.headers['X-Internal-API-Key']).toBe('internal-key');
  });
});

// --- Backfill status proxy ---

describe('backfill proxy', () => {
  beforeEach(() => {
    vi.restoreAllMocks();
  });

  it('sends the backfill status key, never the logger key', async () => {
    const env = {
      BACKFILL_STATUS_URL: 'https://fn.example.com/backfillStatus',
      BACKFILL_STATUS_KEY: 'status-key',
      INTERNAL_API_KEY: 'internal-key',
    } as any;
    const fetchMock = vi.spyOn(globalThis, 'fetch').mockImplementation(async () =>
      jsonResponse({ processed: 1 })
    );

    const { onRequestGet } = await import('../backfill.js');
    const request = createRequest('https://dashboard.example.com/api/backfill');
    const response = await onRequestGet({ env, request, params: {} } as any);

    expect(response.status).toBe(200);
    expect(await response.json()).toEqual({ processed: 1 });
    const [url, init] = mockCall(fetchMock);
    expect(String(url)).toBe('https://fn.example.com/backfillStatus');
    expect(init.headers['X-Internal-API-Key']).toBe('status-key');
    expect(Object.values(init.headers)).not.toContain('internal-key');
  });

  it('returns 500 naming BACKFILL_STATUS_KEY when it is empty', async () => {
    const env = {
      BACKFILL_STATUS_URL: 'https://fn.example.com/backfillStatus',
      BACKFILL_STATUS_KEY: '',
      INTERNAL_API_KEY: 'internal-key',
    } as any;
    const fetchMock = vi.spyOn(globalThis, 'fetch');

    const { onRequestGet } = await import('../backfill.js');
    const request = createRequest('https://dashboard.example.com/api/backfill');
    const response = await onRequestGet({ env, request, params: {} } as any);

    expect(response.status).toBe(500);
    const body = (await response.json()) as { error?: string };
    expect(String(body.error || '')).toContain('BACKFILL_STATUS_KEY');
    expect(fetchMock).not.toHaveBeenCalled();
  });
});

// --- Tagging stats proxy ---

describe('tagging-stats proxy', () => {
  beforeEach(() => {
    vi.restoreAllMocks();
  });

  const env = {
    DASHBOARD_API_URL: 'https://dashboard-api.example.com',
    DASHBOARD_API_KEY: 'dash-key',
  };

  const STATS = {
    since: '2026-11-29T12:00:00.000Z',
    windowHours: 24,
    counts: { tagged: 7, failed: 2, skipped: 1 },
    topFailureReasons: [{ reason: 'jev_unavailable', count: 2 }],
  };

  async function runTaggingStats() {
    const { onRequestGet } = await import('../tagging-stats.js');
    const request = createRequest('https://dashboard.example.com/api/tagging-stats');
    // sdlc-debt: a partial Pages context, cast like the other cases of this file; a typed context builder would remove it.
    return onRequestGet({ env, request, params: {} } as any);
  }

  it('forwards to the dashboard api with its key and returns the counts unchanged, uncached', async () => {
    const fetchMock = vi.spyOn(globalThis, 'fetch').mockImplementation(async () => jsonResponse(STATS));

    const response = await runTaggingStats();

    expect(response.status).toBe(200);
    expect(response.headers.get('Cache-Control')).toBe('no-store');
    expect(await response.json()).toEqual(STATS);
    expect(fetchMock).toHaveBeenCalledTimes(1);
    const [input, init] = mockCall(fetchMock);
    expect(String(input)).toBe('https://dashboard-api.example.com/stats/tagging');
    expect(new Headers(init?.headers).get('X-Internal-API-Key')).toBe('dash-key');
  });

  it('answers 502 with a generic error when the dashboard api fails, and keeps its body out of the answer', async () => {
    const error = vi.spyOn(console, 'error').mockImplementation(() => {});
    try {
      vi.spyOn(globalThis, 'fetch').mockImplementation(async () => errorResponse('secret upstream detail', 500));

      const response = await runTaggingStats();
      const text = await response.text();

      expect(response.status).toBe(502);
      expect(JSON.parse(text)).toEqual({ error: 'Tagging counts lookup failed' });
      expect(text).not.toContain('secret upstream detail');
      expect(JSON.stringify(error.mock.calls)).toContain('secret upstream detail');
    } finally {
      error.mockRestore();
    }
  });

  it('answers 502 when the dashboard api returns no counts', async () => {
    vi.spyOn(globalThis, 'fetch').mockImplementation(async () =>
      jsonResponse({ since: STATS.since, topFailureReasons: [] })
    );

    const response = await runTaggingStats();

    expect(response.status).toBe(502);
    expect(await response.json()).toEqual({ error: 'Dashboard API returned no tagging counts' });
  });
});

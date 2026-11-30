interface Env {
  DASHBOARD_API_URL: string;
  DASHBOARD_API_KEY: string;
}

interface TaggingStatsBody {
  counts?: { tagged?: unknown; failed?: unknown; skipped?: unknown };
  topFailureReasons?: unknown;
}

const JSON_HEADERS = { 'Content-Type': 'application/json' };

function buildApiUrl(baseUrl: string, path: string): string {
  const base = baseUrl.endsWith('/') ? baseUrl : `${baseUrl}/`;
  return new URL(path, base).toString();
}

function isCount(value: unknown): boolean {
  return typeof value === 'number' && Number.isFinite(value);
}

function failure(error: string): Response {
  return new Response(JSON.stringify({ error }), { status: 502, headers: JSON_HEADERS });
}

// The dashboard API owns the tagging counts (outcomes of the last 24 hours and
// the top failure reasons); the Overview shows them as given.
export const onRequestGet: PagesFunction<Env> = async (context) => {
  let response: Response;
  try {
    response = await fetch(buildApiUrl(context.env.DASHBOARD_API_URL, 'stats/tagging'), {
      headers: { 'X-Internal-API-Key': context.env.DASHBOARD_API_KEY },
      signal: AbortSignal.timeout(30000),
    });
  } catch (err) {
    console.error({ event: 'tagging_stats.failed', error: err instanceof Error ? err.message : String(err) });
    return failure('Tagging counts lookup failed');
  }

  const text = await response.text();
  if (!response.ok) {
    // The upstream body is logged here, cut short, and never sent to the browser.
    console.error({ event: 'tagging_stats.failed', status: response.status, body: text.slice(0, 300) });
    return failure('Tagging counts lookup failed');
  }

  let body: TaggingStatsBody;
  try {
    body = JSON.parse(text) as TaggingStatsBody; // Checked field by field below.
  } catch {
    console.error({ event: 'tagging_stats.failed', reason: 'bad_json', body: text.slice(0, 300) });
    return failure('Dashboard API returned no tagging counts');
  }
  const counts = body.counts;
  if (
    !counts ||
    !isCount(counts.tagged) ||
    !isCount(counts.failed) ||
    !isCount(counts.skipped) ||
    !Array.isArray(body.topFailureReasons)
  ) {
    console.error({ event: 'tagging_stats.failed', reason: 'bad_shape', body: text.slice(0, 300) });
    return failure('Dashboard API returned no tagging counts');
  }

  return new Response(text, {
    status: 200,
    headers: { ...JSON_HEADERS, 'Cache-Control': 'no-store' },
  });
};

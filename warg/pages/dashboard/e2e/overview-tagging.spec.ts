import { createServer, type Server } from 'node:http';
import { expect, test, type Page } from '@playwright/test';

// The operator opens the Overview and reads the tagging outcomes of the last
// day under the archive counts. The stub below stands in for the dashboard API,
// so the run goes through the real tagging-stats function and the real view;
// the archive counts come from the stub logger.

const STUB_PORT = Number(process.env.E2E_STUB_PORT ?? '18798');

const TAGGING_STATS = {
  since: new Date(Date.now() - 24 * 60 * 60 * 1000).toISOString(),
  windowHours: 24,
  counts: { tagged: 7, failed: 2, skipped: 1 },
  topFailureReasons: [{ reason: 'jev_unavailable', count: 2 }],
};

let server: Server;
let taggingStatus = 200;
const taggingKeys: string[] = [];

test.beforeAll(async () => {
  server = createServer((req, res) => {
    const url = new URL(req.url ?? '/', `http://127.0.0.1:${STUB_PORT}`);
    const json = (body: unknown, status = 200) => {
      res.writeHead(status, { 'Content-Type': 'application/json' });
      res.end(JSON.stringify(body));
    };
    if (req.method === 'GET' && url.pathname === '/stats/tagging') {
      taggingKeys.push(String(req.headers['x-internal-api-key'] ?? ''));
      if (taggingStatus !== 200) return json({ error: 'Internal server error' }, taggingStatus);
      return json(TAGGING_STATS);
    }
    // The inbox, the first view, loads too.
    if (req.method === 'GET' && url.pathname === '/stats/completed-today') {
      return json({ completedToday: 0, since: new Date().toISOString() });
    }
    if (req.method === 'GET' && url.pathname === '/articles') return json({ articles: [] });
    res.writeHead(404);
    res.end();
  });
  await new Promise<void>((resolve, reject) => {
    server.once('error', reject);
    server.listen(STUB_PORT, '127.0.0.1', () => resolve());
  });
});

test.afterAll(async () => {
  await new Promise<void>((resolve) => server.close(() => resolve()));
});

test.beforeEach(() => {
  taggingStatus = 200;
});

async function openOverview(page: Page) {
  await page.goto('/');
  const taggingResponse = page.waitForResponse((r) => new URL(r.url()).pathname === '/api/tagging-stats');
  await page.locator('.nav-item[data-view="overview"]').click();
  return taggingResponse;
}

test('the Overview shows the tagging counts next to the archive counts', async ({ page }, testInfo) => {
  expect((await openOverview(page)).status()).toBe(200);

  await expect(page.locator('#statTotal')).not.toHaveText('--');
  await expect(page.locator('#statTagged')).toHaveText('7');
  await expect(page.locator('#statTaggingFailed')).toHaveText('2');
  await expect(page.locator('#statTaggingSkipped')).toHaveText('1');
  const rows = page.locator('#taggingReasons tbody tr');
  await expect(rows).toHaveCount(1);
  await expect(rows.locator('td')).toHaveText(['jev_unavailable', '2']);

  // The tagging section sits directly under the archive counts.
  const next = await page.locator('#readoutStrip').evaluate((strip) => strip.nextElementSibling?.id);
  expect(next).toBe('taggingCard');
  expect(taggingKeys).toContain('e2e-key');

  const path = testInfo.outputPath('overview-tagging.png');
  const box = await page.locator('#readoutStrip').boundingBox();
  const tagging = await page.locator('#taggingCard').boundingBox();
  expect(box).not.toBeNull();
  expect(tagging).not.toBeNull();
  if (box && tagging) {
    await page.screenshot({
      path,
      clip: { x: box.x, y: box.y, width: box.width, height: tagging.y + tagging.height - box.y },
    });
  }
  await testInfo.attach('overview-tagging', { path, contentType: 'image/png' });
});

test('a tagging counts failure leaves the archive counts in place', async ({ page }) => {
  taggingStatus = 500;
  expect((await openOverview(page)).status()).toBe(502);

  await expect(page.locator('#statTotal')).not.toHaveText('--');
  await expect(page.locator('#statTagged')).toHaveText('--');
  await expect(page.locator('#taggingReasons')).toHaveText('Tagging counts unavailable');
});

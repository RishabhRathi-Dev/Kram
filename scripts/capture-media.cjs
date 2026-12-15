/* Record the real console against a disposable, loopback-only Kram server.
 * Setup and refresh instructions: docs/media/README.md.
 */
const assert = require('node:assert/strict');
const fs = require('node:fs/promises');
const path = require('node:path');
const { chromium } = require('playwright');

const root = path.resolve(__dirname, '..');
const delay = ms => new Promise(resolve => setTimeout(resolve, ms));
let phase = 'setup';

async function main() {
  const statusFile = path.join(root, '.runtime/media-demo/status.json');
  const origin = new URL(process.env.KRAM_MEDIA_ORIGIN || JSON.parse(await fs.readFile(statusFile)).origin);
  assert(['http:', 'https:'].includes(origin.protocol) && ['127.0.0.1', 'localhost', '[::1]'].includes(origin.hostname),
    'Use a disposable loopback runtime; this script publishes a definition and starts one run.');
  assert(!origin.username && !origin.password && origin.pathname === '/' && !origin.search && !origin.hash,
    'Supply only the runtime origin.');
  const token = (await fs.readFile(process.env.KRAM_MEDIA_TOKEN_FILE || path.join(root, '.runtime/media-demo/operator-token'), 'utf8')).trim();
  assert(token, 'An operator token is required.');
  const name = process.env.KRAM_MEDIA_WORKFLOW || 'diamond-media-demo';
  const frameDir = await fs.mkdtemp(path.join(root, '.runtime/media-frames-'));
  const output = path.join(frameDir, 'assets');
  await fs.mkdir(output, { recursive: true });
  const browser = await chromium.launch({
    headless: true,
    ...(process.env.KRAM_MEDIA_BROWSER ? { executablePath: process.env.KRAM_MEDIA_BROWSER } : {}),
  });
  const context = await browser.newContext({ viewport: { width: 1440, height: 1200 }, deviceScaleFactor: 1 });
  const page = await context.newPage();
  page.setDefaultTimeout(15000);
  let recording = false;
  let sampler;
  let recordingError;
  const frames = [];
  const pageErrors = [];
  page.on('pageerror', error => pageErrors.push(error.message));
  const request = async route => {
    const response = await context.request.get(new URL(route, origin).href, { headers: { Authorization: `Bearer ${token}` } });
    assert(response.ok(), `API verification failed (${response.status()}).`);
    return response.json();
  };
  const scrollTo = async selector => {
    await page.locator(selector).evaluate(element => element.scrollIntoView({ block: 'start', behavior: 'instant' }));
    await page.mouse.move(20, 20);
  };
  const screenshot = async filename => {
    await page.mouse.move(20, 20);
    await page.screenshot({ path: path.join(output, filename) });
  };
  try {
    phase = 'connecting to the disposable runtime';
    // Refuse a reused name before any mutation. Reruns need a fresh name or runtime.
    const existing = await context.request.get(new URL(`/definitions/${encodeURIComponent(name)}`, origin).href,
      { headers: { Authorization: `Bearer ${token}` } });
    assert.equal(existing.status(), 404, 'Choose a fresh KRAM_MEDIA_WORKFLOW name before recording.');
    await page.goto(new URL('/console/', origin).href);
    await page.getByRole('button', { name: '1 Validate', exact: true }).waitFor();
    await page.locator('.session > summary').click();
    await page.getByLabel('Bearer JWT').fill(token);
    await page.locator('.session > summary').click();
    await page.getByLabel('Workflow name', { exact: true }).fill(name);
    await page.locator('details[open] > summary').filter({ hasText: 'Definitions & shared drafts' }).click();
    await page.evaluate(() => window.scrollTo(0, 0));
    await screenshot('workflow-designer.png');

    // Capture the viewport continuously, only after the credential panel is closed.
    recording = true;
    const started = Date.now();
    phase = 'recording validation and publication';
    sampler = (async () => {
      while (recording) {
        const file = `frame-${String(frames.length).padStart(4, '0')}.png`;
        const at = Date.now() - started;
        await page.screenshot({ path: path.join(frameDir, file) });
        frames.push({ file, at });
        await delay(400);
      }
    })().catch(error => { recording = false; recordingError = error; });
    await delay(2400);
    await page.getByRole('button', { name: '1 Validate', exact: true }).click();
    await page.locator('.feedback').filter({ hasText: 'Validation passed.' }).waitFor();
    await scrollTo('.feedback');
    await delay(1800);
    await page.getByRole('button', { name: '2 Publish', exact: true }).click();
    await page.locator('.feedback').filter({ hasText: 'Revision 1 published. No run has started.' }).waitFor();
    assert.equal((await request(`/workflows?includeTerminal=true&definition=${encodeURIComponent(name)}`)).length, 0,
      'Publication must not start a run.');
    await scrollTo('.feedback');
    await delay(2600);
    phase = 'running and inspecting the workflow';
    await page.getByRole('button', { name: '▷ Run', exact: true }).click();
    await page.locator('.run-receipt').waitFor();
    const runId = await page.locator('.run-receipt code').innerText();
    await scrollTo('.feedback');
    await delay(2000);
    await page.locator('.operations-panel > summary').click();
    await page.getByRole('button', { name: 'Open latest run started here', exact: true }).click();
    const deadline = Date.now() + 30000;
    let run;
    do {
      run = await request(`/workflows/${runId}`);
      if (run.status === 'COMPLETED') break;
      assert(!['FAILED', 'CANCELLED'].includes(run.status), `Run ended with ${run.status}.`);
      await delay(300);
    } while (Date.now() < deadline);
    assert.equal(run.status, 'COMPLETED', 'The real worker must complete the workflow.');
    assert.deepEqual(Object.keys(run.taskStatuses).sort(), ['a', 'b', 'finish', 'validate']);
    assert(Object.values(run.taskStatuses).every(state => state === 'SUCCESS'));
    await page.getByRole('button', { name: 'Refresh selected run', exact: true }).click();
    await page.locator('.run-detail > p').filter({ hasText: 'COMPLETED' }).waitFor();
    await page.waitForFunction(() => !document.querySelector('.run-detail > button').disabled);
    assert.equal(await page.locator('.run-detail > .table-scroll tbody tr').count(), 4);
    await scrollTo('.run-detail');
    await page.locator('.run-detail').screenshot({ path: path.join(output, 'completed-run.png') });
    await delay(3800);
    await page.locator('.run-detail summary').filter({ hasText: 'Audit history' }).click();
    await page.getByRole('button', { name: 'Load / refresh audit', exact: true }).click();
    await page.locator('.run-detail details').filter({ has: page.locator('summary', { hasText: 'Audit history' }) }).getByRole('cell', { name: 'COMPLETED', exact: true }).first().waitFor();
    await scrollTo('.run-detail > details:last-child');
    await delay(2600);
    recording = false;
    await sampler;
    if (recordingError) throw recordingError;
    await fs.writeFile(path.join(frameDir, 'frames.json'), JSON.stringify({
      frames, end: Date.now() - started, viewport: { width: 1440, height: 1200 },
    }, null, 2));

    // A second real editor view demonstrates named routes and human review.
    phase = 'capturing the routed graph';
    await page.locator('.operations-panel > summary').click();
    await page.locator('.json-panel > summary').filter({ hasText: 'Import workflow JSON' }).click();
    await page.getByRole('button', { name: 'Load parallel loop example', exact: true }).click();
    await page.locator('.json-panel > summary').filter({ hasText: 'Import workflow JSON' }).click();
    await page.getByRole('button', { name: 'Edit task review', exact: true }).click();
    await page.getByRole('button', { name: 'Zoom out', exact: true }).click();
    await page.getByRole('button', { name: 'Zoom out', exact: true }).click();
    await page.evaluate(() => window.scrollTo(0, 0));
    await screenshot('parallel-loop.png');
    assert.deepEqual(pageErrors, [], 'Console must not report JavaScript errors.');
    await fs.writeFile(path.join(output, 'capture.json'), JSON.stringify({
      workflow: name, revision: run.definitionVersion, status: run.status,
      tasks: run.taskStatuses, viewport: { width: 1440, height: 1200 },
      browser: await browser.version(),
    }, null, 2) + '\n');
    console.log('Captured 3 screenshots; verified publication created no run and all 4 tasks succeeded.');
    console.log(`Recording frames: ${path.relative(root, frameDir)}`);
  } finally {
    recording = false;
    if (sampler) await sampler.catch(() => {});
    await browser.close();
  }
}

main().catch(error => {
  // Do not print request headers, token values, or Playwright action arguments.
  console.error(`Capture failed during ${phase} (${error.name}). Check the runtime, build, and fresh workflow name.`);
  process.exitCode = 1;
});

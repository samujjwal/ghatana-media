// Two independently authenticated sessions. Only an empty, dedicated project is eligible.
import assert from 'node:assert/strict';
import { randomUUID } from 'node:crypto';
import { mkdtempSync, readFileSync, rmSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { fileURLToPath } from 'node:url';
import { chromium } from 'playwright';
import { createServer } from 'vite';
import { client, issuer, signIn } from './installed-owner-pkce.mjs';

let step = 'selected owner';
let status = '';
let server, context, profile;
const env = process.env;
const run = env.MEDIA_J23_RUN_ID ?? randomUUID();
const entry = 'http://127.0.0.1:4178/dev-project-timeline.html';
try {
  assert.match(run, /^[a-f0-9-]{36}$/u);
  const owner = JSON.parse(readFileSync(env.MEDIA_J23_OWNER_FILE, 'utf8'));
  assert.equal(owner.username, env.MEDIA_J23_OWNER_USERNAME);
  assert.equal(owner.clientId, client);
  assert.equal(owner.issuer, issuer);
  assert.equal(owner.tenant, 'media-local');
  const workspace = env.MEDIA_J23_WORKSPACE;
  let token = await signIn(owner);
  async function call(path, method = 'GET', body) {
    const response = await fetch('http://127.0.0.1:18090' + path, {
      method, redirect: 'error', signal: AbortSignal.timeout(20000),
      headers: { Authorization: 'Bearer ' + token, 'X-Tenant-Id': owner.tenant, 'Content-Type': 'application/json' },
      body: JSON.stringify(body),
    });
    if (!response.ok) {
      const code = (await response.json().catch(() => null))?.error?.code;
      status = response.status + ' ' + (/^[A-Z_]+$/u.test(code) ? code : '');
      throw new Error('installed request failed');
    }
    return response.status === 204 ? null : response.json();
  }
  step = 'owner context';
  const identity = await call('/dev/v1/context');
  assert.equal(identity.principalId, env.MEDIA_J23_PRINCIPAL);
  step = 'workspace selection';
  await call('/api/v1/workspace-context', 'PUT', { workspaceId: workspace });
  step = 'Explorer startup';
  process.chdir(fileURLToPath(new URL('../', import.meta.url)));
  Object.assign(env, { VITE_MEDIA_OIDC_ISSUER: issuer, VITE_MEDIA_OIDC_CLIENT_ID: client,
    MEDIA_DEV_PROJECT_TIMELINE_PROXY_PORT: '18090', MEDIA_DEV_VITE_DISABLE_WATCH: '1' });
  server = await createServer({ logLevel: 'silent', server: { host: '127.0.0.1', port: 4178, strictPort: true } });
  await server.listen();
  profile = mkdtempSync(join(tmpdir(), 'media-j23-'));
  const sent = [];
  let page, drafts;
  async function openProfile(offline) {
    context = await chromium.launchPersistentContext(profile, { headless: true, offline });
    page = context.pages()[0] ?? await context.newPage();
    page.setDefaultTimeout(15000);
    drafts = page.getByRole('region', { name: 'Offline drafts', exact: true });
    context.on('request', request => {
      if (request.method() === 'POST' && new URL(request.url()).pathname.endsWith('/edits')) sent.push(request.postDataJSON());
    });
    page.on('response', r => {
      if (r.status() >= 400 && r.url().includes('/dev/v1/')) status = String(r.status());
    });
    await page.goto(entry, { waitUntil: 'domcontentloaded' });
  }
  async function verifyFreshProfile() {
    const fresh = await chromium.launch({ headless: true });
    try {
      const isolated = await fresh.newPage();
      await isolated.goto(entry);
      assert.deepEqual(await isolated.evaluate(async () => ({
        pointer: localStorage.getItem('ghatana-media-dev-offline-workspace-v1'),
        stores: (await indexedDB.databases()).filter(db => db.name?.startsWith('ghatana-media-offline-')),
      })), { pointer: null, stores: [] });
      assert.equal(await isolated.locator('li[data-draft-state]').count(), 0);
    } finally { await fresh.close(); }
  }
  async function connect() {
    step = 'Explorer PKCE';
    await page.locator('#oidc-login').click();
    await page.waitForURL(url => url.origin === new URL(issuer).origin || url.searchParams.has('code')
      || url.href === entry && !page.isClosed(), { waitUntil: 'domcontentloaded' });
    const connected = page.getByText(/Connected to the local host/u);
    await Promise.race([page.locator('#username').waitFor(), connected.waitFor()]);
    if (await page.locator('#username').isVisible()) {
      assert.equal(new URL(page.url()).origin, new URL(issuer).origin);
      await page.locator('#username').fill(owner.username);
      await page.locator('#password').fill(owner.password);
      await page.locator('#kc-login').click();
    }
    await connected.waitFor();
    await page.evaluate(() => navigator.serviceWorker.ready.then(() => true));
  }
  await openProfile(false);
  await connect();
  step = 'dedicated project';
  const title = 'Offline reconnect ' + run;
  const { project } = await call('/dev/v1/projects', 'POST', {
    requestId: 'j23-' + run, selectedAuthorizedWorkspaceId: workspace, title,
  });
  assert.equal(project.workspaceId, workspace);
  assert.equal(project.ownerPrincipalId, env.MEDIA_J23_PRINCIPAL);
  assert.equal(project.title, title);
  const base = '/dev/v1/projects/' + encodeURIComponent(project.projectId);
  const edits = base + '/timelines/offline/edits';
  const current = async () => (await call(base)).currentRevision;
  let initial = await current();
  step = 'timeline creation';
  if (!initial.timelines.length) {
    await call(base + '/timelines', 'POST', { requestId: 'timeline-' + run,
      expectedHeadRevisionId: initial.revisionId, timelineId: 'offline' });
    initial = await current();
  }
  assert.equal(initial.timelines.length, 1);
  assert.equal(initial.timelines[0].graph.timelineId, 'offline');
  assert.equal(initial.timelines[0].graph.scenes.length, 0);
  step = 'open owner timeline';
  await page.reload();
  await connect();
  await page.getByLabel('Project ID').fill(project.projectId);
  await page.getByRole('button', { name: 'Open existing project' }).click();
  await page.getByText(/Opened existing DEV_ONLY project/u).waitFor();
  const item = name => drafts.locator('li[data-draft-state]', { hasText: 'Add scene ' + name });
  const id = name => item(name).locator('p').first().locator('code').last().innerText();
  const button = (name, label) => item(name).getByRole('button', { name: label, exact: true });
  const nonces = new Set();
  async function verifyLocalCustody(scene) {
    const observed = await page.evaluate(async sceneId => {
      const result = request => new Promise((resolve, reject) => {
        request.onsuccess = () => resolve(request.result);
        request.onerror = () => reject(request.error);
      });
      const keys = await result(indexedDB.open('ghatana-media-offline-draft-keys-v1'));
      const [entry, ...otherKeys] = await result(keys.transaction('keys').objectStore('keys').getAll());
      keys.close();
      let blocked = false;
      try { await crypto.subtle.exportKey('raw', entry.key); }
      catch (e) { blocked = e.name === 'InvalidAccessError' || e.name === 'InvalidAccessException'; }
      const rows = [];
      for (const { name } of await indexedDB.databases()) {
        if (!name?.startsWith('ghatana-media-offline-drafts-v1:')) continue;
        const db = await result(indexedDB.open(name));
        for (const store of db.objectStoreNames) {
          rows.push(...await result(db.transaction(store).objectStore(store).getAll()));
        }
        db.close();
      }
      const [row] = rows;
      const ciphertext = new Uint8Array(row.ciphertext);
      return { keys: otherKeys.length + 1, blocked, extractable: entry.key.extractable,
        algorithm: entry.key.algorithm.name, bits: entry.key.algorithm.length,
        scope: [entry.tenantId, entry.principalId, entry.projectId],
        rows: rows.length, nonce: Array.from(new Uint8Array(row.nonce)),
        authenticated: ciphertext.length === row.payloadBytes + 16,
        plaintext: Object.hasOwn(row, 'payload') || new TextDecoder().decode(ciphertext).includes(sceneId) };
    }, scene);
    const { nonce, ...facts } = observed;
    assert.deepEqual(facts, { keys: 1, blocked: true, extractable: false, algorithm: 'AES-GCM', bits: 256,
      scope: [owner.tenant, env.MEDIA_J23_PRINCIPAL, project.projectId], rows: 1, authenticated: true, plaintext: false });
    assert.equal(nonce.length, 12);
    assert.ok(!nonces.has(nonce.join(',')));
    nonces.add(nonce.join(','));
  }
  async function disconnectAndDraft(name, order) {
    step = 'offline edit ' + name;
    const count = sent.length;
    await context.setOffline(true);
    await page.getByTestId('offline-link-state').filter({ hasText: 'Offline' }).waitFor();
    await drafts.getByLabel('Scene id').fill(name);
    await drafts.getByLabel('Order').fill(String(order));
    await drafts.getByRole('button', { name: 'Save as offline draft' }).click();
    const requestId = await id(name);
    assert.ok(requestId);
    await verifyLocalCustody(name);
    step = 'offline reload';
    await page.reload({ waitUntil: 'domcontentloaded' });
    assert.equal(await id(name), requestId);
    assert.equal(sent.length, count);
    return requestId;
  }
  async function review(name, requestId) {
    const count = sent.length;
    await context.setOffline(false);
    await connect();
    step = 'fresh review ' + name;
    assert.equal(await id(name), requestId);
    await button(name, 'Review and replay').click();
    await item(name).getByLabel('Draft review').waitFor();
    assert.equal(sent.length, count);
  }
  const first = await disconnectAndDraft('owner-first', 0);
  await review('owner-first', first);
  step = 'exact replay';
  await button('owner-first', 'Confirm replay').click();
  await drafts.getByText('No offline drafts.').waitFor();
  assert.equal(sent.length, 1);
  assert.equal(sent[0].requestId, first);
  assert.equal(sent[0].expectedHeadRevisionId, initial.revisionId);
  const applied = await current();
  assert.equal(applied.parentRevisionId, initial.revisionId);
  assert.deepEqual(applied.timelines[0].graph.scenes.map(s => s.sceneId), ['owner-first']);
  const second = await disconnectAndDraft('owner-second', 1);
  step = 'competing session';
  const competing = await call(edits, 'POST', { requestId: 'compete-' + run, expectedHeadRevisionId: applied.revisionId,
    edits: [{ type: 'addScene', sceneId: 'owner-other', order: 2 }] });
  await review('owner-second', second);
  step = 'resolve conflict';
  await item('owner-second').getByTestId('offline-conflict').waitFor();
  assert.equal(await button('owner-second', 'Confirm replay').count(), 0);
  await button('owner-second', 'Keep mine (rebase onto current head)').click();
  await page.getByTestId('offline-draft-status').filter({ hasText: 'Kept mine' }).waitFor();
  const rebased = await id('owner-second');
  assert.notEqual(rebased, second);
  assert.equal(sent.length, 1);
  await button('owner-second', 'Review and replay').click();
  await button('owner-second', 'Confirm replay').click();
  await drafts.getByText('No offline drafts.').waitFor();
  assert.equal(sent.length, 2);
  assert.equal(sent[1].requestId, rebased);
  assert.equal(sent[1].expectedHeadRevisionId, competing.revision.revisionId);
  const final = await current();
  assert.equal(final.parentRevisionId, competing.revision.revisionId);
  assert.equal(competing.revision.parentRevisionId, applied.revisionId);
  assert.deepEqual(final.timelines[0].graph.scenes.map(s => s.sceneId).sort(), ['owner-first', 'owner-other', 'owner-second']);
  // The server commits, but the acknowledgement and initial receipt lookup are lost.
  // Reload before allowing readback so only the durable encrypted draft can identify the request.
  const lost = await disconnectAndDraft('owner-lost-ack', 3);
  await review('owner-lost-ack', lost);
  step = 'drop the committed acknowledgement';
  const editUrl = '**' + edits;
  const receiptUrl = editUrl + '/receipt';
  let committed;
  const dropReply = async route => {
    const response = await route.fetch({ maxRedirects: 0, maxRetries: 0 });
    if (response.status() === 201) committed = (await response.json()).revision;
    await route.abort('failed');
  };
  const failedLookup = page.waitForEvent('requestfailed', {
    predicate: request => request.method() === 'POST' && new URL(request.url()).pathname === edits + '/receipt',
  });
  const dropLookup = route => route.abort('failed');
  await page.route(editUrl, dropReply);
  await page.route(receiptUrl, dropLookup);
  await button('owner-lost-ack', 'Confirm replay').click();
  assert.deepEqual((await failedLookup).postDataJSON(), sent[2]);
  await item('owner-lost-ack').getByText(/OUTCOME_UNKNOWN: The host did not confirm/u).first().waitFor();
  assert.equal(committed?.parentRevisionId, final.revisionId);
  assert.equal(sent.length, 3);
  assert.equal(sent[2].requestId, lost);
  assert.equal(sent[2].expectedHeadRevisionId, final.revisionId);
  await page.unroute(editUrl, dropReply);
  await page.unroute(receiptUrl, dropLookup);
  step = 'isolate unresolved draft from a fresh browser profile';
  await context.close();
  await verifyFreshProfile();
  step = 'restore unresolved encrypted draft after offline browser restart';
  await openProfile(true);
  await page.getByTestId('offline-link-state').filter({ hasText: 'Offline' }).waitFor();
  assert.equal(await id('owner-lost-ack'), lost);
  assert.equal(await item('owner-lost-ack').getAttribute('data-draft-state'), 'OUTCOME_UNKNOWN');
  assert.equal(sent.length, 3);
  await context.setOffline(false);
  await connect();
  assert.equal(await id('owner-lost-ack'), lost);
  assert.equal(await item('owner-lost-ack').getAttribute('data-draft-state'), 'OUTCOME_UNKNOWN');
  step = 'read the original receipt without replay';
  const lookup = page.waitForResponse(r => r.request().method() === 'POST'
    && new URL(r.url()).pathname === edits + '/receipt');
  await button('owner-lost-ack', 'Review and replay').click();
  const receipt = await lookup;
  assert.equal(receipt.status(), 200);
  assert.deepEqual(receipt.request().postDataJSON(), sent[2]);
  assert.deepEqual(await receipt.json(), { scope: 'DEV_ONLY', outcome: 'APPLIED',
    requestId: lost, revisionId: committed.revisionId });
  await item('owner-lost-ack').getByText(/The host receipt confirms the original request/u).waitFor();
  assert.equal(await button('owner-lost-ack', 'Confirm replay').count(), 0);
  await button('owner-lost-ack', 'Confirm receipt and remove local draft').click();
  await drafts.getByText('No offline drafts.').waitFor();
  assert.equal(sent.length, 3);
  assert.deepEqual(committed.timelines[0].graph.scenes.map(s => s.sceneId).sort(),
    ['owner-first', 'owner-lost-ack', 'owner-other', 'owner-second']);
  step = 'independent owner readback';
  token = await signIn(owner);
  assert.deepEqual(await current(), committed);
  assert.deepEqual((await call(base + '/revisions/' + committed.revisionId)).revision, committed);
  assert.deepEqual((await call(base + '/revisions/' + final.revisionId)).revision, final);
  console.log(JSON.stringify({ projectId: project.projectId, revisionId: committed.revisionId, edits: sent.length }));
} catch (error) {
  console.error(error.name, error.cause?.code, error.stack?.split("\n").filter(l => l.includes("dev-installed-offline-edit.mjs:")).slice(0,2));
  console.error('Installed offline edit failed at ' + step + ' ' + status + ' run=' + run);
  process.exitCode = 1;
} finally {
  await context?.close();
  if (profile) rmSync(profile, { recursive: true, force: true });
  await server?.close();
}

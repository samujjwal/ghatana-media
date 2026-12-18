// Authenticated offline edits in a dedicated project with exact source binding.
import assert from 'node:assert/strict';
import { execFileSync } from 'node:child_process';
import { createHash, randomUUID } from 'node:crypto';
import { mkdtempSync, readFileSync, rmSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { createRequire } from 'node:module';
import { dirname, isAbsolute, join, relative } from 'node:path';
import { fileURLToPath } from 'node:url';
import { chromium } from 'playwright';
import { createServer } from 'vite';
import { client, issuer, mediaOrigin, signIn } from './installed-owner-pkce.mjs';

let step = 'selected owner';
let status = '';
let server, context, profile;
const env = process.env;
const clipMode = process.argv.includes('--source-clip');
const executablePath = process.env.MEDIA_DEV_CHROMIUM_EXECUTABLE;
const browserOptions = { headless: true, ...(executablePath ? { executablePath } : {}) };
const run = env.MEDIA_J23_RUN_ID ?? randomUUID();
const entry = 'http://127.0.0.1:4178/dev-project-timeline.html';
try {
  assert.match(run, /^[a-f0-9-]{36}$/u);
  const owner = JSON.parse(readFileSync(env.MEDIA_J23_OWNER_FILE, 'utf8'));
  assert.equal(owner.username, env.MEDIA_J23_OWNER_USERNAME);
  assert.equal(owner.clientId, client);
  assert.equal(owner.issuer, issuer);
  assert.equal(owner.tenant, 'media-local');
  function refreshManagedClipPolicy() {
    if (!clipMode || env.MEDIA_J23_MANAGED_POLICY !== '1') return;
    step = 'refresh exact clip policy';
    try {
      execFileSync('python3', [fileURLToPath(new URL('../../../deploy/local-dev/prepare_j23_clip.py', import.meta.url)),
        '--state-dir', env.MEDIA_LOCAL_DEV_HOME, '--owner-username', env.MEDIA_J23_OWNER_USERNAME, '--refresh', '--restart'],
      { timeout: 420000 });
    } catch (error) {
      const detail = String(error.stderr ?? '').match(/J-23 clip preparation failed: [^\r\n]+/u)?.[0];
      throw new Error(detail ?? 'J-23 policy refresh or managed restart failed');
    }
    const binding = JSON.parse(readFileSync(join(env.MEDIA_LOCAL_DEV_HOME, 'j23-clip-binding.json'), 'utf8'));
    for (const [field, key] of Object.entries({ project: 'PROJECT_ID', timeline: 'TIMELINE_ID', track: 'TRACK_ID',
      source: 'SOURCE_ID', version: 'SOURCE_VERSION', sha256: 'SOURCE_SHA256' })) {
      assert.equal(binding[field], env['MEDIA_J23_CLIP_' + key]);
    }
    env.MEDIA_J23_CLIP_HEAD_REVISION = binding.head;
  }
  // A previous successful run may have advanced the dedicated project past
  // the last policy-bound head. Resolve its current head before opening it.
  refreshManagedClipPolicy();
  const workspace = env.MEDIA_J23_WORKSPACE;
  let token = await signIn(owner);
  async function call(path, method = 'GET', body) {
    const response = await fetch(mediaOrigin + path, {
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
    MEDIA_DEV_PROJECT_TIMELINE_PROXY_PORT: new URL(mediaOrigin).port, MEDIA_DEV_VITE_DISABLE_WATCH: '1' });
  server = await createServer({ logLevel: 'silent', server: { host: '127.0.0.1', port: 4178, strictPort: true } });
  await server.listen();
  profile = mkdtempSync(join(tmpdir(), 'media-j23-'));
  const sent = [];
  let page, drafts;
  async function openProfile(offline) {
    context = await chromium.launchPersistentContext(profile, { ...browserOptions, offline });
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
    const fresh = await chromium.launch(browserOptions);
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
    const disconnect = page.locator('#forget-token');
    if (await disconnect.isEnabled()) await disconnect.click();
    try { await page.locator('#oidc-login').click(); }
    catch (error) {
      const location = new URL(page.url());
      const status = await page.locator('#status').textContent().catch(() => '');
      throw new Error('OIDC control unavailable at ' + location.origin + location.pathname + ': ' + status);
    }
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
  let project, pinnedSource, clipTarget;
  if (clipMode) {
    // The owner explicitly selects a dedicated project, its current head, an
    // video track and an exact source version. Never choose a source.
    const id = key => {
      const value = env['MEDIA_J23_CLIP_' + key];
      assert.match(value ?? '', /^[A-Za-z0-9][A-Za-z0-9._:-]{0,127}$/u);
      return value;
    };
    clipTarget = { project: id('PROJECT_ID'), head: id('HEAD_REVISION'), timeline: id('TIMELINE_ID'),
      track: id('TRACK_ID'), source: id('SOURCE_ID'), version: id('SOURCE_VERSION') };
    assert.match(env.MEDIA_J23_CLIP_SOURCE_SHA256 ?? '', /^[a-f0-9]{64}$/u);
    for (const key of ['SOURCE_OUT_TICKS', 'RATE']) {
      assert.match(env['MEDIA_J23_CLIP_' + key] ?? '', /^[1-9][0-9]{0,8}$/u);
    }
    const selected = await call('/dev/v1/projects/' + encodeURIComponent(clipTarget.project));
    project = selected.project;
    assert.equal(project.workspaceId, workspace);
    assert.equal(project.ownerPrincipalId, env.MEDIA_J23_PRINCIPAL);
    assert.equal(project.tenantId, owner.tenant);
    assert.equal(selected.currentRevision.revisionId, clipTarget.head);
    pinnedSource = await call('/dev/v1/projects/' + encodeURIComponent(clipTarget.project)
      + '/source-artifacts/' + encodeURIComponent(clipTarget.source) + '/metadata');
    assert.equal(pinnedSource.scope, 'DEV_ONLY');
    assert.equal(pinnedSource.projectId, clipTarget.project);
    assert.equal(pinnedSource.artifactId, clipTarget.source);
    assert.equal(pinnedSource.artifactVersionId, clipTarget.version);
    assert.equal(pinnedSource.sha256, env.MEDIA_J23_CLIP_SOURCE_SHA256);
    assert.ok(pinnedSource.contentType.startsWith('video/'));
    assert.ok(Number.isSafeInteger(pinnedSource.sizeBytes) && pinnedSource.sizeBytes > 0
      && pinnedSource.sizeBytes <= 50 * 1024 * 1024);
    const hash = createHash('sha256');
    const query = new URLSearchParams({ versionId: clipTarget.version, version: 'sha256:' + pinnedSource.sha256 });
    for (let start = 0; start < pinnedSource.sizeBytes; start += 4 * 1024 * 1024) {
      const end = Math.min(start + 4 * 1024 * 1024, pinnedSource.sizeBytes) - 1;
      const response = await fetch(mediaOrigin + '/dev/v1/artifacts/'
        + encodeURIComponent(clipTarget.source) + '/content?' + query, {
        redirect: 'error', signal: AbortSignal.timeout(20000),
        headers: { Authorization: 'Bearer ' + token, 'X-Tenant-Id': owner.tenant, Range: 'bytes=' + start + '-' + end },
      });
      assert.equal(response.status, 206);
      const bytes = Buffer.from(await response.arrayBuffer());
      assert.equal(bytes.length, end - start + 1);
      hash.update(bytes);
    }
    assert.equal(hash.digest('hex'), pinnedSource.sha256);
  } else {
    ({ project } = await call('/dev/v1/projects', 'POST', {
      requestId: 'j23-' + run, selectedAuthorizedWorkspaceId: workspace, title,
    }));
  }
  assert.equal(project.workspaceId, workspace);
  assert.equal(project.ownerPrincipalId, env.MEDIA_J23_PRINCIPAL);
  if (!clipMode) assert.equal(project.title, title);
  const base = '/dev/v1/projects/' + encodeURIComponent(project.projectId);
  const edits = base + '/timelines/' + encodeURIComponent(clipTarget?.timeline ?? 'offline') + '/edits';
  const current = async () => (await call(base)).currentRevision;
  let initial = await current();
  if (!clipMode) {
    // Resolve the public SDK from the offline-installed tarball, outside the
    // repository. Compare its authenticated reads with the host observations.
    step = 'packed SDK exact project readback';
    const consumer = env.MEDIA_J23_PACKED_CONSUMER;
    assert.ok(consumer && isAbsolute(consumer), 'an installed consumer is required');
    const require = createRequire(consumer);
    const sdkPath = require.resolve('@audio-video/client/dev-project-timeline');
    assert.ok(!relative(join(dirname(consumer), 'node_modules'), sdkPath).startsWith('..'),
      'the SDK must resolve from the isolated consumer');
    const { MediaDevProjectTimelineClient } = require('@audio-video/client/dev-project-timeline');
    const sdk = new MediaDevProjectTimelineClient({ baseUrl: mediaOrigin, bearerToken: token });
    const observed = await sdk.getProject(project.projectId);
    assert.deepEqual(observed.project, project);
    assert.deepEqual(observed.currentRevision, initial);
    const exact = await sdk.getRevision(project.projectId, initial.revisionId);
    assert.deepEqual(exact.revision, initial);
  }
  step = 'timeline creation';
  if (clipMode) {
    const graph = initial.timelines.find(t => t.graph.timelineId === clipTarget.timeline)?.graph;
    const track = graph?.tracks.find(t => t.trackId === clipTarget.track);
    assert.ok(track && track.kind === 'VIDEO' && graph.scenes.some(s => s.sceneId === track.sceneId));
    const existing = graph.clips.filter(c => c.trackId === clipTarget.track);
    if (env.MEDIA_J23_MANAGED_POLICY === '1') {
      for (const clip of existing) {
        assert.match(clip.clipId, /^j23-[a-f0-9-]{36}-[abc]$/u);
        assert.deepEqual(clip.source, { artifactId: clipTarget.source, artifactVersionId: clipTarget.version });
      }
    } else assert.equal(existing.length, 0);
    assert.equal(initial.revisionId, env.MEDIA_J23_CLIP_HEAD_REVISION);
  } else if (!initial.timelines.length) {
    await call(base + '/timelines', 'POST', { requestId: 'timeline-' + run,
      expectedHeadRevisionId: initial.revisionId, timelineId: 'offline' });
    initial = await current();
  }
  if (!clipMode) {
    assert.equal(initial.timelines.length, 1);
    assert.equal(initial.timelines[0].graph.timelineId, 'offline');
    assert.equal(initial.timelines[0].graph.scenes.length, 0);
  }
  step = 'open owner timeline';
  await page.reload();
  await connect();
  await page.getByLabel('Project ID').fill(project.projectId);
  await page.getByRole('button', { name: 'Open existing project' }).click();
  await page.getByText(/Opened existing DEV_ONLY project/u).waitFor();
  async function reopenProject() {
    await page.getByLabel('Project ID').fill(project.projectId);
    await page.getByRole('button', { name: 'Open existing project' }).click();
    await page.getByText(/Opened existing DEV_ONLY project/u).waitFor();
    await page.locator('#timeline-workspace-root').getByRole('region', { name: 'Offline drafts', exact: true }).waitFor();
  }
  const item = name => drafts.locator('li[data-draft-state]', { hasText: 'Add scene ' + name });
  const id = name => item(name).locator('p').first().locator('code').last().innerText();
  const button = (name, label) => item(name).getByRole('button', { name: label, exact: true });
  const nonces = new Set();
  async function verifyLocalCustody(scene) {
    const observed = await page.evaluate(async privateValues => {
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
        plaintext: Object.hasOwn(row, 'payload') || privateValues.some(value => new TextDecoder().decode(ciphertext).includes(value)) };
    }, clipMode ? [scene, clipTarget.source, clipTarget.version, pinnedSource.sha256].filter(value => value.length >= 16) : [scene]);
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
  if (clipMode) {
    async function refreshClipPolicy() {
      if (env.MEDIA_J23_MANAGED_POLICY !== '1') return;
      refreshManagedClipPolicy();
      token = await signIn(owner);
      await call('/api/v1/workspace-context', 'PUT', { workspaceId: workspace });
      await connect();
      await reopenProject();
    }
    const clipItem = name => drafts.locator('li[data-draft-state]', { hasText: 'Put clip ' + name });
    const clipButton = (name, label) => clipItem(name).getByRole('button', { name: label, exact: true });
    const clipRequest = name => clipItem(name).locator('p').first().locator('code').last().innerText();
    const rate = env.MEDIA_J23_CLIP_RATE;
    const duration = env.MEDIA_J23_CLIP_SOURCE_OUT_TICKS;
    const existingClips = initial.timelines.find(t => t.graph.timelineId === clipTarget.timeline).graph.clips
      .filter(c => c.trackId === clipTarget.track);
    // The canonical timeline may reduce rational times to a different rate.
    // Round upward to the target clock so a new clip cannot overlap an existing one.
    const targetTicks = time => {
      const numerator = BigInt(time.ticks) * BigInt(time.rateDenominator) * BigInt(rate);
      const denominator = BigInt(time.rateNumerator);
      assert(denominator > 0n && numerator >= 0n);
      return (numerator + denominator - 1n) / denominator;
    };
    const firstTick = existingClips.reduce((end, clip) => {
      const clipEnd = targetTicks(clip.storyStart) + targetTicks(clip.storyDuration);
      return end > clipEnd ? end : clipEnd;
    }, 0n);
    const names = ['j23-' + run + '-a', 'j23-' + run + '-b', 'j23-' + run + '-c'];
    async function draftClip(name, position) {
      step = 'inspect authorized clip source ' + position;
      const live = page.locator('#timeline-workspace-root').getByRole('region', { name: 'Offline drafts', exact: true });
      await live.waitFor();
      await live.locator('#offline-draft-form select').first().selectOption(clipTarget.timeline);
      await live.locator('#offline-draft-form select').nth(1).selectOption('putClip');
      await live.getByLabel('Source artifact id').fill(clipTarget.source);
      const inspection = page.waitForResponse(response => response.request().method() === 'GET'
        && new URL(response.url()).pathname.endsWith('/source-artifacts/' + encodeURIComponent(clipTarget.source) + '/metadata'));
      await live.getByRole('button', { name: 'Inspect source' }).click();
      const inspected = await inspection;
      if (inspected.status() !== 200) throw new Error('Source inspection returned HTTP ' + inspected.status());
      await live.getByText(clipTarget.version, { exact: true }).waitFor();
      await live.getByText(pinnedSource.sha256, { exact: true }).waitFor();
      const trackSelect = live.locator('#offline-draft-form fieldset select');
      const options = await trackSelect.locator('option').evaluateAll(nodes => nodes.map(node => node.value));
      const selectedTimeline = await live.locator('#offline-draft-form select').first().inputValue();
      if (!options.includes(clipTarget.track)) throw new Error('Track option unavailable: ' + JSON.stringify({ options, selectedTimeline, expectedTimeline: clipTarget.timeline }));
      await trackSelect.selectOption(clipTarget.track);
      const count = sent.length;
      await context.setOffline(true);
      await page.getByTestId('offline-link-state').filter({ hasText: 'Offline' }).waitFor();
      await live.getByLabel('Clip id').fill(name);
      assert.equal(await trackSelect.inputValue(), clipTarget.track);
      const fields = { sourceIn: '0', sourceOut: duration, sourceRate: rate, sourceDenominator: '1',
        storyStart: (firstTick + BigInt(duration) * BigInt(position)).toString(), storyDuration: duration,
        storyRate: rate, storyDenominator: '1' };
      for (const [field, value] of Object.entries(fields)) await live.getByLabel(field, { exact: true }).fill(value);
      await live.getByRole('button', { name: 'Save as offline draft' }).click();
      const requestId = await clipRequest(name);
      await verifyLocalCustody(name);
      await page.reload({ waitUntil: 'domcontentloaded' });
      assert.equal(await clipRequest(name), requestId);
      assert.equal(sent.length, count);
      return requestId;
    }
    async function reviewClip(name, requestId) {
      await context.setOffline(false);
      await connect();
      await reopenProject();
      assert.equal(await clipRequest(name), requestId);
      await clipButton(name, 'Review and replay').click();
      await clipItem(name).getByLabel('Draft review').waitFor();
    }
    function graphOf(revision) {
      return revision.timelines.find(t => t.graph.timelineId === clipTarget.timeline).graph;
    }
    function checkClip(revision, name) {
      const clip = graphOf(revision).clips.find(c => c.clipId === name);
      assert.ok(clip);
      assert.equal(clip.trackId, clipTarget.track);
      assert.deepEqual(clip.source, { artifactId: clipTarget.source, artifactVersionId: clipTarget.version });
      assert.equal(clip.sourceOut.ticks, duration);
      assert.equal(clip.sourceOut.rateNumerator, rate);
    }
    await refreshClipPolicy();
    const first = await draftClip(names[0], 0);
    await reviewClip(names[0], first);
    await clipButton(names[0], 'Confirm replay').click();
    await drafts.getByText('No offline drafts.').waitFor();
    assert.equal(sent.length, 1);
    assert.equal(sent[0].requestId, first);
    assert.equal(sent[0].expectedHeadRevisionId, initial.revisionId);
    const applied = await current();
    assert.equal(applied.parentRevisionId, initial.revisionId);
    checkClip(applied, names[0]);

    const second = await draftClip(names[1], 1);
    step = 'competing owner edit';
    const graph = graphOf(applied);
    const sceneOrder = Math.max(-1, ...graph.scenes.map(s => s.order)) + 1;
    const competing = await call(edits, 'POST', { requestId: 'compete-' + run,
      expectedHeadRevisionId: applied.revisionId, edits: [{ type: 'addScene', sceneId: 'j23-other-' + run, order: sceneOrder }] });
    await reviewClip(names[1], second);
    await clipItem(names[1]).getByTestId('offline-conflict').waitFor();
    assert.equal(await clipButton(names[1], 'Confirm replay').count(), 0);
    await clipButton(names[1], 'Keep mine (rebase onto current head)').click();
    await page.getByTestId('offline-draft-status').filter({ hasText: 'Kept mine' }).waitFor();
    const rebased = await clipRequest(names[1]);
    assert.notEqual(rebased, second);
    assert.equal(sent.length, 1);
    await refreshClipPolicy();
    step = 'replay rebased clip';
    await clipButton(names[1], 'Review and replay').click();
    await clipButton(names[1], 'Confirm replay').click();
    try { await drafts.getByText('No offline drafts.').waitFor(); }
    catch (error) {
      const message = await page.getByTestId('offline-draft-status').textContent().catch(() => '');
      const outcome = await clipItem(names[1]).locator('[role="status"]').allTextContents();
      throw new Error('Rebased clip was not removed: ' + message + ' ' + outcome.join(' ') + ' (HTTP ' + status + ')', { cause: error });
    }
    assert.equal(sent.length, 2);
    assert.equal(sent[1].requestId, rebased);
    assert.equal(sent[1].expectedHeadRevisionId, competing.revision.revisionId);
    const final = await current();
    assert.equal(final.parentRevisionId, competing.revision.revisionId);
    checkClip(final, names[0]); checkClip(final, names[1]);

    await refreshClipPolicy();
    const lost = await draftClip(names[2], 2);
    await reviewClip(names[2], lost);
    step = 'lose clip acknowledgement and receipt';
    let committed;
    const editUrl = '**' + edits, receiptUrl = editUrl + '/receipt';
    const dropReply = async route => {
      const response = await route.fetch({ maxRedirects: 0, maxRetries: 0 });
      if (response.status() === 201) committed = (await response.json()).revision;
      await route.abort('failed');
    };
    const failedLookup = page.waitForEvent('requestfailed', {
      predicate: r => r.method() === 'POST' && new URL(r.url()).pathname === edits + '/receipt',
    });
    const dropLookup = route => route.abort('failed');
    await page.route(editUrl, dropReply);
    await page.route(receiptUrl, dropLookup);
    await clipButton(names[2], 'Confirm replay').click();
    assert.deepEqual((await failedLookup).postDataJSON(), sent[2]);
    await clipItem(names[2]).getByText(/OUTCOME_UNKNOWN: The host did not confirm/u).first().waitFor();
    assert.equal(committed?.parentRevisionId, final.revisionId);
    assert.equal(sent.length, 3);
    assert.equal(sent[2].requestId, lost);
    await page.unroute(editUrl, dropReply); await page.unroute(receiptUrl, dropLookup);
    await context.close();
    await verifyFreshProfile();
    await openProfile(true);
    await page.getByTestId('offline-link-state').filter({ hasText: 'Offline' }).waitFor();
    assert.equal(await clipRequest(names[2]), lost);
    assert.equal(await clipItem(names[2]).getAttribute('data-draft-state'), 'OUTCOME_UNKNOWN');
    await context.setOffline(false); await connect(); await reopenProject();
    const lookup = page.waitForResponse(r => r.request().method() === 'POST'
      && new URL(r.url()).pathname === edits + '/receipt');
    await clipButton(names[2], 'Review and replay').click();
    const receipt = await lookup;
    assert.equal(receipt.status(), 200);
    assert.deepEqual(receipt.request().postDataJSON(), sent[2]);
    assert.deepEqual(await receipt.json(), { scope: 'DEV_ONLY', outcome: 'APPLIED',
      requestId: lost, revisionId: committed.revisionId });
    await clipItem(names[2]).getByText(/The host receipt confirms the original request/u).waitFor();
    assert.equal(await clipButton(names[2], 'Confirm replay').count(), 0);
    await clipButton(names[2], 'Confirm receipt and remove local draft').click();
    await drafts.getByText('No offline drafts.').waitFor();
    assert.equal(sent.length, 3);
    for (const name of names) checkClip(committed, name);
    token = await signIn(owner);
    assert.deepEqual(await current(), committed);
    assert.deepEqual((await call(base + '/revisions/' + committed.revisionId)).revision, committed);
    console.log(JSON.stringify({ projectId: project.projectId, revisionId: committed.revisionId, edits: sent.length }));
  } else {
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
  }
} catch (error) {
  if (/^(OIDC control unavailable at |Track option unavailable: |Live workspace unavailable: )/u.test(error.message ?? '')) console.error(error.message);
  console.error(error.name, error.cause?.code, error.stack?.split("\n").filter(l => l.includes("dev-installed-offline-edit.mjs:")).slice(0,2));
  console.error('Installed offline edit failed at ' + step + ' ' + status + ' run=' + run);
  process.exitCode = 1;
} finally {
  await context?.close();
  if (profile) rmSync(profile, { recursive: true, force: true });
  await server?.close();
}

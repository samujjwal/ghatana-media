// Verify the installed interactive package and its actual browser playback.
import assert from 'node:assert/strict';
import { execFileSync } from 'node:child_process';
import { createHash } from 'node:crypto';
import { createServer } from 'node:http';
import { mkdtempSync, readFileSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { extname, join } from 'node:path';
import { chromium } from 'playwright';

const sha = bytes => createHash('sha256').update(bytes).digest('hex');
export async function verifyInteractive(call, token, tenant, source, digest, key) {
  const video = { artifactId: source.artifactId, artifactVersionId: source.artifactVersionId };
  const request = { requestId: key + '-demo', title: 'Generated panorama choices', startNodeId: 'intro',
    sourceTruth: { kind: 'CURATED', curationNote: 'Ghatana Media development generator assembled the nonhuman panorama.' },
    nodes: [
      { id: 'intro', label: 'Panorama', video, choices: [
        { id: 'left', label: 'Left branch', to: 'left' }, { id: 'right', label: 'Right branch', to: 'right' }] },
      { id: 'left', label: 'Left ending', video, choices: [] },
      { id: 'right', label: 'Right ending', video, choices: [] },
    ] };
  const result = await call('/dev/v1/interactive-demos', 'POST', request, [200, 201]);
  const response = await fetch('http://127.0.0.1:18090' + result.packagePath, {
    redirect: 'error', signal: AbortSignal.timeout(60000),
    headers: { Authorization: 'Bearer ' + token, 'X-Tenant-Id': tenant },
  });
  assert.equal(response.status, 200);
  const zip = Buffer.from(await response.arrayBuffer());
  assert.ok(zip.length <= 64 * 1024 * 1024);
  assert.equal(sha(zip), result.lineage.package.zipSha256);
  const dir = mkdtempSync(join(tmpdir(), 'media-j28-demo-'));
  let server, browser;
  try {
    execFileSync('python3', ['-c', `import io, pathlib, stat, sys, zipfile
root=pathlib.Path(sys.argv[1])
with zipfile.ZipFile(io.BytesIO(sys.stdin.buffer.read())) as z:
    files=z.infolist()
    assert len(files)<=100 and sum(f.file_size for f in files)<=64*1024*1024
    names=set()
    for f in files:
        p=pathlib.PurePosixPath(f.filename)
        assert not p.is_absolute() and '..' not in p.parts and f.filename not in names
        assert not stat.S_ISLNK(f.external_attr >> 16) and not f.is_dir()
        names.add(f.filename)
        target=root.joinpath(*p.parts)
        target.parent.mkdir(parents=True,exist_ok=True)
        target.write_bytes(z.read(f))
`, dir], { input: zip, timeout: 30000 });
    const manifest = JSON.parse(readFileSync(join(dir, 'manifest.json'), 'utf8'));
    assert.equal(manifest.sourceTruth.kind, 'CURATED');
    assert.equal(manifest.nodes.length, 3);
    for (const node of manifest.nodes) {
      assert.equal(node.video.sha256, digest);
      assert.equal(sha(readFileSync(join(dir, node.video.path))), digest);
    }
    const mime = { '.html': 'text/html', '.js': 'text/javascript', '.css': 'text/css',
      '.json': 'application/json', '.mp4': 'video/mp4' };
    server = createServer((req, res) => {
      const path = new URL(req.url, 'http://localhost').pathname.slice(1);
      if (!/^(index\.html|player\.(js|css)|manifest\.json|assets\/[0-9a-f]{64}\.mp4)$/.test(path)) {
        res.writeHead(404).end(); return;
      }
      try {
        const bytes = readFileSync(join(dir, path));
        res.writeHead(200, { 'Content-Type': mime[extname(path)] ?? 'application/octet-stream',
          'Cache-Control': 'no-store', 'Content-Length': bytes.length });
        res.end(bytes);
      } catch { res.writeHead(404).end(); }
    });
    await new Promise(resolve => server.listen(0, '127.0.0.1', resolve));
    const origin = 'http://127.0.0.1:' + server.address().port;
    browser = await chromium.launch({ headless: true, ...(process.env.MEDIA_DEV_CHROMIUM_EXECUTABLE
      ? { executablePath: process.env.MEDIA_DEV_CHROMIUM_EXECUTABLE } : {}) });
    const page = await browser.newPage();
    const external = [];
    page.on('request', req => {
      if (!req.url().startsWith(origin + '/') && !req.url().startsWith('blob:')) external.push(req.url());
    });
    await page.goto(origin + '/index.html');
    await page.waitForSelector('#demo[data-state=ready]');
    assert.equal(await page.locator('#truth').getAttribute('data-truth'), 'curated');
    await page.locator('#play').click();
    await page.waitForFunction(() => document.querySelector('#video').currentTime > 0.1);
    await page.waitForFunction(() => document.querySelectorAll('#choices button:not([disabled])').length === 2,
      null, { timeout: 20000 });
    await page.locator('#choices [data-choice=left]').click();
    await page.waitForSelector('#demo[data-state=ready]');
    assert.equal(await page.locator('#scene-heading').innerText(), 'Left ending');
    assert.deepEqual(external, []);
    const asset = join(dir, manifest.nodes[0].video.path);
    const original = readFileSync(asset);
    const changed = Buffer.from(original);
    changed[0] ^= 1;
    try {
      writeFileSync(asset, changed);
      await page.reload();
      await page.waitForSelector('#demo[data-state=refused]');
      assert.match(await page.locator('#fault').innerText(), /ASSET_DIGEST_MISMATCH/);
      assert.equal(await page.locator('#play').isDisabled(), true);
    } finally { writeFileSync(asset, original); }
    const replay = await call('/dev/v1/interactive-demos', 'POST', request);
    assert.equal(replay.demoId, result.demoId);
    assert.equal(replay.replayed, true);
    const reopened = await call('/dev/v1/interactive-demos/' + encodeURIComponent(result.demoId));
    assert.equal(reopened.artifact.sha256, result.artifact.sha256);
    return { demoId: result.demoId, version: result.artifact.artifactVersionId,
      sha256: result.artifact.sha256, zipSha256: sha(zip) };
  } finally {
    await browser?.close();
    if (server) await new Promise(resolve => server.close(resolve));
    rmSync(dir, { recursive: true, force: true });
  }
}

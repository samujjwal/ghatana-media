import assert from 'node:assert/strict';
import { createHash, randomBytes } from 'node:crypto';
import { chromium } from 'playwright';

export function localPortOffset(offsetText = '0') {
  if (!/^(?:0|[1-9][0-9]{0,4})$/u.test(offsetText) || Number(offsetText) > 40000) {
    throw new Error('MEDIA_LOCAL_DEV_PORT_OFFSET must be an integer from 0 to 40000');
  }
  return Number(offsetText);
}
const portOffset = localPortOffset(process.env.MEDIA_LOCAL_DEV_PORT_OFFSET);
export const mediaOrigin = 'http://127.0.0.1:' + (18090 + portOffset);
export const issuer = 'http://127.0.0.1:' + (18180 + portOffset) + '/realms/ghatana-media';
const redirect = 'http://127.0.0.1:4178/dev-project-timeline.html';
export const client = 'ghatana-media-explorer';
const nonce = () => randomBytes(32).toString('base64url');
export async function signIn(owner, selectedClient = client) {
  const verifier = nonce();
  const state = nonce();
  const query = new URLSearchParams({
    client_id: selectedClient, redirect_uri: redirect, response_type: 'code', scope: 'openid', state,
    code_challenge: createHash('sha256').update(verifier).digest('base64url'), code_challenge_method: 'S256',
  });
  const executablePath = process.env.MEDIA_DEV_CHROMIUM_EXECUTABLE;
  const browser = await chromium.launch({ headless: true, ...(executablePath ? { executablePath } : {}) });
  try {
    const page = await browser.newPage({ serviceWorkers: 'block' });
    let callback;
    await page.route('**/*', async route => {
      const url = new URL(route.request().url());
      if (url.origin === new URL(issuer).origin) {
        // Playwright does not route every hop of an HTTP redirect chain. Consume
        // the issuer's callback locally before it can reach another loopback process.
        if (route.request().isNavigationRequest() && route.request().method() === 'POST') {
          const response = await route.fetch({ maxRedirects: 0 });
          const location = response.headers().location;
          if (location && [302, 303].includes(response.status())) {
            const next = new URL(location, issuer);
            if (next.origin + next.pathname === redirect) {
              callback = next.searchParams;
              return route.fulfill({ status: 200, contentType: 'text/plain', body: 'Signed in' });
            }
            return route.abort();
          }
          return route.fulfill({ response });
        }
        return route.continue();
      }
      if (url.origin + url.pathname === redirect) return route.fulfill({ status: 200, body: 'Signed in' });
      return route.abort();
    });
    await page.goto(issuer + '/protocol/openid-connect/auth?' + query);
    assert.equal(new URL(page.url()).origin, new URL(issuer).origin);
    await page.locator('#username').fill(owner.username);
    await page.locator('#password').fill(owner.password);
    await page.locator('#kc-login').click();
    await page.getByText('Signed in', { exact: true }).waitFor();
    const params = callback;
    assert.ok(params);
    assert.equal(params.get('state'), state);
    assert.ok(params.get('code'));
    const response = await fetch(issuer + '/protocol/openid-connect/token', {
      method: 'POST', redirect: 'error', signal: AbortSignal.timeout(15000),
      body: new URLSearchParams({ grant_type: 'authorization_code', client_id: selectedClient, redirect_uri: redirect,
        code: params.get('code'), code_verifier: verifier }),
    });
    assert.equal(response.status, 200);
    const { access_token: token } = await response.json();
    const claims = JSON.parse(Buffer.from(token.split('.')[1], 'base64url'));
    assert.equal(claims.iss, issuer);
    assert.equal(claims.sub, owner.subject);
    assert.equal(claims.tenant_id, owner.tenant);
    if (selectedClient !== client) {
      assert.equal(claims.azp, selectedClient);
      assert.ok(claims.exp - claims.iat > 600 && claims.exp - claims.iat <= 900);
    }
    return token;
  } finally {
    await browser.close();
  }
}

const TEST_CLIENT_ID = "media-experience-explorer-browser-test";

export function testOidcEnvironment(port) {
  return {
    VITE_MEDIA_OIDC_ISSUER: `http://127.0.0.1:${port}/__test-oidc/realms/media`,
    VITE_MEDIA_OIDC_CLIENT_ID: TEST_CLIENT_ID,
  };
}

/** Use the genuine DEV test identity token at the host boundary, delivered through the page's PKCE exchange. */
export async function installTestOidc(page, port, accessToken) {
  const issuer = `http://127.0.0.1:${port}/__test-oidc/realms/media`;
  await page.route(`${issuer}/.well-known/openid-configuration`, async (route) => route.fulfill({
    status: 200,
    contentType: "application/json",
    body: JSON.stringify({
      issuer,
      authorization_endpoint: `${issuer}/authorize`,
      token_endpoint: `${issuer}/token`,
    }),
  }));
  await page.route(`${issuer}/authorize**`, async (route) => {
    const request = new URL(route.request().url());
    if (request.searchParams.get("response_type") !== "code"
      || request.searchParams.get("client_id") !== TEST_CLIENT_ID
      || request.searchParams.get("code_challenge_method") !== "S256") {
      return route.fulfill({ status: 400, body: "invalid test OIDC request" });
    }
    const redirectUri = request.searchParams.get("redirect_uri");
    const state = request.searchParams.get("state");
    if (!redirectUri || !state || !request.searchParams.get("code_challenge")) {
      return route.fulfill({ status: 400, body: "incomplete test OIDC request" });
    }
    const callback = new URL(redirectUri);
    callback.searchParams.set("state", state);
    callback.searchParams.set("code", "dev-browser-test-code");
    await route.fulfill({ status: 302, headers: { location: callback.toString() } });
  });
  await page.route(`${issuer}/token`, async (route) => {
    const form = new URLSearchParams(route.request().postData() ?? "");
    if (form.get("grant_type") !== "authorization_code"
      || form.get("client_id") !== TEST_CLIENT_ID
      || form.get("code") !== "dev-browser-test-code"
      || !form.get("code_verifier")) {
      return route.fulfill({ status: 400, body: "invalid test PKCE exchange" });
    }
    const token = typeof accessToken === "function" ? accessToken() : accessToken;
    await route.fulfill({
      status: 200,
      contentType: "application/json",
      body: JSON.stringify({ access_token: token, token_type: "Bearer", expires_in: 300 }),
    });
  });
}

export async function signInWithConfiguredOidc(page) {
  await page.getByRole("button", { name: "Sign in with configured identity provider" }).click();
}

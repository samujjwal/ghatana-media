import assert from "node:assert/strict";
import test from "node:test";
import { formatDiagnosticError, redactDiagnosticText } from "./dev-oidc-diagnostics.mjs";

test("OIDC diagnostics keep useful status and source locations while stripping URL query credentials", () => {
  const diagnostic = redactDiagnosticText(
    "Timeout at https://issuer.example/realms/media/protocol/openid-connect/auth?client_id=studio&code=auth-code-123&state=state-secret: status=401 file:///home/alice/project/test/browser.mjs:41:9",
    { homeDirectory: "/home/alice" },
  );

  assert.match(diagnostic, /\/realms\/media\/protocol\/openid-connect\/auth\?client_id=\[REDACTED\]&code=\[REDACTED\]&state=\[REDACTED\]/u);
  assert.match(diagnostic, /status=401/u);
  assert.match(diagnostic, /~\/project\/test\/browser\.mjs:41:9/u);
  assert.doesNotMatch(diagnostic, /auth-code-123|state-secret|\/home\/alice/u);
});

test("fatal diagnostics remove credentials, bearer and JWT values, and test identity strings", () => {
  const error = new Error(
    "request failed Authorization: Bearer live-access-token code_verifier=pkce-verifier password=test-password owner=dev-owner",
  );
  const output = formatDiagnosticError(error, {
    secrets: ["test-password", "dev-owner", "live-access-token", "pkce-verifier"],
    homeDirectory: "/home/tester",
  });
  const jwt = "eyJabcdefghijk.eyJabcdefghijk.eyJabcdefghijk";
  const jwtOutput = redactDiagnosticText(`browser failed ${jwt}`, { homeDirectory: "/home/tester" });

  for (const secret of ["live-access-token", "pkce-verifier", "test-password", "dev-owner"]) {
    assert.ok(!output.includes(secret), `diagnostic must hide ${secret}`);
  }
  assert.match(output, /Authorization: Bearer \[REDACTED\]/u);
  assert.match(jwtOutput, /\[REDACTED_JWT\]/u);
});

test("diagnostic formatter preserves assertion stack line numbers and redacts nested causes", () => {
  const cause = new Error("failed callback ?code=one-time-code");
  const error = new Error("browser assertion failed", { cause });
  const output = formatDiagnosticError(error, { secrets: ["one-time-code"], homeDirectory: "/home/runner" });

  assert.match(output, /browser assertion failed/u);
  assert.match(output, /Caused by:/u);
  assert.doesNotMatch(output, /one-time-code/u);
  assert.match(output, /dev-oidc-diagnostics\.test\.mjs:\d+:\d+/u);
});

import assert from "node:assert/strict";
import { readFile } from "node:fs/promises";
import { fileURLToPath } from "node:url";
import test from "node:test";
import { isExactJ01ProjectListRead, isExactJ01WorkspaceSelection } from "../vite.config.mjs";

const appRoot = new URL("../", import.meta.url);
const read = (path) => readFile(new URL(path, appRoot), "utf8");

test("J-01 first-use returns only through its fixed destination and preserves the existing DEV OIDC flow", async () => {
  const [html, source, client] = await Promise.all([
    read("dev-project-timeline.html"), read("src/dev-project-timeline.ts"), read("src/j01-first-use-client.ts"),
  ]);
  assert.match(html, /id="j01-oidc-login"[^>]*hidden/u);
  assert.match(html, /id="j01-workspace-id"[^>]*pattern="\[A-Za-z0-9\]\[A-Za-z0-9\._:-\]\{0,127\}"/u);
  assert.match(html, /This page does not enumerate workspaces/u);
  assert.match(html, /Runtime admission is NOT_ADMITTED/u);
  assert.match(source, /preserveJ01ReturnTarget\(browserDeps\(\)\.storage\)/u);
  assert.match(source, /destination === J01_RETURN_TARGET[\s\S]*?startJ01Session\(session\)/u);
  assert.match(source, /return connectWithToken\(session\.accessToken\)/u);
  assert.match(source, /await j01Client\.confirmWorkspaceSelection\(requestedWorkspaceId\)[\s\S]*?window\.location\.hash = "find-projects"/u);
  assert.match(source, /clearJ01ProjectList\("UNKNOWN: the current project-list page could not be confirmed/u);
  assert.match(source, /j01ProjectsList\.replaceChildren\(\);[\s\S]*?j01ProjectsStatus\.textContent = reset/u);
  assert.match(client, /JSON\.stringify\(\{ workspaceId \}\)/u);
  assert.match(client, /cache: "no-store"/u);
  assert.match(client, /current\.snapshotRef !== page\.snapshotRef/u);
  assert.doesNotMatch(client, /localStorage|indexedDB/u);
});

test("local proxy forwards only exact workspace selection and project-list query shapes", () => {
  assert.equal(isExactJ01WorkspaceSelection("PUT", "/api/v1/workspace-context"), true);
  for (const [method, path] of [
    ["GET", "/api/v1/workspace-context"],
    ["PUT", "/api/v1/workspace-context/"],
    ["PUT", "/api/v1/workspace-context?workspaceId=workspace-1"],
  ]) assert.equal(isExactJ01WorkspaceSelection(method, path), false, `${method} ${path}`);

  for (const path of [
    "/api/v1/projects?workspaceId=workspace-1",
    "/api/v1/projects?pageToken=cursor-1&workspaceId=workspace-1",
  ]) assert.equal(isExactJ01ProjectListRead("GET", path), true, path);
  for (const [method, path] of [
    ["POST", "/api/v1/projects?workspaceId=workspace-1"],
    ["GET", "/api/v1/projects/foreign?workspaceId=workspace-1"],
    ["GET", "/api/v1/projects?workspaceId=workspace-1&workspaceId=workspace-2"],
    ["GET", "/api/v1/projects?workspaceId=workspace-1&pageToken=one&pageToken=two"],
    ["GET", "/api/v1/projects?workspaceId=workspace-1&search=local"],
    ["GET", "/api/v1/projects?workspaceId=bad%2Fworkspace"],
    ["GET", "/api/v1/projects?workspaceId=workspace-1&pageToken=%ZZ"],
  ]) assert.equal(isExactJ01ProjectListRead(method, path), false, `${method} ${path}`);
});

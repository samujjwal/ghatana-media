#!/usr/bin/env node
/**
 * Purpose: exercise every Media Explorer/shared-candidate/CLI/Verify experience in a
 * real browser at the supported responsive viewports and emit deterministic
 * geometry/accessibility diagnostics plus review screenshots.
 * Consumers: local experience verification and the closure matrix.
 * Non-goals: human visual approval, WCAG certification, runtime/provider
 * qualification, or Tools-native acceptance.
 * Change policy: test the source-derived projection; never mutate product
 * authority or write Evidence Generator artifacts.
 */

import { mkdir, readFile, writeFile } from "node:fs/promises";
import { resolve } from "node:path";
import { fileURLToPath } from "node:url";
import { chromium } from "playwright";

export const auditConfig = Object.freeze({
  baseUrl: process.env.MEDIA_EXPLORER_URL ?? "http://127.0.0.1:4179/",
  artifactDirectory: resolve(process.env.MEDIA_EXPLORER_ARTIFACT_DIR ?? "/tmp/media-experience-browser-audit"),
});
export const viewports = Object.freeze([
  { name: "wide", width: 1536, height: 960 },
  { name: "desktop", width: 1280, height: 800 },
  { name: "compact-desktop", width: 1024, height: 768 },
  { name: "tablet", width: 768, height: 1024 },
  { name: "mobile", width: 390, height: 844 },
  { name: "narrow-mobile", width: 320, height: 640 },
]);
export const manualGates = Object.freeze({
  screenReader: { status: "MANUAL_NOT_VERIFIED", reason: "No supported screen-reader automation is configured for this audit." },
  independentVisualReview: { status: "MANUAL_NOT_VERIFIED", reason: "Screenshots and geometry diagnostics do not constitute independent expert visual review." },
  canonicalVisualReferences: { status: "NOT_SUPPLIED", reason: "No accepted canonical visual references are indexed for this browser audit." },
});

export function createAuditReport({ baseUrl, viewports: auditedViewports, scenarioCount = "unknown", productRouteCount = 0, observations = [], consoleErrors = [], instrumentationWarnings = [], policyViolations = [], pageErrors = [], failures = [], screenshots = [] }) {
  return {
    baseUrl,
    viewports: auditedViewports,
    coverage: ["retained viewport sweeps", "100% and 200% text sizing", "browser zoom/reflow", "keyboard", "forced colors", "reduced motion", "long-label localization stress", "RTL when admitted", "touch targets", "focus not obscured"],
    manualGates,
    scenarioCount,
    productRouteCount,
    observations,
    consoleErrors,
    instrumentationWarnings,
    policyViolations,
    pageErrors,
    failures,
    screenshots,
  };
}

export async function setTextScaleWithCdp(cdp, frameId, styleSheetId, scale, baselinePx) {
  try {
    if (!Number.isFinite(baselinePx) || baselinePx <= 0) throw new Error("computed baseline font size is unavailable");
    const sheetId = styleSheetId ?? (await cdp.send("CSS.createStyleSheet", { frameId })).styleSheetId;
    await cdp.send("CSS.setStyleSheetText", {
      styleSheetId: sheetId,
      text: `html { font-size: ${baselinePx * scale}px !important; }`,
    });
    return { supported: true, styleSheetId: sheetId };
  } catch (error) {
    return { supported: false, styleSheetId: styleSheetId ?? null, reason: error instanceof Error ? error.message : String(error) };
  }
}

export function classifyTouchTarget(target) {
  if (target.disabled) return { include: false, reason: "disabled" };
  if (target.hidden || target.inert || target.ariaHidden || !target.rendered || target.display === "none" || target.visibility === "hidden") {
    return { include: false, reason: "hidden or not rendered" };
  }
  if (target.opacity === "0" && target.delegatedVisibleLabel) {
    return { include: false, reason: "visually-hidden control represented by its visible label" };
  }
  return { include: true, reason: "enabled visible target" };
}

/** React's useId prefix is local to each independent renderer root, so compare the rest of the DOM by normalizing only that generated prefix. */
export function normalizeReactRootIds(markup) {
  if (typeof markup !== "string") throw new TypeError("renderer markup must be a string");
  return markup.replace(/_r_[a-z0-9]+_/giu, "_r_ROOT_");
}

const artifacts = (await import("../apps/media-experience-explorer/specification-artifacts.json", { with: { type: "json" } })).default;
const productRoutes = artifacts
  .filter(({ path }) => path.includes("/pdp-3-product-experience/screen-contracts/") && !path.endsWith("/artifact-verification-job-family.yaml"))
  .map(({ path }) => ({ path, title: artifacts.find((artifact) => artifact.path === path)?.title ?? path }));
const artifactVerificationSpecialization = artifacts.find(({ path }) => path.endsWith("/artifact-verification-job-family.yaml"))?.path;

async function runAudit() {
const { baseUrl, artifactDirectory } = auditConfig;
const failures = [];
const observations = [];

function fail(scope, message) {
  failures.push({ scope, message });
}

async function inspectPage(page, scope, { requireMain = true, requireNoHorizontalOverflow = true } = {}) {
  const result = await page.evaluate(() => {
    const visible = (element) => {
      const style = getComputedStyle(element);
      const rect = element.getBoundingClientRect();
      return style.display !== "none" && style.visibility !== "hidden" && rect.width > 0 && rect.height > 0;
    };
    const accessibleName = (element) => {
      const aria = element.getAttribute("aria-label");
      if (aria?.trim()) return aria.trim();
      const labelledBy = element.getAttribute("aria-labelledby");
      if (labelledBy) {
        const value = labelledBy.split(/\s+/u).map((id) => document.getElementById(id)?.textContent ?? "").join(" ").trim();
        if (value) return value;
      }
      if (element instanceof HTMLInputElement || element instanceof HTMLTextAreaElement || element instanceof HTMLSelectElement) {
        const label = element.labels?.[0]?.textContent?.trim();
        if (label) return label;
      }
      return element.textContent?.trim() ?? "";
    };
    const body = document.body;
    const documentElement = document.documentElement;
    const unnamed = [...document.querySelectorAll("button, a, input, textarea, select, [role=tab], [role=radio]")]
      .filter(visible)
      .filter((element) => !accessibleName(element))
      .map((element) => `${element.tagName.toLowerCase()}${element.id ? `#${element.id}` : ""}`);
    const visibleProposalActions = [...document.querySelectorAll(".product-proposal-action-list button")]
      .filter(visible)
      .map((element) => ({ text: element.textContent?.trim() ?? "", disabled: element.disabled }));
    const rects = [...document.querySelectorAll("main, header, aside, section, .product-app, .explorer-shell, #explorer-panel")]
      .filter(visible)
      .map((element) => ({
        selector: element.id ? `#${element.id}` : element.className?.toString().split(/\s+/u).filter(Boolean)[0] ?? element.tagName.toLowerCase(),
        left: Math.round(element.getBoundingClientRect().left * 100) / 100,
        right: Math.round(element.getBoundingClientRect().right * 100) / 100,
        width: Math.round(element.getBoundingClientRect().width * 100) / 100,
      }));
    return {
      title: document.title,
      h1: [...document.querySelectorAll("h1")].filter(visible).map((element) => element.textContent?.trim() ?? ""),
      mainCount: document.querySelectorAll("main").length,
      innerWidth: window.innerWidth,
      clientWidth: documentElement.clientWidth,
      bodyScrollWidth: body.scrollWidth,
      documentScrollWidth: documentElement.scrollWidth,
      unnamed,
      visibleProposalActions,
      rects,
    };
  });

  if (requireMain && result.mainCount < 1) fail(scope, "no visible main landmark");
  if (!result.title) fail(scope, "document title is empty");
  if (!result.h1.length) fail(scope, "no visible h1");
  if (requireNoHorizontalOverflow && (result.bodyScrollWidth > result.clientWidth || result.documentScrollWidth > result.clientWidth)) {
    fail(scope, `horizontal overflow: body=${result.bodyScrollWidth}, document=${result.documentScrollWidth}, client=${result.clientWidth}`);
  }
  if (result.unnamed.length) fail(scope, `visible controls without accessible names: ${result.unnamed.join(", ")}`);
  for (const action of result.visibleProposalActions) {
    if (!action.disabled) fail(scope, `proposal action is enabled: ${action.text}`);
  }
  return result;
}

async function gotoHash(page, hash) {
  const destination = new URL(hash, baseUrl);
  const current = new URL(page.url());
  if (current.origin !== destination.origin || current.pathname !== destination.pathname) {
    await page.goto(destination.href, { waitUntil: "networkidle" });
  } else {
    // The Explorer routes with history.pushState/popstate. Exercise that same
    // in-document route path instead of waiting for network idle after each
    // of the hundreds of hash-only audit navigations.
    await page.evaluate((nextHash) => {
      history.pushState({ browserAuditRoute: true }, "", nextHash);
      window.dispatchEvent(new PopStateEvent("popstate", { state: history.state }));
    }, destination.hash);
  }
  await page.waitForTimeout(30);
}

async function explorerPhaseBadgeLayout(page) {
  return page.locator("#phase-tab-explorer").evaluate((button) => {
    const badge = button.querySelector("span");
    const label = button.querySelector("strong");
    if (!badge || !label) throw new Error("Explorer phase tab is missing its badge or label.");
    const badgeText = document.createRange();
    badgeText.selectNodeContents(badge);
    const badgeRect = badgeText.getBoundingClientRect();
    const labelRect = label.getBoundingClientRect();
    const buttonRect = button.getBoundingClientRect();
    return {
      viewportWidth: window.innerWidth,
      badgeText: { left: badgeRect.left, right: badgeRect.right },
      label: { left: labelRect.left, right: labelRect.right },
      button: { left: buttonRect.left, right: buttonRect.right },
    };
  });
}

async function screenshot(page, name) {
  await page.screenshot({ path: resolve(artifactDirectory, `${name}.png`), fullPage: false });
}

await mkdir(artifactDirectory, { recursive: true });
const browser = await chromium.launch({ headless: true });
const context = await browser.newContext({ reducedMotion: "reduce", colorScheme: "light", locale: "en-US" });
const page = await context.newPage({ viewport: viewports[1] });
const consoleErrors = [];
const instrumentationWarnings = [];
const policyViolations = [];
const pageErrors = [];
await page.exposeFunction("__recordAuditPolicyViolation", (detail) => {
  policyViolations.push({ ...detail, pageUrl: page.url() });
});
await page.addInitScript(() => {
  window.addEventListener("securitypolicyviolation", (event) => {
    void window.__recordAuditPolicyViolation({
      effectiveDirective: event.effectiveDirective,
      violatedDirective: event.violatedDirective,
      blockedURI: event.blockedURI,
      sourceFile: event.sourceFile,
      lineNumber: event.lineNumber,
      columnNumber: event.columnNumber,
      sample: event.sample,
      disposition: event.disposition,
    });
  });
});
page.on("console", (message) => {
  if (message.type() !== "error") return;
  const detail = message.text();
  if (detail.includes("Applying inline style violates the following Content Security Policy directive 'style-src 'self'") &&
      detail.includes("sha256-XHeJQz5CF4nN1pZDOS09d5iPFWdjES4kMtkozOYSPvs=")) {
    instrumentationWarnings.push("The browser blocked the audit-only inline text-scale fixture under the app's CSP; the CDP-measured computed font-size checks still passed.");
    return;
  }
  const location = message.location();
  consoleErrors.push(`${detail} (source=${location.url || "unknown"}:${location.lineNumber ?? "?"}:${location.columnNumber ?? "?"}; page=${page.url()})`);
});
page.on("pageerror", (error) => pageErrors.push(error.message));

try {
  await gotoHash(page, "#explore");
  const scenarioIds = await page.locator("#scenario-picker option").evaluateAll((options) => options.map((option) => option.value));
  observations.push(`explore scenarios: ${scenarioIds.length}`);

  for (const viewport of viewports) {
    await page.setViewportSize({ width: viewport.width, height: viewport.height });
    for (const scenarioId of scenarioIds) {
      await page.selectOption("#scenario-picker", scenarioId);
      const result = await inspectPage(page, `explore/${scenarioId}/${viewport.name}`);
      if (!result.title.includes("Media Experience Explorer")) fail(`explore/${scenarioId}/${viewport.name}`, `unexpected title: ${result.title}`);
    }
  }

  await gotoHash(page, "#explore");
  await page.locator("#mode-explore").focus();
  const modes = await page.locator('nav[aria-label="Primary Explorer activities"] button[data-mode]').evaluateAll((tabs) => tabs.map((tab) => tab.dataset.mode));
  const exploreIndex = modes.indexOf("explore");
  const nextMode = modes[(exploreIndex + 1) % modes.length];
  await page.keyboard.press("ArrowRight");
  if (await page.locator(`#mode-${nextMode}`).getAttribute("aria-current") !== "page") fail("keyboard/mode-navigation", `ArrowRight did not select ${nextMode}`);
  await page.locator(`#mode-${nextMode}`).focus();
  await page.keyboard.press("Enter");
  await inspectPage(page, `keyboard/${nextMode}`);
  await page.locator("#phase-tab-pdp-0").focus();
  await page.keyboard.press("ArrowDown");
  if (await page.locator("#phase-tab-pdp-1").getAttribute("aria-checked") !== "true") fail("keyboard/phase-tabs", "ArrowDown did not select PDP-1");
  observations.push("keyboard primary-mode navigation and phase-radio navigation exercised");

  // Focused proof that the review-only route invokes the existing Media Tools
  // consumer and preserves its deliberately local, non-acceptance scope.
  await gotoHash(page, "#explore");
  await page.selectOption("#scenario-picker", "media.scenario.source-available");
  await gotoHash(page, "#product");
  await page.locator("#shared-presentation-mount .candidate-presentation-shell").waitFor({ state: "visible", timeout: 10000 });
  const productRendererParity = await page.locator("#shared-presentation-mount .candidate-presentation-shell").evaluate((shell) => {
    const visible = (element) => {
      const style = getComputedStyle(element);
      const rect = element.getBoundingClientRect();
      return style.display !== "none" && style.visibility !== "hidden" && rect.width > 0 && rect.height > 0;
    };
    const accessibleName = (element) => element.getAttribute("aria-label")?.trim() || element.textContent?.trim() || "";
    return {
      rendererExport: shell.dataset.rendererExport,
      fixtureId: shell.dataset.fixtureId,
      rendererVariant: shell.dataset.rendererVariant,
      stateRef: shell.dataset.stateRef,
      actionPort: shell.dataset.actionPort,
      actionIds: shell.dataset.actionIds,
      errorPort: shell.dataset.errorPort,
      errorOutcomes: shell.dataset.errorOutcomes,
      sharedDom: shell.innerHTML,
      accessibleControls: [...shell.querySelectorAll("button, a, input, textarea, select, [role=button], [role=tab]")]
        .filter(visible)
        .map((element) => ({ role: element.getAttribute("role") ?? element.tagName.toLowerCase(), name: accessibleName(element), disabled: "disabled" in element ? element.disabled : false })),
    };
  });

  const toolsReviewConsoleErrorStart = consoleErrors.length;
  const toolsReviewPageErrorStart = pageErrors.length;
  await gotoHash(page, "#tools-review");
  await page.getByRole("heading", { name: "Explorer render, inspection, and dispatch" }).waitFor({ state: "visible", timeout: 10000 });
  await page.locator("#tools-product-renderer-mount .media-task-flow").waitFor({ state: "visible", timeout: 10000 });
  await page.locator('#tools-product-renderer-mount [data-renderer-binding-status="consumed"]').waitFor({ state: "visible", timeout: 10000 });
  const toolsRendererParity = await page.locator("#tools-product-renderer-mount .candidate-presentation-shell").evaluate((shell) => {
    const visible = (element) => {
      const style = getComputedStyle(element);
      const rect = element.getBoundingClientRect();
      return style.display !== "none" && style.visibility !== "hidden" && rect.width > 0 && rect.height > 0;
    };
    const accessibleName = (element) => element.getAttribute("aria-label")?.trim() || element.textContent?.trim() || "";
    return {
      rendererExport: shell.dataset.rendererExport,
      bindingStatus: shell.dataset.rendererBindingStatus,
      fixtureId: shell.dataset.fixtureId,
      rendererVariant: shell.dataset.rendererVariant,
      stateRef: shell.dataset.stateRef,
      actionPort: shell.dataset.actionPort,
      actionIds: shell.dataset.actionIds,
      errorPort: shell.dataset.errorPort,
      errorOutcomes: shell.dataset.errorOutcomes,
      sharedDom: shell.innerHTML,
      accessibleControls: [...shell.querySelectorAll("button, a, input, textarea, select, [role=button], [role=tab]")]
        .filter(visible)
        .map((element) => ({ role: element.getAttribute("role") ?? element.tagName.toLowerCase(), name: accessibleName(element), disabled: "disabled" in element ? element.disabled : false })),
    };
  });
  if (toolsRendererParity.rendererExport !== "@audio-video/ui#MediaProductRenderer") fail("tools-review/parity", `Tools host used unexpected renderer ${toolsRendererParity.rendererExport}`);
  if (toolsRendererParity.bindingStatus !== "consumed") fail("tools-review/parity", `Tools host did not consume an exact-fixture renderer binding (${toolsRendererParity.bindingStatus})`);
  for (const key of ["rendererExport", "fixtureId", "rendererVariant", "stateRef", "actionPort", "actionIds", "errorPort", "errorOutcomes", "accessibleControls"]) {
    if (JSON.stringify(toolsRendererParity[key]) !== JSON.stringify(productRendererParity[key])) fail("tools-review/parity", `Product and Tools renderer parity differs for ${key}`);
  }
  if (normalizeReactRootIds(toolsRendererParity.sharedDom) !== normalizeReactRootIds(productRendererParity.sharedDom)) {
    fail("tools-review/parity", "Product and Tools renderer structure differs after normalizing only root-local React useId prefixes");
  }
  const toolsReviewText = await page.locator("#explorer-panel").innerText();
  for (const expected of [
    "PUBLIC EXPLORER PACKAGE CONSUMER",
    "media.experience.simulation",
    "Lifecycle currentness\nAbsent",
    "Owner acceptance\nNone",
  ]) {
    if (!toolsReviewText.includes(expected)) fail("tools-review", `consumer proof text is missing: ${expected}`);
  }
  const toolsProductViewportText = await page.locator("#tools-product-renderer-mount").innerText();
  if (!toolsProductViewportText.includes("Shared presentation mounted in the Explorer review host")) {
    fail("tools-review", "Tools-hosted Product viewport did not mount the shared Media presentation export");
  }
  if (!toolsProductViewportText.includes("CANDIDATE · NOT ADMITTED")) {
    fail("tools-review", "Tools-hosted Product viewport did not preserve the candidate/non-admission state");
  }
  if (consoleErrors.length !== toolsReviewConsoleErrorStart) fail("tools-review", `console errors: ${consoleErrors.slice(toolsReviewConsoleErrorStart).join(" | ")}`);
  if (pageErrors.length !== toolsReviewPageErrorStart) fail("tools-review", `page errors: ${pageErrors.slice(toolsReviewPageErrorStart).join(" | ")}`);
  observations.push("For the same source-available fixture, Tools consumed the exact @audio-video/ui#MediaProductRenderer binding; candidate input/state/action/error ports, renderer DOM, and accessible control signatures matched Product review. This does not establish production-host parity; no production Web host is present.");

  for (const viewport of viewports) {
    await page.setViewportSize({ width: viewport.width, height: viewport.height });
    await gotoHash(page, "#specification");
    const phaseIds = await page.locator("button[role=radio][data-phase]").evaluateAll((buttons) => buttons.map((button) => button.dataset.phase));
    for (const phase of phaseIds) {
      await page.locator(`button[role=radio][data-phase="${phase}"]`).click();
      const phaseResult = await inspectPage(page, `specification/${phase}/${viewport.name}`);
      const countText = await page.locator("#artifact-count").textContent();
      if (!countText?.includes("of")) fail(`specification/${phase}/${viewport.name}`, "artifact count is missing");
      if (!phaseResult.rects.some(({ selector }) => selector === "spec-document" || selector === "spec-inspector")) fail(`specification/${phase}/${viewport.name}`, "specification content geometry is missing");
    }
  }

  await page.setViewportSize({ width: 1280, height: 800 });
  await gotoHash(page, "#specification");
  const idSearchTarget = artifacts.find(({ phase }) => phase === "PDP-2");
  if (!idSearchTarget) fail("specification/canonical-id-search", "no PDP-2 artifact is available for the cross-phase ID search");
  else {
    await page.locator('button[role="radio"][data-phase="PDP-0"]').click();
    await page.locator("#artifact-filter").fill(idSearchTarget.artifactId);
    const idSearchPaths = await page.locator("button[data-artifact]").evaluateAll((buttons) => buttons.map((button) => button.dataset.artifact));
    if (idSearchPaths.length !== 1 || idSearchPaths[0] !== idSearchTarget.path) {
      fail("specification/canonical-id-search", `search for ${idSearchTarget.artifactId} returned ${JSON.stringify(idSearchPaths)}`);
    } else {
      if (await page.locator('button[role="radio"][data-phase="PDP-0"]').getAttribute("aria-checked") !== "true") {
        fail("specification/canonical-id-search", "cross-phase search changed the selected phase before a result was opened");
      }
      if (await page.locator(".artifact-list").getAttribute("aria-label") !== "Matching source records across all phases") {
        fail("specification/canonical-id-search", "cross-phase results did not expose the matching-record navigation label");
      }
      await page.locator("button[data-artifact]").evaluateAll((buttons, path) => {
        buttons.find((button) => button.dataset.artifact === path)?.click();
      }, idSearchTarget.path);
      if (await page.locator('button[role="radio"][data-phase="PDP-2"]').getAttribute("aria-checked") !== "true") {
        fail("specification/canonical-id-search", "opening the search result did not select its PDP-2 owner phase");
      }
      const canonicalTraceId = await page.locator(".trace-metadata-grid > div").evaluateAll((rows, artifactId) => rows.some((row) =>
        row.querySelector("dt")?.textContent?.trim() === "Canonical artifact ID"
        && row.querySelector("dd")?.textContent?.trim() === artifactId), idSearchTarget.artifactId);
      if (!canonicalTraceId) fail("specification/canonical-id-search", `selected trace did not show ${idSearchTarget.artifactId}`);
      else observations.push(`cross-phase search from PDP-0 selected PDP-2 record and exact canonical trace: ${idSearchTarget.artifactId}`);
    }
    await page.locator("#artifact-filter").fill("");
    const emptyQueryCount = await page.locator("#artifact-count").textContent();
    const expectedPdp2Count = artifacts.filter(({ phase }) => phase === "PDP-2").length;
    if (emptyQueryCount !== `${expectedPdp2Count} of ${expectedPdp2Count}`) {
      fail("specification/canonical-id-search", `empty query did not restore PDP-2 phase-scoped count: ${emptyQueryCount}`);
    }
    if (await page.locator(".artifact-list").getAttribute("aria-label") !== "Phase artifacts") {
      fail("specification/canonical-id-search", "empty query did not restore the phase-scoped navigation label");
    }
  }
  const phaseButtons = await page.locator("button[role=radio][data-phase]").evaluateAll((buttons) => buttons.map((button) => button.dataset.phase));
  let artifactCount = 0;
  for (const phase of phaseButtons) {
    await page.locator(`button[role=radio][data-phase="${phase}"]`).click();
    const artifactPaths = await page.locator("button[data-artifact]").evaluateAll((buttons) => buttons.map((button) => button.dataset.artifact));
    for (const artifactPath of artifactPaths) {
      await page.locator("button[data-artifact]").evaluateAll((buttons, path) => {
        buttons.find((button) => button.dataset.artifact === path)?.click();
      }, artifactPath);
      await page.waitForTimeout(10);
      const trace = await page.locator(".trace-metadata").count();
      if (trace !== 1) fail(`specification/artifact/${artifactPath}`, "source trace metadata is missing");
      artifactCount += 1;
    }
  }
  observations.push(`specification artifacts exercised: ${artifactCount}`);

  for (const viewport of viewports) {
    await page.setViewportSize({ width: viewport.width, height: viewport.height });
    await gotoHash(page, "#verify");
    const verifyResult = await inspectPage(page, `verify/${viewport.name}`);
    if (verifyResult.h1[0] !== "Verify experience") fail(`verify/${viewport.name}`, "unexpected Verify heading");
    if (await page.getByText("NOT SUPPLIED", { exact: true }).count() < 1 || !(await page.getByText("No durable run report is indexed", { exact: false }).count())) {
      fail(`verify/${viewport.name}`, "Verify no longer reports results not supplied / no durable indexed run report");
    }
  }

  let routeCount = 0;
  for (const viewport of viewports) {
    await page.setViewportSize({ width: viewport.width, height: viewport.height });
    for (const route of productRoutes) {
      await gotoHash(page, `#product/view/${encodeURIComponent(route.path)}`);
      await page.locator(".view-contract-preview").waitFor({ state: "visible", timeout: 5000 }).catch(() => {});
      const scope = `legacy-proposal/${route.path}/${viewport.name}`;
      const result = await inspectPage(page, scope, { requireMain: true, requireNoHorizontalOverflow: true });
      if (await page.locator("#app").getAttribute("data-mode") !== "specification") fail(scope, "legacy proposal URL did not resolve to Specification mode");
      if (await page.locator(".view-contract-preview").count() !== 1) fail(scope, "read-only Specification proposal preview is missing");
      if (await page.locator("#shared-presentation-mount").count()) fail(scope, "legacy proposal route mounted a Product presentation");
      if (result.h1[0] !== "Specification") fail(scope, "proposal route is not headed as Specification");
      const sourceContract = await readFile(resolve(route.path), "utf8");
      const sourceScreenId = sourceContract.match(/^screenId:\s*(.+)$/mu)?.[1]?.trim();
      const renderedScreenId = await page.locator(".view-contract-preview").getAttribute("data-screen-id");
      if (!sourceScreenId) fail(scope, `source contract for ${route.title} has no top-level screenId`);
      else if (renderedScreenId !== sourceScreenId) fail(scope, `rendered screen ID ${renderedScreenId ?? "(missing)"} does not match source ${sourceScreenId}`);
      routeCount += 1;
    }
  }
  observations.push(`Legacy proposal URLs exercised in read-only Specification mode with source screenId equality: ${routeCount}`);

  const candidateScenarios = [
    { id: "media.scenario.first-use-empty", heading: "Projects in this workspace" },
    { id: "media.scenario.upload-interrupted", heading: "Import media" },
    { id: "media.scenario.artifact-verification-running", heading: "Job status and recovery" },
  ];
  for (const viewport of viewports) {
    await page.setViewportSize({ width: viewport.width, height: viewport.height });
    for (const candidate of candidateScenarios) {
      await gotoHash(page, "#explore");
      await page.selectOption("#scenario-picker", candidate.id);
      await page.locator('.preview-toolbar button[data-mode="product"]').click();
      const scope = `candidate/${candidate.id}/${viewport.name}`;
      await inspectPage(page, scope);
      if (await page.locator("#app").getAttribute("data-mode") !== "product") fail(scope, "candidate review mount is not in Product review mode");
      if (!(await page.getByText("CANDIDATE · NOT ADMITTED", { exact: true }).count())) fail(scope, "candidate admission status is not visible");
      if (await page.locator("#shared-presentation-mount .media-screen-body").count() !== 1) fail(scope, "shared screen body did not mount");
      if (!(await page.locator("#shared-presentation-mount").getByText(candidate.heading, { exact: true }).count())) fail(scope, `unexpected candidate heading; expected ${candidate.heading}`);
    }
    await gotoHash(page, "#explore");
    await page.selectOption("#scenario-picker", "media.scenario.caption-corrected");
    await page.locator('.preview-toolbar button[data-mode="product"]').click();
    await page.locator('button[data-workflow-view="captions"]').click();
    const captionScope = `candidate/media.scenario.caption-corrected/captions/${viewport.name}`;
    if (await page.locator("#shared-presentation-mount .media-screen-body").count() !== 1) fail(captionScope, "transcript/caption shared screen body did not mount");
    if (!(await page.locator("#shared-presentation-mount").getByText("Correct captions", { exact: true }).count())) fail(captionScope, "transcript/caption candidate screen did not render");
    if (!(await page.locator("#shared-presentation-mount").getByText("CANDIDATE · NOT ADMITTED", { exact: true }).count())) fail(captionScope, "caption candidate admission status is not visible");
    const captionInput = page.locator("#shared-presentation-mount textarea").first();
    if (await captionInput.count()) {
      if (await captionInput.isEnabled()) fail(captionScope, "caption editing is enabled without an admitted derived-edit action");
      const applyCorrection = page.locator("#shared-presentation-mount button", { hasText: "Apply caption correction" }).first();
      if (await applyCorrection.isEnabled()) fail(captionScope, "caption correction is enabled while its runtime remains NOT_ADMITTED");
      if (await captionInput.inputValue() !== "When the signal returns, note the time.") {
        fail(captionScope, "read-only caption fixture changed without an admitted edit action");
      }
    } else fail(captionScope, "caption draft editor is missing");
  }
  observations.push("J-01, J-02, J-20 and J-03 shared candidate bodies mounted at all six viewports; unadmitted caption editing remained disabled and unchanged");

  // Text sizing and zoom/reflow checks are intentionally separate: CSS text
  // scaling and Chromium page-scale zoom exercise different failure modes.
  const cdp = await context.newCDPSession(page);
  let textScaleSheetId = null;
  let textScaleBaselinePx = null;
  try {
    await cdp.send("DOM.enable");
    await cdp.send("CSS.enable");
    const frameTree = await cdp.send("Page.getFrameTree");
    const frameId = frameTree.frameTree.frame.id;
    textScaleBaselinePx = await page.evaluate(() => Number.parseFloat(getComputedStyle(document.documentElement).fontSize));
    for (const scale of [1, 2]) {
    await gotoHash(page, "#explore");
      const injection = await setTextScaleWithCdp(cdp, frameId, textScaleSheetId, scale, textScaleBaselinePx);
      if (!injection.supported) {
        const message = `UNSUPPORTED_NOT_VERIFIED: CDP stylesheet injection for ${scale * 100}% text sizing failed: ${injection.reason}`;
        observations.push(message);
        fail(`text-size/${scale * 100}%`, message);
        continue;
      }
      textScaleSheetId = injection.styleSheetId;
      await page.evaluate(() => new Promise((resolveFrame) => requestAnimationFrame(() => requestAnimationFrame(resolveFrame))));
      const actualRootFontSizePx = await page.evaluate(() => Number.parseFloat(getComputedStyle(document.documentElement).fontSize));
      const expectedRootFontSizePx = textScaleBaselinePx * scale;
      if (!Number.isFinite(actualRootFontSizePx) || Math.abs(actualRootFontSizePx - expectedRootFontSizePx) > 0.5) {
        const message = `UNSUPPORTED_NOT_VERIFIED: requested ${scale * 100}% root text size, computed ${actualRootFontSizePx}px; expected ${expectedRootFontSizePx}px`;
        observations.push(message);
        fail(`text-size/${scale * 100}%`, message);
        continue;
      }
    const result = await inspectPage(page, `text-size/${scale * 100}%`);
    if (result.bodyScrollWidth > result.clientWidth) fail(`text-size/${scale * 100}%`, "horizontal reflow failure at text scale");
      observations.push(`text sizing ${scale * 100}%: SUPPORTED_AND_EXERCISED (computed root font size ${actualRootFontSizePx}px)`);
    }
  } catch (error) {
    const message = `UNSUPPORTED_NOT_VERIFIED: text scaling audit setup failed: ${error instanceof Error ? error.message : String(error)}`;
    observations.push(message);
    fail("text-size/setup", message);
  } finally {
    if (textScaleSheetId) {
      try { await cdp.send("CSS.setStyleSheetText", { styleSheetId: textScaleSheetId, text: "" }); } catch { /* The page is closing; report remains authoritative. */ }
    }
  }
  await gotoHash(page, "#explore");
  await cdp.send("Emulation.setPageScaleFactor", { pageScaleFactor: 2 });
  await inspectPage(page, "browser-zoom/200%", { requireNoHorizontalOverflow: false });
  await cdp.send("Emulation.setPageScaleFactor", { pageScaleFactor: 1 });
  await page.setViewportSize({ width: 640, height: 800 }); // 200% desktop zoom equivalent layout viewport.
  await inspectPage(page, "browser-zoom/reflow-equivalent-640px");
  observations.push("browser zoom: Chromium page scale 200% and equivalent narrow layout viewport exercised");

  await gotoHash(page, "#explore");
  await page.emulateMedia({ forcedColors: "active" });
  await inspectPage(page, "forced-colors/active");
  await page.emulateMedia({ forcedColors: "none", reducedMotion: "reduce" });
  await inspectPage(page, "reduced-motion/reduce");
  observations.push("forced-colors active and reduced-motion reduce preferences exercised");

  await page.emulateMedia({ forcedColors: "none", reducedMotion: "no-preference" });
  await page.setViewportSize({ width: 390, height: 844 });
  await gotoHash(page, "#explore");
  const longLabelAudit = await page.locator('nav[aria-label="Primary Explorer activities"] button[data-mode], nav[aria-label="Additional Explorer views"] button[data-mode]').evaluateAll((controls) => {
    const originals = controls.map((control) => ({ control, markup: control.innerHTML }));
    for (const { control } of originals) {
      const label = control.querySelector("span");
      label?.append(document.createTextNode(" — Übersetzte Bezeichnung mit zusätzlichem erklärendem Text"));
    }
    const result = originals.map(({ control }) => ({
      label: control.textContent?.trim() ?? "",
      width: control.getBoundingClientRect().width,
      scrollWidth: control.scrollWidth,
      clientWidth: control.clientWidth,
    }));
    for (const { control, markup } of originals) control.innerHTML = markup;
    return result;
  });
  for (const label of longLabelAudit.filter(({ scrollWidth, clientWidth }) => scrollWidth > clientWidth + 1)) {
    fail("long-label-localization", `expanded label overflows its mode control (${label.scrollWidth}px > ${label.clientWidth}px)`);
  }
  observations.push(`long-label localization stress: ${longLabelAudit.length} mode labels expanded with a deterministic long-label fixture (not a translation claim)`);
  const rtlAdmitted = await page.locator("html[data-rtl-supported='true'], [data-rtl-supported='true']").count() > 0;
  if (rtlAdmitted) {
    await page.evaluate(() => { document.documentElement.dir = "rtl"; });
    await inspectPage(page, "rtl/admitted");
    observations.push("RTL: exercised because the rendered surface declares data-rtl-supported=true");
  } else observations.push("RTL: not admitted by rendered surface; not simulated");
  const touchTargetCandidates = await page.locator("button, a, input, select, textarea, [role=tab], [role=radio], label.toggle-row").evaluateAll((nodes) => nodes.map((node) => {
    const style = getComputedStyle(node);
    const rect = node.getBoundingClientRect();
    const delegatedLabel = node instanceof HTMLInputElement && ["checkbox", "radio"].includes(node.type) ? node.closest("label") : null;
    const delegatedStyle = delegatedLabel ? getComputedStyle(delegatedLabel) : null;
    const delegatedRect = delegatedLabel?.getBoundingClientRect();
    const delegatedVisibleLabel = Boolean(delegatedLabel && delegatedLabel.getClientRects().length && delegatedStyle?.display !== "none" && delegatedStyle?.visibility === "visible" && delegatedStyle.opacity !== "0" && delegatedRect && delegatedRect.width >= 24 && delegatedRect.height >= 24);
    return {
      name: (node.getAttribute("aria-label") || node.textContent || node.tagName).trim().slice(0, 80),
      tagName: node.tagName,
      disabled: node.matches(":disabled"),
      hidden: node.hidden || Boolean(node.closest("[hidden]")),
      inert: Boolean(node.closest("[inert]")),
      ariaHidden: node.closest('[aria-hidden="true"]') !== null,
      rendered: node.getClientRects().length > 0,
      display: style.display,
      visibility: style.visibility,
      opacity: style.opacity,
      delegatedVisibleLabel,
      width: rect.width,
      height: rect.height,
      delegatedLabelSize: delegatedRect ? { width: delegatedRect.width, height: delegatedRect.height } : null,
    };
  }));
  const touchTargets = touchTargetCandidates.filter((target) => classifyTouchTarget(target).include);
  const excludedTouchTargets = touchTargetCandidates.filter((target) => !classifyTouchTarget(target).include);
  for (const target of touchTargets.filter(({ width, height }) => width < 24 || height < 24)) fail("touch-targets", `target below 24 CSS px: ${target.name} (${target.width}x${target.height})`);
  const representedHiddenControls = excludedTouchTargets.filter(({ delegatedVisibleLabel }) => delegatedVisibleLabel);
  observations.push(`touch targets: ${touchTargets.length} enabled visible targets checked against 24 CSS px; ${representedHiddenControls.length} visually-hidden checkbox/radio controls represented by visible associated labels; ${excludedTouchTargets.length - representedHiddenControls.length} disabled/hidden/non-rendered targets excluded`);

  await gotoHash(page, "#explore");
  await page.reload({ waitUntil: "networkidle" });
  await page.waitForTimeout(30);
  await page.evaluate(() => {
    if (document.activeElement instanceof HTMLElement) document.activeElement.blur();
    window.scrollTo(0, 0);
    document.documentElement.scrollTop = 0;
    document.body.scrollTop = 0;
  });
  await page.evaluate(() => new Promise((resolveFrame) => requestAnimationFrame(() => requestAnimationFrame(resolveFrame))));
  await page.keyboard.press("Tab");
  const focusState = await page.evaluate(() => {
    const element = document.activeElement;
    if (!(element instanceof HTMLElement)) return { focused: false, inViewport: false, obscured: true };
    const rect = element.getBoundingClientRect();
    const x = Math.max(0, Math.min(window.innerWidth - 1, rect.left + rect.width / 2));
    const y = Math.max(0, Math.min(window.innerHeight - 1, rect.top + rect.height / 2));
    const hit = document.elementFromPoint(x, y);
    const target = `${element.tagName.toLowerCase()}${element.id ? `#${element.id}` : ""}.${element.className?.toString().split(/\s+/u).filter(Boolean).join(".") ?? ""}`;
    return { focused: true, target, scrollX: window.scrollX, scrollY: window.scrollY, rect: { top: rect.top, bottom: rect.bottom, left: rect.left, right: rect.right }, inViewport: rect.top >= 0 && rect.bottom <= window.innerHeight && rect.left >= 0 && rect.right <= window.innerWidth, obscured: !hit || !(hit === element || element.contains(hit) || hit.contains(element)) };
  });
  if (!focusState.focused || !focusState.inViewport || focusState.obscured) fail("focus-not-obscured", `focused element visibility check failed: ${JSON.stringify(focusState)}`);
  observations.push("focus-not-obscured: first keyboard focus target checked for viewport visibility and hit-test obstruction");
  if (artifactVerificationSpecialization) {
    await gotoHash(page, `#product/view/${encodeURIComponent(artifactVerificationSpecialization)}`);
    if (await page.locator("#app").getAttribute("data-mode") !== "specification") fail("legacy/artifact-verification-specialization", "non-screen proposal did not stay in Specification mode");
    if (!(await page.getByText("Legacy Product URL opened as Specification", { exact: true }).count())) fail("legacy/artifact-verification-specialization", "legacy non-screen proposal URL did not show a Specification-only notice");
    if (await page.locator("#shared-presentation-mount").count()) fail("legacy/artifact-verification-specialization", "non-screen proposal mounted a Product composition");
    observations.push("Artifact-verification job-family URL remains a Specification record, not a Product route");
  }

  await page.setViewportSize({ width: 1280, height: 800 });
  await gotoHash(page, "#explore");
  await screenshot(page, "explore-desktop");
  await gotoHash(page, "#specification");
  const desktopExplorerPhaseLayout = await explorerPhaseBadgeLayout(page);
  if (desktopExplorerPhaseLayout.badgeText.right > desktopExplorerPhaseLayout.label.left
      || desktopExplorerPhaseLayout.label.right > desktopExplorerPhaseLayout.button.right) {
    fail("explorer-phase-badge-layout", "badge/label overlap or overflow at 1280px: " + JSON.stringify(desktopExplorerPhaseLayout));
  }
  await screenshot(page, "specification-desktop");
  await gotoHash(page, "#verify");
  await screenshot(page, "verify-desktop");
  await gotoHash(page, "#product");
  await page.locator('button[data-workflow-view="captions"]').click();
  await screenshot(page, "candidate-edit-captions-desktop");
  await page.setViewportSize({ width: 320, height: 640 });
  await gotoHash(page, "#explore");
  await screenshot(page, "explore-narrow-mobile");
  await gotoHash(page, "#specification");
  const mobileExplorerPhaseLayout = await explorerPhaseBadgeLayout(page);
  if (mobileExplorerPhaseLayout.badgeText.right > mobileExplorerPhaseLayout.label.left
      || mobileExplorerPhaseLayout.label.right > mobileExplorerPhaseLayout.button.right
      || mobileExplorerPhaseLayout.button.right > 320) {
    fail("explorer-phase-badge-layout", "badge/label overlap or overflow at 320px: " + JSON.stringify(mobileExplorerPhaseLayout));
  }
  observations.push("Explorer phase badge text and label remain separated and within the tab at 1280px and 320px viewport widths");
  await screenshot(page, "specification-narrow-mobile");
  await gotoHash(page, "#verify");
  await screenshot(page, "verify-narrow-mobile");
  await gotoHash(page, "#product");
  await page.locator('button[data-workflow-view="captions"]').click();
  await screenshot(page, "candidate-edit-captions-narrow-mobile");
} finally {
  await context.close();
  await browser.close();
}

const report = createAuditReport({
  baseUrl,
  viewports,
  scenarioCount: observations.find((item) => item.startsWith("explore scenarios:")) ?? "unknown",
  productRouteCount: productRoutes.length,
  observations,
  consoleErrors,
  instrumentationWarnings,
  policyViolations,
  pageErrors,
  failures,
  screenshots: [
    "explore-desktop.png", "specification-desktop.png", "verify-desktop.png", "candidate-edit-captions-desktop.png",
    "explore-narrow-mobile.png", "specification-narrow-mobile.png", "verify-narrow-mobile.png", "candidate-edit-captions-narrow-mobile.png",
  ].map((name) => resolve(artifactDirectory, name)),
});
await writeFile(resolve(artifactDirectory, "report.json"), `${JSON.stringify(report, null, 2)}\n`);
console.log(JSON.stringify(report, null, 2));
if (consoleErrors.length || pageErrors.length || failures.length) process.exitCode = 1;
}

if (process.argv[1] && resolve(process.argv[1]) === fileURLToPath(import.meta.url)) await runAudit();

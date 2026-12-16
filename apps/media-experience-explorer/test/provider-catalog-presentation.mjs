import assert from "node:assert/strict";

// Compare the rendered panel with the response that caused a manual refresh.
export async function assertProviderCatalogPresentation(page) {
  const responsePromise = page.waitForResponse((response) =>
    response.ok() && new URL(response.url()).pathname === "/dev/v1/providers/catalog");
  await page.getByRole("button", { name: "Refresh now" }).click();
  const catalog = await (await responsePromise).json();
  assert.equal(catalog.scope, "DEV_ONLY");
  assert.ok(Number.isFinite(Date.parse(catalog.checkedAt)));
  assert.ok(catalog.providers.length > 0);

  for (const provider of catalog.providers) {
    assert.match(provider.providerId, /^[a-z0-9-]+$/u);
    assert.equal(provider.lastCheckedAt, catalog.checkedAt, "all rows belong to this snapshot");
    const row = page.locator(`#provider-table tr[data-provider-id="${provider.providerId}"]`);
    const time = row.locator("time");
    await time.waitFor({ state: "visible" });
    await page.waitForFunction(({ id, checkedAt }) =>
      document.querySelector(`#provider-table tr[data-provider-id="${id}"] time`)?.getAttribute("datetime") === checkedAt,
    { id: provider.providerId, checkedAt: catalog.checkedAt });
    assert.equal(await time.textContent(), provider.lastCheckedAt);
    assert.equal(await row.getAttribute("data-state"), provider.state);

    const details = page.locator(`details[data-provider-id="${provider.providerId}"]`);
    const fields = await details.evaluate((element) => Object.fromEntries(
      [...element.querySelectorAll("dt")].map((term) => [term.textContent, term.nextElementSibling?.textContent])));
    assert.equal(fields["Artifact admission"], provider.runtime?.artifactAdmission ?? "not reported");
    assert.equal(fields["Quality qualification"], provider.runtime?.qualityQualification ?? "not reported");
    assert.equal(fields["Model load state"], typeof provider.runtime?.modelLoaded === "boolean"
      ? (provider.runtime.modelLoaded ? "Loaded" : "Not loaded") : undefined);
    assert.equal(fields["Production eligible"], "No", "DEV status never grants production eligibility");
  }
  return catalog;
}

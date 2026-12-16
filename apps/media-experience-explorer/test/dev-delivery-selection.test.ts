import { describe, expect, it } from "vitest";
import { deliverySelectionFragment, parseDeliverySelection } from "../src/dev-delivery-selection";

describe("exact delivery selection", () => {
  it("round-trips the immutable rendered artifact without dispatching a delivery", () => {
    const selected = { artifactId: "render-1", artifactVersionId: "av1:render-1" };
    const fragment = deliverySelectionFragment(selected);
    expect(fragment).toBe("#artifactId=render-1&artifactVersionId=av1%3Arender-1");
    expect(parseDeliverySelection(fragment!)).toEqual(selected);
  });

  it.each([
    "#artifactId=render-1",
    "#artifactId=render-1&artifactVersionId=av1&artifactVersionId=av2",
    "#artifactId=render-1&artifactVersionId=" + "a".repeat(64),
    "#artifactId=..%2Fsecret&artifactVersionId=av1",
    "#artifactId=render-1&artifactVersionId=av1&destinationId=other",
  ])("rejects ambiguous or non-versioned input %s", (fragment) => {
    expect(parseDeliverySelection(fragment)).toBeNull();
  });
});

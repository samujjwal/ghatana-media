// @vitest-environment jsdom
import { describe, expect, it, vi } from "vitest";
import {
  prepareRecentJobsTimestampMask,
  RECENT_JOBS_TIMESTAMP_CAPTURE_MASK_SELECTOR,
  restoreRecentJobsTimestampMask,
} from "./media-studio-visual-mask.mjs";

describe("recent-jobs visual timestamp mask", () => {
  it("keeps the timestamp mask fixed and the trailing period at a stable position", () => {
    const status = document.createElement("p");
    status.style.lineHeight = "24px";
    status.innerHTML = 'Caller-scoped job snapshot observed at <time id="observed-at" datetime="2026-12-13T11:10:09.123Z">'
      + "2026-12-13T11:10:09.123Z</time>.";
    const style = document.createElement("style");
    style.textContent = "#observed-at { line-height: 24px; }";
    document.head.append(style);
    const timestamp = status.querySelector<HTMLTimeElement>("time")!;
    vi.spyOn(timestamp, "getBoundingClientRect").mockReturnValue({
      x: 0, y: 0, width: 221.515625, height: 17, top: 0, right: 221.515625, bottom: 17, left: 0,
      toJSON: () => ({}),
    });

    const originalText = status.textContent;
    const originalAttributes = prepareRecentJobsTimestampMask(status);

    const mask = status.querySelector<HTMLTimeElement>(RECENT_JOBS_TIMESTAMP_CAPTURE_MASK_SELECTOR);
    expect(mask).not.toBeNull();
    expect(mask?.textContent).toBe("2026-12-13T11:10:09.123Z");
    expect(mask?.style.display).toBe("inline-block");
    expect(mask?.style.width).toBe("221.515625px");
    expect(mask?.style.height).toBe("17px");
    expect(mask?.style.lineHeight).toBe("17px");
    expect(mask?.style.verticalAlign).toBe("-3px");
    expect(mask?.style.overflow).toBe("hidden");
    expect(mask?.style.whiteSpace).toBe("nowrap");
    expect(Number.parseFloat(mask?.style.height ?? "0"))
      .toBeLessThan(Number.parseFloat(getComputedStyle(status).lineHeight));
    expect(Number.parseFloat(mask?.style.lineHeight ?? "0"))
      .toBeLessThan(Number.parseFloat(getComputedStyle(status).lineHeight));
    expect(status.textContent).toBe(originalText);
    expect(status.querySelectorAll("time")).toHaveLength(1);
    expect(status.querySelector("time")?.getAttribute("datetime")).toBe("2026-12-13T11:10:09.123Z");
    expect(mask?.nextSibling?.textContent).toBe(".");

    restoreRecentJobsTimestampMask(mask!, originalAttributes);
    expect(mask?.hasAttribute("data-media-studio-visual-mask")).toBe(false);
    expect(mask?.hasAttribute("style")).toBe(false);
    vi.restoreAllMocks();
    style.remove();
  });

  it("rejects a timestamp whose trailing punctuation is not capturable", () => {
    const status = document.createElement("p");
    status.innerHTML = '<time datetime="2026-12-13T11:10:09.123Z">2026-12-13T11:10:09.123Z</time> updated';
    expect(() => prepareRecentJobsTimestampMask(status)).toThrow(/trailing period/u);
  });
});

// @vitest-environment jsdom
import { describe, expect, it, vi } from "vitest";
import {
  prepareRecentJobsTimestampMask,
  RECENT_JOBS_TIMESTAMP_CAPTURE_MASK_SELECTOR,
  restoreRecentJobsTimestampMask,
} from "./media-studio-visual-mask.mjs";

describe("recent-jobs visual timestamp mask", () => {
  it("masks the fixed fractional timestamp box and trailing period without changing layout", () => {
    const status = document.createElement("p");
    status.innerHTML = 'Caller-scoped job snapshot observed at <time datetime="2026-12-13T11:10:09.123Z">'
      + "2026-12-13T11:10:09.123Z</time>.";
    const originalText = status.textContent;
    const timestamp = status.querySelector("time")!;
    vi.spyOn(timestamp, "getBoundingClientRect").mockReturnValue({
      x: 0.125, y: 219, width: 221.515625, height: 17,
      top: 219, right: 221.640625, bottom: 236, left: 0.125,
      toJSON: () => ({}),
    });
    const punctuationRange = {
      selectNode: vi.fn(),
      getBoundingClientRect: vi.fn(() => ({
        x: 221.640625, y: 219, width: 4.1, height: 17,
        top: 219, right: 225.740625, bottom: 236, left: 221.640625,
        toJSON: () => ({}),
      })),
    } as unknown as Range;
    vi.spyOn(document, "createRange").mockReturnValue(punctuationRange);
    vi.spyOn(status, "getBoundingClientRect").mockReturnValue({
      x: 0, y: 196, width: 343, height: 192, top: 196, right: 343, bottom: 388, left: 0,
      toJSON: () => ({}),
    });

    expect(prepareRecentJobsTimestampMask(status)).toBe(1);
    const mask = document.querySelector<HTMLElement>(RECENT_JOBS_TIMESTAMP_CAPTURE_MASK_SELECTOR);
    expect(mask).not.toBeNull();
    expect([mask?.style.position, mask?.style.left, mask?.style.top, mask?.style.width, mask?.style.height])
      .toEqual(["fixed", "0px", "219px", "226px", "17px"]);
    expect(punctuationRange.selectNode).toHaveBeenCalledWith(timestamp.nextSibling);
    expect(timestamp.nextSibling?.textContent).toBe(".");
    expect(Number.parseFloat(mask?.style.left ?? "0") + Number.parseFloat(mask?.style.width ?? "0"))
      .toBeGreaterThanOrEqual(punctuationRange.getBoundingClientRect().right);
    expect(status.textContent).toBe(originalText);
    expect(timestamp.getAttribute("datetime")).toBe("2026-12-13T11:10:09.123Z");
    expect(status.getBoundingClientRect().height).toBe(192);

    restoreRecentJobsTimestampMask(status);
    expect(document.querySelectorAll(RECENT_JOBS_TIMESTAMP_CAPTURE_MASK_SELECTOR)).toHaveLength(0);
    expect(status.textContent).toBe(originalText);
    vi.restoreAllMocks();
  });

  it("rejects a timestamp whose trailing punctuation is not capturable", () => {
    const status = document.createElement("p");
    status.innerHTML = '<time datetime="2026-12-13T11:10:09.123Z">2026-12-13T11:10:09.123Z</time> updated';
    expect(() => prepareRecentJobsTimestampMask(status)).toThrow(/trailing period/u);
    expect(document.querySelectorAll(RECENT_JOBS_TIMESTAMP_CAPTURE_MASK_SELECTOR)).toHaveLength(0);
  });

  it("masks the timestamp box and a wrapped period when they extend past the status box", () => {
    const status = document.createElement("p");
    status.innerHTML = '<time datetime="2026-12-13T11:10:09.123Z">2026-12-13T11:10:09.123Z</time>.';
    vi.spyOn(status, "getBoundingClientRect").mockReturnValue({
      x: 0, y: 8, width: 40, height: 12, top: 8, right: 40, bottom: 20, left: 0,
      toJSON: () => ({}),
    });
    vi.spyOn(status.querySelector("time")!, "getBoundingClientRect").mockReturnValue({
      x: 10.25, y: 8.25, width: 31.95, height: 11.5,
      top: 8.25, right: 42.2, bottom: 19.75, left: 10.25,
      toJSON: () => ({}),
    });
    const punctuationRange = {
      selectNode: vi.fn(),
      getBoundingClientRect: vi.fn(() => ({
        x: 10.25, y: 20.25, width: 4, height: 11.5,
        top: 20.25, right: 14.25, bottom: 31.75, left: 10.25,
        toJSON: () => ({}),
      })),
    } as unknown as Range;
    vi.spyOn(document, "createRange").mockReturnValue(punctuationRange);

    expect(prepareRecentJobsTimestampMask(status)).toBe(1);
    const mask = document.querySelector<HTMLElement>(RECENT_JOBS_TIMESTAMP_CAPTURE_MASK_SELECTOR);
    expect(mask).not.toBeNull();
    expect(mask?.style.left).toBe("10px");
    expect(mask?.style.width).toBe("33px");
    expect(mask?.style.height).toBe("24px");
    expect(Number.parseFloat(mask?.style.left ?? "0") + Number.parseFloat(mask?.style.width ?? "0"))
      .toBeGreaterThan(40);
    expect(punctuationRange.selectNode).toHaveBeenCalledWith(status.querySelector("time")?.nextSibling);
    expect(status.querySelector("time")?.nextSibling?.textContent).toBe(".");

    restoreRecentJobsTimestampMask(status);
    vi.restoreAllMocks();
  });
});

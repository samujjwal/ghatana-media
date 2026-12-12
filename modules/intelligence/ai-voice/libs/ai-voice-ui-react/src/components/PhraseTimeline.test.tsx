// @vitest-environment jsdom
import React from "react";
import { cleanup, fireEvent, render } from "@testing-library/react";
import { renderToStaticMarkup } from "react-dom/server";
import { afterEach, describe, expect, it, vi } from "vitest";
import { PhraseTimeline } from "./PhraseTimeline";

afterEach(() => cleanup());

vi.mock("./useSemanticColors", () => ({
  useSemanticColors: () => ({
    content: "#111111",
    contentSecondary: "#333333",
    border: "#555555",
    focus: "#005fcc",
    surface: "#ffffff",
    surfaceElevated: "#f5f5f5",
  }),
}));

describe("PhraseTimeline", () => {
  it.each([
    ["NaN", Number.NaN],
    ["positive infinity", Number.POSITIVE_INFINITY],
  ] as const)("disables seeking for a %s duration", (_label, duration) => {
    const onSeek = vi.fn();
    const { container } = render(
      <PhraseTimeline
        duration={duration}
        phrases={[{ id: "phrase-a", startTime: 0, endTime: 5, text: "First" }]}
        onSeek={onSeek}
      />,
    );
    const timeline = container.querySelector('[role="group"]') as HTMLDivElement;
    timeline.getBoundingClientRect = () => ({ left: 0, width: 100 } as DOMRect);

    expect(container.querySelector('[type="range"]')).toBeNull();
    fireEvent.click(timeline, { clientX: 50 });

    expect(onSeek).not.toHaveBeenCalled();
    expect(container.innerHTML).not.toMatch(/(?:NaN|Infinity)/);
  });

  it("seeks to the clicked timeline position for a finite duration", () => {
    const onSeek = vi.fn();
    const { container } = render(
      <PhraseTimeline
        duration={20}
        phrases={[{ id: "phrase-a", startTime: 0, endTime: 5, text: "First" }]}
        onSeek={onSeek}
      />,
    );
    const timeline = container.querySelector('[role="group"]') as HTMLDivElement;
    timeline.getBoundingClientRect = () => ({ left: 0, width: 100 } as DOMRect);

    fireEvent.click(timeline, { clientX: 50 });

    expect(onSeek).toHaveBeenCalledWith(10);
  });

  it("keeps phrase geometry finite when a phrase start or end is NaN", () => {
    const html = renderToStaticMarkup(
      <PhraseTimeline
        duration={20}
        phrases={[
          { id: "nan-start", startTime: Number.NaN, endTime: 5, text: "First" },
          { id: "nan-end", startTime: 5, endTime: Number.NaN, text: "Second" },
        ]}
      />,
    );
    const geometries = [...html.matchAll(/<li\b[^>]*style="([^"]*)"/gu)]
      .map((match) => match[1]);

    expect(geometries).toEqual(["left:0%;width:25%", "left:25%;width:0.5%"]);
    expect(html).not.toMatch(/(?:NaN|Infinity)/u);
  });

  it("keeps unselected phrase buttons visibly focusable for keyboard users", () => {
    const html = renderToStaticMarkup(
      <PhraseTimeline
        duration={20}
        phrases={[
          { id: "phrase-a", startTime: 0, endTime: 5, text: "First" },
          { id: "phrase-b", startTime: 5, endTime: 10, text: "Second" },
        ]}
        onPhraseClick={() => undefined}
      />,
    );
    const buttons = [...html.matchAll(/<button\b([^>]*)>/g)].map((match) => match[1]);

    expect(buttons).toHaveLength(2);
    for (const attributes of buttons) {
      expect(attributes).toContain("focus-visible:ring-2");
      expect(attributes).toContain("focus-visible:ring-offset-2");
      expect(attributes).toContain("--tw-ring-color:");
    }
  });
});

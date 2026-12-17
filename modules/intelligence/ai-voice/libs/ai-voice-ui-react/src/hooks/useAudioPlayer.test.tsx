// @vitest-environment jsdom
import { act, fireEvent, renderHook } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";
import { useAudioPlayer } from "./useAudioPlayer";

afterEach(() => vi.restoreAllMocks());

describe("mounted audio player", () => {
  it("controls the host element, follows native seeking, and releases it on replacement", async () => {
    const load = vi.spyOn(HTMLMediaElement.prototype, "load").mockImplementation(() => undefined);
    const pause = vi.spyOn(HTMLMediaElement.prototype, "pause").mockImplementation(() => undefined);
    const play = vi.spyOn(HTMLMediaElement.prototype, "play").mockResolvedValue(undefined);
    const audio = document.createElement("audio");
    Object.defineProperty(audio, "duration", { configurable: true, value: 4 });
    const { result, rerender, unmount } = renderHook(
      ({ element, path }: { element: HTMLAudioElement | null; path: string }) =>
        useAudioPlayer({ audioElement: element, audioPath: path }),
      { initialProps: { element: null as HTMLAudioElement | null, path: "blob:first" } },
    );
    expect(load).not.toHaveBeenCalled();
    rerender({ element: audio, path: "blob:first" });
    fireEvent.loadedMetadata(audio);
    expect(result.current.isReady).toBe(true);
    expect(result.current.state.duration).toBe(4);
    await act(async () => { await result.current.play(); });
    expect(play.mock.instances[0]).toBe(audio);
    fireEvent.playing(audio);
    expect(result.current.state.isPlaying).toBe(true);
    audio.currentTime = 2;
    fireEvent.timeUpdate(audio);
    expect(result.current.state.currentTime).toBe(2);
    act(() => result.current.seek(9));
    expect(audio.currentTime).toBe(4);
    const next = document.createElement("audio");
    rerender({ element: next, path: "blob:second" });
    expect(pause.mock.instances[0]).toBe(audio);
    expect(audio.getAttribute("src")).toBeNull();
    expect(next.getAttribute("src")).toBe("blob:second");
    unmount();
    expect(next.getAttribute("src")).toBeNull();
  });

  it("reports playback rejection from the mounted element", async () => {
    vi.spyOn(HTMLMediaElement.prototype, "load").mockImplementation(() => undefined);
    vi.spyOn(HTMLMediaElement.prototype, "pause").mockImplementation(() => undefined);
    vi.spyOn(HTMLMediaElement.prototype, "play").mockRejectedValue(new Error("blocked"));
    const audio = document.createElement("audio");
    const { result, unmount } = renderHook(() => useAudioPlayer({ audioElement: audio, audioPath: "blob:verified" }));
    await act(async () => { await result.current.play(); });
    expect(result.current.status).toBe("failed");
    expect(result.current.error?.message).toMatch(/could not start/u);
    unmount();
  });
});

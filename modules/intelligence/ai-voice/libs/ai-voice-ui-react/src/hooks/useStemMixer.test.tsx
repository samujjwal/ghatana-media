// @vitest-environment jsdom
import { act, renderHook } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";
import { useStemMixer } from "./useStemMixer";

class TestNode {
  readonly context = { currentTime: 0 };
  readonly gain = { value: 1, setTargetAtTime: vi.fn() };
  readonly pan = { value: 0, setTargetAtTime: vi.fn() };
  readonly connect = vi.fn();
  readonly disconnect = vi.fn();
}

class TestAudioContext {
  static instances: TestAudioContext[] = [];
  readonly currentTime = 0;
  readonly state = "running";
  readonly destination = new TestNode();
  readonly gains: TestNode[] = [];
  readonly sources: TestNode[] = [];
  readonly panners: TestNode[] = [];
  readonly close = vi.fn().mockResolvedValue(undefined);
  constructor() { TestAudioContext.instances.push(this); }
  createGain(): TestNode { const node = new TestNode(); this.gains.push(node); return node; }
  createMediaElementSource(): TestNode { const node = new TestNode(); this.sources.push(node); return node; }
  createStereoPanner(): TestNode { const node = new TestNode(); this.panners.push(node); return node; }
}

afterEach(() => { vi.unstubAllGlobals(); TestAudioContext.instances = []; });

describe("registered stem audio graph", () => {
  it("applies initial master level and existing solo before a new stem becomes audible", () => {
    vi.stubGlobal("AudioContext", TestAudioContext);
    const { result, unmount } = renderHook(() => useStemMixer({ masterVolume: 0.5 }));
    act(() => result.current.toggleSolo("vocals"));
    const element = document.createElement("audio");
    let unregister!: () => void;
    act(() => { unregister = result.current.registerStemElement("drums", element); });
    const context = TestAudioContext.instances[0]!;
    expect(result.current.stereoPanAvailable).toBe(true);
    expect(context.gains[0]!.gain.value).toBe(0.5);
    expect(context.gains[1]!.gain.value).toBe(0);
    expect(() => result.current.registerStemElement("drums", document.createElement("audio")))
      .toThrow(/already has a connected/u);
    expect(context.sources).toHaveLength(1);
    act(() => result.current.toggleSolo("vocals"));
    expect(context.gains[1]!.gain.setTargetAtTime).toHaveBeenCalledWith(1, 0, 0.01);
    act(unregister);
    expect(context.sources[0]!.disconnect).toHaveBeenCalledOnce();
    unmount();
    expect(context.close).toHaveBeenCalledOnce();
  });

  it("never reconnects a media element that has already been used by a Web Audio source", () => {
    vi.stubGlobal("AudioContext", TestAudioContext);
    const { result, unmount } = renderHook(() => useStemMixer());
    const element = document.createElement("audio");
    const unregister = result.current.registerStemElement("vocals", element);
    unregister();
    expect(() => result.current.registerStemElement("vocals", element)).toThrow(/already connected/u);
    unmount();
  });
});

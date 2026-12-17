// A lazily loaded model whose only request is cancelled while it loads is still freed after the idle time.

import { describe, expect, spyOn, test } from "bun:test";
import { join } from "node:path";

import { libraryPath } from "../src/audiocpp-ffi";
import { libraryPath as llamaLibraryPath } from "../src/llama-ffi";
import { satLibraryPath } from "../src/sat-ffi";
import { NativeSegmenter } from "../src/segment";
import { NativeSpeech, type SpeechRequest } from "../src/speech";
import { LazyModel } from "../src/worker-rpc";
import { config, tempDir, until } from "./helpers/mock-engine";

/** A worker that records what it is sent and answers when the test says so. */
function fakeWorker() {
  const posted: { req: number; type: string }[] = [];
  const fake = {
    posted,
    onmessage: null as ((e: { data: object }) => void) | null,
    onerror: null,
    postMessage: (m: { req: number; type: string }) => void posted.push(m),
    addEventListener() {},
    terminate() {},
    reply: (req: number, extra: object) => fake.onmessage?.({ data: { req, ...extra } }),
  };
  return fake;
}
const kinds = (w: ReturnType<typeof fakeWorker>) => w.posted.map((m) => m.type);
const quiet = () => spyOn(console, "error").mockImplementation(() => {});

describe("LazyModel", () => {
  test("is freed after the idle time when its only holder released before the load finished", async () => {
    const log = quiet();
    try {
      let finish!: () => void;
      const unloaded: string[] = [];
      const lazy = new LazyModel({
        tag: "test",
        model: "model",
        missing: () => void 0,
        idleUnload: 0.02,
        load: () => new Promise<string>((resolve) => void (finish = () => resolve(""))),
        unload: () => Promise.resolve(void unloaded.push("unload")),
        error: (m) => new Error(m),
      });
      const release = lazy.hold();
      const ready = lazy.ready();
      release();
      finish();
      await ready;
      expect(lazy.loaded).toBe(true);
      await until(() => unloaded.length === 1);
      expect(lazy.state).toBe("stopped");
    } finally {
      log.mockRestore();
    }
  });
});

describe("a request cancelled while its model loads", () => {
  test("speech: the model is unloaded after the idle time", async () => {
    const log = quiet();
    const dir = tempDir("lazy-speech-");
    await Bun.write(libraryPath(dir), "");
    const worker = fakeWorker();
    const speech = new NativeSpeech(
      config({ speech: true, audioDir: dir, speechModelDir: dir, speechIdleUnload: 0.02 }),
      () => worker as unknown as Worker,
    );
    try {
      const gone = new AbortController();
      const request: SpeechRequest = { text: "Hi", lang: "en", voice: "a", speed: 1 };
      const result = speech.synthesize(request, gone.signal, () => {}).catch(() => {});
      await until(() => worker.posted.length >= 1);
      gone.abort();
      await result;
      worker.reply(worker.posted[0]!.req, { type: "ok" });
      await until(() => kinds(worker).at(-1) === "unload");
      expect(kinds(worker)).toStrictEqual(["load", "unload"]);
    } finally {
      log.mockRestore();
    }
  });

  test.each([
    ["sat", "segment"],
    ["labse", "align"],
  ] as const)("segmentation (%s): the model is unloaded after the idle time", async (model, call) => {
    const log = quiet();
    const dir = tempDir("lazy-segment-");
    await Bun.write(satLibraryPath(dir), "");
    await Bun.write(join(dir, "model.onnx"), "");
    await Bun.write(join(dir, "tokenizer.json"), "");
    await Bun.write(join(dir, "model.gguf"), "");
    await Bun.write(join(dir, "vocab.txt"), "");
    await Bun.write(join(dir, "dense.safetensors"), "");
    await Bun.write(llamaLibraryPath(dir), "");
    const worker = fakeWorker();
    const segmenter = new NativeSegmenter(
      config({
        segment: true,
        align: true,
        satDir: dir,
        llamaDir: dir,
        segmentModelDir: dir,
        alignModelDir: dir,
        segmentIdleUnload: 0.02,
      }),
      () => worker as unknown as Worker,
    );
    try {
      const gone = new AbortController();
      const result = (
        call === "segment"
          ? segmenter.segment(["Hi."], gone.signal)
          : segmenter.align("sentences", ["Hi."], ["Hi."], gone.signal)
      ).catch(() => {});
      await until(() => worker.posted.length >= 1);
      gone.abort();
      await result;
      worker.reply(worker.posted[0]!.req, { type: "ok" });
      await until(() => kinds(worker).at(-1) === "unload");
      expect(kinds(worker)).toStrictEqual(["load", "unload"]);
      expect(model === "sat" ? segmenter.state : segmenter.aligner.state).toBe("stopped");
    } finally {
      log.mockRestore();
    }
  });
});

import { expect, test } from "bun:test";

import { RUNTIME_BUN_VERSION, runtimeWarning } from "../src/runtime";

test("the runtime version is the pinned devDependency and the one build_bun.ts builds", async () => {
  const pkg = (await Bun.file("package.json").json()) as { devDependencies: Record<string, string> };
  expect(pkg.devDependencies.bun).toBe(RUNTIME_BUN_VERSION);
  await expect(Bun.file("scripts/build_bun.ts").text()).resolves.toContain(`const VERSION = "${RUNTIME_BUN_VERSION}";`);
});

test("a warning only for another version", () => {
  expect(runtimeWarning(RUNTIME_BUN_VERSION)).toBeUndefined();
  expect(runtimeWarning("1.5.0")).toContain("1.5.0");
});

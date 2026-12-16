// The Bun the server is tested and packaged with. It is the `bun` devDependency in package.json and `VERSION` in
// scripts/build_bun.ts (`test/runtime.test.ts` keeps the three equal); the dev tools may run on a newer one.
export const RUNTIME_BUN_VERSION = "1.4.4";

/** A warning when the server runs on another Bun than the one it is tested with, else undefined. */
export function runtimeWarning(version: string): string | undefined {
  if (version === RUNTIME_BUN_VERSION) {
    return undefined;
  }
  return `running on Bun ${version}, not ${RUNTIME_BUN_VERSION}, the version it is tested with (node_modules/.bin/bun after bun install)`;
}

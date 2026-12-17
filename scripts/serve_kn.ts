// Serves the web app and fronts the Kotlin/Native server (kn/), which has no file serving: this process answers
// the static files itself (src/static.ts, as the Bun server does), starts the compiled kn server on a loopback
// port of its own, and reverse proxies everything under /api/v1 to it (streams included: SSE, request bodies).
// Usage: bun scripts/serve_kn.ts [kn arguments ...]   (arguments are passed on to the kn server, e.g. --gpu-layers 0)
// Settings (environment): HOST (default 127.0.0.1) and PORT (3000) are what this process listens on, PUBLIC_DIR
// (public/), KN_BIN (the executable: kn/server/build/bin/<linuxX64|linuxArm64>/releaseExecutable/index-translator.kexe),
// KN_PORT (default: a free one). Every other setting is the kn server's own (the environment is inherited); its
// HOST and PORT are overridden, and so are `--host` and `--port` in the arguments (refused: they would point the proxy
// at the wrong address). The Host and Origin headers go through unchanged, so ALLOWED_HOSTS and
// ALLOWED_ORIGINS apply as they would to the kn server alone.

import { existsSync } from "node:fs";
import { join, resolve } from "node:path";

import { watchPublic } from "../src/public-watch";
import { createStaticServer } from "../src/static";

const API = "/api/v1";
/** Same ceiling as the Bun server's `MAX_REQUEST_BYTES` order of magnitude: the largest route is a transcription (160 MiB). */
const MAX_BODY_BYTES = 256 * 1024 * 1024;
const START_TIMEOUT_MS = 120_000;

const root = resolve(import.meta.dir, "..");
const host = Bun.env.HOST || "127.0.0.1";
const port = Number(Bun.env.PORT || 3000);
const publicDir = resolve(root, Bun.env.PUBLIC_DIR || "public");
const arch = process.arch === "arm64" ? "linuxArm64" : "linuxX64";
const knBin = resolve(
  root,
  Bun.env.KN_BIN || join("kn/server/build/bin", arch, "releaseExecutable/index-translator.kexe"),
);

if (!existsSync(knBin)) {
  console.error(
    `kn server not found: ${knBin}\nBuild it from kn/: ./gradlew :server:linkReleaseExecutable${arch[0]!.toUpperCase()}${arch.slice(1)}\n(or set KN_BIN)`,
  );
  process.exit(1);
}

/** A port nothing listens on right now (the kn server takes it a moment later). */
function freePort(): number {
  const probe = Bun.serve({ hostname: "127.0.0.1", port: 0, fetch: () => new Response() });
  const found = probe.port!;
  void probe.stop(true);
  return found;
}

const knPort = Bun.env.KN_PORT ? Number(Bun.env.KN_PORT) : freePort();
const knOrigin = `http://127.0.0.1:${knPort}`;

const knArgs = Bun.argv.slice(2);
for (const arg of knArgs) {
  if (/^--(host|port)(=|$)/.test(arg)) {
    console.error(
      `${arg}: this script sets the kn server's host and port; use HOST / PORT for this process, KN_PORT for the other`,
    );
    process.exit(1);
  }
}

const kn = Bun.spawn([knBin, "--host", "127.0.0.1", "--port", String(knPort), ...knArgs], {
  cwd: root,
  stdin: "ignore",
  stdout: "inherit",
  stderr: "inherit",
});

let stopping = false;
const live: { server?: ReturnType<typeof Bun.serve> } = {};
const publicWatcher = watchPublic(publicDir);

function shutdown(code: number): void {
  if (stopping) {
    return;
  }
  stopping = true;
  publicWatcher.close();
  void live.server?.stop(true);
  kn.kill("SIGTERM");
  // The kn server may be loading or generating; do not wait on it for long.
  setTimeout(() => {
    kn.kill("SIGKILL");
    process.exit(code);
  }, 5000).unref();
  void kn.exited.then(() => process.exit(code));
}

void kn.exited.then((code) => {
  if (!stopping) {
    console.error(`kn server exited with code ${code}`);
  }
  shutdown(code || (stopping ? 0 : 1));
});
process.on("SIGINT", () => shutdown(0));
process.on("SIGTERM", () => shutdown(0));

/** Hop-by-hop headers (RFC 9110 §7.6.1) are for one connection, not for the next. */
const HOP_BY_HOP = [
  "connection",
  "keep-alive",
  "proxy-authenticate",
  "proxy-authorization",
  "te",
  "trailer",
  "transfer-encoding",
  "upgrade",
];

function forwardHeaders(headers: Headers): Headers {
  const out = new Headers(headers);
  for (const name of [
    ...HOP_BY_HOP,
    ...(headers
      .get("connection")
      ?.split(",")
      .map((s) => s.trim()) ?? []),
  ]) {
    out.delete(name);
  }
  return out;
}

async function proxy(req: Request, url: URL): Promise<Response> {
  // Streams (SSE, a long generation) outlive Bun's idle timeout; the kn server and the client's own close end them.
  live.server?.timeout(req, 0);
  const hasBody = req.method !== "GET" && req.method !== "HEAD";
  try {
    const upstream = await fetch(knOrigin + url.pathname + url.search, {
      method: req.method,
      headers: forwardHeaders(req.headers),
      body: hasBody ? req.body : undefined,
      redirect: "manual",
      // The client's connection closing cancels the upstream request, which is how the kn server learns the client is gone.
      signal: req.signal,
      decompress: false,
    });
    return new Response(upstream.body, {
      status: upstream.status,
      statusText: upstream.statusText,
      headers: forwardHeaders(upstream.headers),
    });
  } catch (e) {
    if (req.signal.aborted) {
      return new Response(null, { status: 499 });
    }
    console.error(`[proxy] ${req.method} ${url.pathname}:`, e);
    return Response.json({ error: { code: "bad_gateway", message: "the kn server did not answer" } }, { status: 502 });
  }
}

// Wait until the kn server answers (it checks its libraries and models first), or has exited.
const started = Date.now();
for (;;) {
  if (stopping) {
    process.exit(1);
  }
  const answered = await fetch(`${knOrigin}${API}/health`, { signal: AbortSignal.timeout(2000) }).then(
    () => true,
    () => false,
  );
  if (answered) {
    break;
  }
  if (Date.now() - started > START_TIMEOUT_MS) {
    console.error(`kn server did not answer on ${knOrigin} within ${START_TIMEOUT_MS / 1000} s`);
    shutdown(1);
    await Bun.sleep(10_000);
  }
  await Bun.sleep(250);
}

const serveStatic = createStaticServer(publicDir, publicWatcher);

const server = Bun.serve({
  hostname: host,
  port,
  maxRequestBodySize: MAX_BODY_BYTES,
  async fetch(req) {
    const url = new URL(req.url);
    if (url.pathname.startsWith(API + "/")) {
      return proxy(req, url);
    }
    return serveStatic(url.pathname, req);
  },
  error(e) {
    console.error(e);
    return new Response("Internal Server Error", { status: 500 });
  },
});
live.server = server;

console.log(
  `Web app and API on http://${host === "::" || host === "0.0.0.0" ? "localhost" : host}:${server.port} (kn server on ${knOrigin})`,
);

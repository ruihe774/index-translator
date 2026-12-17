# Index Translator: Kotlin/Native server

An alternative implementation of the server's API (`docs/openapi.yaml`, under `/api/v1`) in Kotlin/Native with Ktor
(CIO engine). It runs the same engines as the Bun server (`src/`), called directly through cinterop: libllama
(translation, LaBSE), libsat (sentence segmentation), libaudiocpp (reading aloud, transcription), libopus and libsoxr.
It does not replace the Bun server and serves no files: `bun run kn` (`scripts/serve_kn.ts`) serves `public/`, starts
the executable on a loopback port of its own and reverse proxies `/api/v1` to it.

## Building

The native libraries come from the repository's own builds, into `../vendor` (see the root `CLAUDE.md`):

```sh
bun scripts/fetch_zig.ts
bun scripts/zigbuild_llamacpp.ts      # libllama.so and include/
bun scripts/zigbuild_audiocpp.ts      # libaudiocpp.so and include/
bun scripts/zigbuild_sat_engine.ts    # libsat.so
bun scripts/zigbuild_soxr.ts          # libsoxr.so.0 and include/
bun scripts/zigbuild_libopus.ts       # libopus.so.0 and include/
bun scripts/fetch_models.ts
```

Then, from `kn/` (JDK 17 or later; the first build downloads the Kotlin/Native toolchain into `~/.konan`):

```sh
./gradlew :server:linkReleaseExecutableLinuxX64   # server/build/bin/linuxX64/releaseExecutable/index-translator.kexe
./gradlew linuxX64Test                            # unit tests of every module
```

Every library is linked at build time and found at run time through the executable's RUNPATH, which points at the
vendor directory it was built against (`-PvendorDir=...`, default `../vendor`): a missing library stops the
executable from starting. This is deliberate (cinterop binds against the headers and libraries directly, with no
`dlopen` and symbol lookup by hand), and it gives up some of the Bun server's guarantees:

- All five libraries are mapped at startup, whatever the settings: `SPEECH=0` and `SEGMENT=0` turn the features off
  but do not keep libaudiocpp or libsat out of the process, and libopus is required (the Bun server falls back to WAV).
- A missing or unloadable library is the dynamic loader's error before `main`, not `preflight`'s one-line message.
- The RUNPATH is the absolute path of the vendor directory on the build machine, so the executable cannot be moved
  or packaged as it is; `--allow-shlib-undefined` leaves an unresolved symbol to fail at its first call. `linuxArm64` is declared too; it links against `vendor/<name>-aarch64-linux-gnu` (the
zigbuild scripts' `--target=aarch64-linux-gnu`).

## Running

```sh
server/build/bin/linuxX64/releaseExecutable/index-translator.kexe --help
bun run kn [kn arguments]   # web app + API on PORT (3000), from the repository root; KN_BIN, KN_PORT, PUBLIC_DIR
```

Settings are the Bun server's (`PORT` / `--port`, ...), less those that do not apply here: `LLAMA_DIR`, `AUDIO_DIR`
and `SAT_DIR` (the libraries are linked at build time), `PUBLIC_DIR`, `DEV_RELOAD` and `OPEN_BROWSER` (no web app),
`ALLOWED_WEBPAGE_DOMAINS` and `PUSH_CONTACT` (not implemented). `models/` and `voices/` are looked up in the working
directory, or in its parent when that is the repository (started from `kn/`).

## Not implemented

These answer as the API describes a feature that is off:

- `POST /webpage`: `503 webpage_unavailable`.
- Images in `POST /translate`: `503 image_unavailable`.
- Web Push (`PUT /translations/{id}/push`, `PUT /transcriptions/{id}/push`): `503 push_unavailable`.

## Layout

- `build-logic/`: the convention plugin of every module (targets, serialization, the `vendor` extension for cinterop
  headers and linking).
- `core/`: the API's schemas, errors, configuration, access checks, waiting lines.
- `llama/`: libllama: the translation engine, prompts, multi-token prediction.
- `segment/`: libsat (SaT) and LaBSE on libllama: `/segment` and `/align`.
- `audio/`: libaudiocpp, libopus, libsoxr: speech, voices, transcription, WAV and Ogg Opus.
- `server/`: Ktor: the route table, request bodies, resumable SSE jobs, `/health`, and one feature per group of
  endpoints.

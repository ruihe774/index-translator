# Third-party notices

Index Translator is built on the software and models below. They keep their own licenses; this file
names them and says where the full texts are. The AppImage carries this file in
`usr/share/index-translator/` and prints it with `Index_Translator-x86_64.AppImage notices`.

## Software in the AppImage and in a source build

| Component | Used for | License | Full text |
|---|---|---|---|
| [llama.cpp](https://github.com/ggml-org/llama.cpp) (libllama, libmtmd, the CPU backend and the Vulkan backend, linked with the shim into `libllama.so`, `llama.dll` on Windows), pinned in `scripts/zigbuild_llamacpp.ts` | Running the translation models | MIT, Copyright (c) 2023-2026 The ggml authors | `vendor/llama.cpp/LICENSE` |
| [ggml](https://github.com/ggml-org/ggml), part of llama.cpp | Tensor library under llama.cpp | MIT, Copyright (c) 2023-2026 The ggml authors | `vendor/llama.cpp/LICENSE` |
| libmtmd (in `libllama.so`), part of llama.cpp (`tools/mtmd`) | Image input: the image encoder of Index-Translate-9B | MIT, Copyright (c) 2023-2026 The ggml authors | `vendor/llama.cpp/LICENSE` |
| Wuffs, miniaudio and hash functions (SHA-1, SHA-256, xxHash), in llama.cpp's source tree (`vendor/`) | Compiled into `libllama.so`; Wuffs decodes the image | Each under its own license: MIT or Apache-2.0 at the user's choice (Wuffs, Copyright 2023 The Wuffs Authors), public domain or MIT-0 (miniaudio, David Reid), public domain (SHA-1, SHA-256), BSD 2-Clause (xxHash, Copyright (c) 2012-2021 Yann Collet); the texts are in llama.cpp's repository at the pinned commit | `vendor/wuffs/LICENSE`, `vendor/miniaudio/miniaudio.h`, `vendor/hash/*/` there |
| [Shaderc](https://github.com/google/shaderc), [glslang](https://github.com/KhronosGroup/glslang), [SPIRV-Tools](https://github.com/KhronosGroup/SPIRV-Tools) and [SPIRV-Headers](https://github.com/KhronosGroup/SPIRV-Headers), which llama.cpp's build fetches by checksum (`ggml/src/ggml-vulkan/cmake/shaderc/sources.json`) | Compiled into `libllama.so`; the Vulkan backend compiles its shaders on first use | Apache-2.0 (Shaderc, SPIRV-Tools, Copyright 2015 The Shaderc Authors and others), BSD 3-Clause and others (glslang), MIT (SPIRV-Headers, Copyright 2020 The Khronos Group Inc.); the texts are collected in llama.cpp's repository at the pinned commit | `licenses/LICENSE-shaderc` there |
| [audio.cpp](https://github.com/0xShug0/audio.cpp) (`libaudiocpp.so`, `audiocpp.dll` on Windows), pinned in `scripts/zigbuild_audiocpp.ts` | Reading aloud (IndexTTS-2.5), voice separation (Mel-Band RoFormer) and transcription (MOSS-Transcribe-Diarize, Silero VAD) | Apache-2.0, Copyright 2026 ShugoAI LLC | `vendor/audio.cpp/LICENSE` |
| ggml, audio.cpp's fork, linked statically into `libaudiocpp.so` | Tensor library under audio.cpp | MIT, Copyright (c) 2023-2026 The ggml authors | `vendor/audio.cpp/LICENSE.ggml` |
| cJSON, SentencePiece and the Abseil subset that comes with SentencePiece, in audio.cpp's source tree (`external/`) | Compiled into `libaudiocpp.so` | Each under its own license (MIT, Apache-2.0, Apache-2.0); the files are in audio.cpp's repository at the pinned commit | `external/*/LICENSE` there |
| [libyaml](https://github.com/yaml/libyaml), in audio.cpp's source tree (`external/libyaml`) | Compiled into `libaudiocpp.so` | MIT, Copyright (c) 2017-2020 Ingy döt Net, Copyright (c) 2006-2016 Kirill Simonov | `vendor/audio.cpp/LICENSE.libyaml` |
| [Zig](https://ziglang.org)'s runtime: its compiler_rt (both systems) and its libc (Windows), linked statically by Zig into both engine libraries, libsoxr and libopus, and on Windows also `launcher.exe`, pinned in `scripts/fetch_zig.ts` | Integer, floating-point and other helper routines the compiled code calls | MIT, Copyright (c) Zig contributors; parts ported from musl (MIT, Copyright © 2005-2020 Rich Felker, et al.) | `vendor/llama.cpp/LICENSE.zig` and `LICENSE.musl`, the same in `vendor/audio.cpp`, `vendor/soxr` and `vendor/opus` |
| [LLVM](https://llvm.org)'s libc++, libc++abi and libunwind, as Zig ships them, linked statically into both engine libraries | The C++ standard library | Apache-2.0 with LLVM Exceptions, under which the compiled-in portions need no notice | <https://llvm.org/LICENSE.txt> |
| [MinGW-w64](https://www.mingw-w64.org)'s runtime, as Zig ships it, linked statically into `llama.dll`, `audiocpp.dll`, `soxr.dll`, `opus.dll` and `launcher.exe` (Windows only) | Start-up code and C library functions on Windows | Public domain in the main; the rest under the Zope Public License 2.1, Copyright (c) 2009-2013 by the mingw-w64 project | `vendor/llama.cpp/LICENSE.mingw-w64`, the same beside the other three DLLs |
| gdtoa (David M. Gay), part of the MinGW-w64 runtime (Windows only) | Converting between numbers and text in the C library's formatting functions | Lucent's permission notice, Copyright (C) 1998 by Lucent Technologies | `vendor/llama.cpp/LICENSE.gdtoa`, the same beside the other three DLLs |
| [Silero VAD](https://github.com/snakers4/silero-vad)'s weights (`silero_vad_16k.safetensors`), as audio.cpp bundles them (`assets/framework/models/silero_vad`), copied unchanged beside `libaudiocpp.so` | Transcription: finding the speech in a recording | MIT, Copyright (c) 2020-present Silero Team | `vendor/audio.cpp/LICENSE.silero_vad` |
| [libsoxr](https://sourceforge.net/projects/soxr/) (the SoX Resampler Library, `libsoxr.so.0`; `soxr.dll` in the Windows installer), version and commit pinned in `scripts/zigbuild_soxr.ts`, built unchanged with Zig | Resampling for audio.cpp (the voice samples) and for the Opus encoder (the speech) | LGPL-2.1 or later, Copyright (c) 2007-18 robs; the PFFFT code in it is under a BSD-like license (Copyright (c) 2013 Julien Pommier, and 2004 University Corporation for Atmospheric Research for the FFTPACK parts), stated in its source file; it is a separate shared library that can be replaced by another build of the same version, and its source is the repository at the pinned commit (the same files as the release tarball `soxr-0.1.3-Source.tar.xz`) | `vendor/soxr/LICENCE` and `vendor/soxr/COPYING.LGPL` |
| [libopus](https://opus-codec.org) (`libopus.so.0`; `opus.dll` in the Windows installer), version and commit pinned in `scripts/zigbuild_libopus.ts`, built unchanged with Zig | Encoding the speech stream as Opus; libsoxr resamples the audio it takes | BSD-3-Clause, Copyright 2001-2023 Xiph.Org, Skype Limited, Octasic, Jean-Marc Valin, Timothy B. Terriberry, CSIRO, Gregory Maxwell, Mark Borgerding, Erik de Castro Lopo, Mozilla, Amazon, with the royalty-free patent licenses named in the text | `vendor/opus/COPYING` |
| [turndown](https://github.com/mixmark-io/turndown) (its browser build, `dist/turndown.js` of the npm package), pinned in `scripts/fetch_turndown.ts` | Runs inside a web page the server opens: the page's HTML as Markdown | MIT, Copyright (c) 2017 Dom Christie | `vendor/turndown/LICENSE` |
| [Bun](https://bun.sh) (`usr/bin/bun` in the AppImage, `bun.exe` on Windows), built from its source with `scripts/patches/bun-minimal.patch` | JavaScript runtime and HTTP server | MIT for Bun itself; the executable also contains statically linked components under their own licenses, among them JavaScriptCore (LGPL-2.0 or later) | <https://bun.com/docs/project/licensing> |

| [pdf-inspector](https://github.com/firecrawl/pdf-inspector), its WebAssembly build (the `pdf-inspector` branch of this app's repository, built by wasm-pack from [ruihe774/pdf-inspector@f1440c1](https://github.com/ruihe774/pdf-inspector/commit/f1440c104617e4779cb269dd5b77a9783d085800), upstream 1.27.2 plus two changes not yet upstream, pinned by commit in `scripts/fetch_web_libs.ts`) | Runs in the browser: the text of a PDF page as Markdown | MIT, Copyright (c) 2026 Firecrawl; the binary embeds CMaps derived from Adobe's CMap resources (BSD 3-Clause, Copyright 1990-2009 Adobe Systems Incorporated) | `public/vendor/pdf-inspector/LICENSE` |
| [pdf.js](https://github.com/mozilla/pdf.js) (`pdfjs-dist`, the legacy build), pinned in `scripts/fetch_web_libs.ts` | Runs in the browser: the page thumbnails of a PDF | Apache-2.0, Copyright Mozilla Foundation | `public/vendor/pdfjs/LICENSE` |
| Data and decoders that come with pdf.js: Adobe's CMaps (`cmaps/`), the Foxit Symbol and Dingbats fonts (`standard_fonts/`), the OpenJPEG, JBIG2 (PDFium) and qcms decoders compiled to WebAssembly (`wasm/`), an ICC profile (`iccs/`) | Used by pdf.js for PDFs that need them | Each under its own license: BSD 3-Clause (CMaps, Foxit fonts, JBIG2), BSD 2-Clause (OpenJPEG), MIT (qcms), CC0 (the profile), and Apache-2.0, BSD and MIT for Mozilla's glue code | The `LICENSE*` files in those four directories under `public/vendor/pdfjs/` |
| [Temml](https://github.com/ronkok/Temml) 0.14.1 (`temml` on npm: its ES module build, which includes Temml's ports of the mhchem and physics packages, and its stylesheet for Noto Sans Math), pinned in `scripts/fetch_web_libs.ts` | Runs in the browser: equations in Markdown (TeX) as MathML | MIT, Copyright (c) 2020 Ron Kok. Temml is derived from KaTeX (MIT, Copyright (c) 2013-2020 Khan Academy and other contributors), whose notice its license file does not repeat; its mhchem port is of MathJax's mhchem extension, Apache-2.0, Copyright (c) 2011-2015 The MathJax Consortium and (c) 2015-2018 Martin Hensel (the notice is in the module) | `public/vendor/temml/LICENSE` |
| [Noto Sans Math](https://github.com/notofonts/math) 3.000 (`NotoSansMath-Regular.woff2`, the TrueType build from [notofonts/notofonts.github.io@55773c3](https://github.com/notofonts/notofonts.github.io/commit/55773c3eb233b5a0eaa07de6226da189b136b4f0) compressed to WOFF2 without change to the glyphs, on the `noto-sans-math` branch of this repository), pinned by commit and checksum in `scripts/fetch_web_libs.ts` | The font of the equations | SIL Open Font License 1.1, Copyright 2022 The Noto Project Authors | `public/vendor/temml/NotoSansMath-OFL.txt` |
| [undoc](https://github.com/iyulab/undoc), its WebAssembly build with only the docx format (the `undoc` branch of this app's repository, built by wasm-pack from [iyulab/undoc@1de4fb3](https://github.com/iyulab/undoc/commit/1de4fb3a22c448465e9b889193102ce031ec2046), pinned by commit in `scripts/fetch_web_libs.ts`) | Runs in the browser: the text of a Word (.docx) document as Markdown | MIT, Copyright (c) 2025 iyulab; the binary links Rust crates, each under MIT or under MIT or Apache-2.0 at the user's choice (among them zip, quick-xml, cfb, serde_json and wasm-bindgen), except constant_time_eq, under CC0-1.0, MIT-0 or Apache-2.0 at the user's choice, whose texts come with each crate | `public/vendor/undoc/LICENSE` |

`libaudiocpp.so` is built from audio.cpp's source with two changes of ours, in this app's repository:
`scripts/patches/audiocpp-abort.patch`, a function that lets the app stop an utterance that is being
generated, and `scripts/patches/audiocpp-zig-link.patch`, which removes a linker option that Zig's
linker does not know.

The AppImage is packed with [appimagetool](https://github.com/AppImage/appimagetool) and the
[type2-runtime](https://github.com/AppImage/type2-runtime), whose code is embedded at the start of the
AppImage file; their notices are in those projects' repositories.

Not included in the AppImage and taken from the system: the C library (glibc),
the Vulkan loader and the GPU driver, `curl` (used by `fetch`), and the browser that opens web pages
for translation (Chrome, Chromium, Edge or Brave; the system WebKit on macOS).

The web app (`public/`) loads no fonts or scripts from the network. Its only third-party code and
fonts are the two PDF libraries, Temml with Noto Sans Math and undoc above, in `public/vendor/`:
files of this app's own server, downloaded by `scripts/fetch_web_libs.ts` (they are not in the
repository) and packed into the AppImage.
`prompts/` holds the four NativeLong prompt templates of
[bilibili/Index-Translate](https://github.com/bilibili/Index-Translate) (Apache-2.0).

## Models and voices that `fetch` downloads

They are not in the AppImage and not in this repository. `fetch` prints the notice of each one it is
about to download and asks for `yes` first (the same text as here, in short).

### Index-Translate-9B and Index-NativeLong-9B (`index-translate-9b`, `index-nailong-9b`)

- Authors: IndexTeam (bilibili). Files: `Index-Translate-9B-GGUF`, `Index-Nailong-9B-GGUF` on Hugging Face.
  With `index-translate-9b` comes its image encoder (`Index-Translate-9B.mmproj-Q8_0.gguf`), a second
  file of the same repository, which lets the model read the text in an image.
- License: Apache-2.0 (as stated on both model cards).
- <https://huggingface.co/IndexTeam/Index-Translate-9B-GGUF>, <https://huggingface.co/IndexTeam/Index-Nailong-9B-GGUF>

### IndexTTS-2.5 (`index-tts-2.5`)

- Authors: bilibili (IndexTeam). The file is audio.cpp's GGUF conversion (`audio-cpp/audio.cpp-gguf`,
  `IndexTTS2.5-GGUF`, Q8_0), a Derivative Work in the license's terms.
- License: **bilibili Model Use License Agreement**, not an Apache or MIT license. It is a limited,
  royalty-free license with these conditions, among others (the full text governs; the Chinese
  version prevails over the English one):
  - Anyone whose (or whose affiliates') products had more than 100 million monthly active users, or
    whose annual revenue exceeded RMB 1 billion, needs a separate license from bilibili.
  - The model and anything derived from it must not be used to improve another AI model, except
    IndexTTS-2 itself, its derivatives, or non-commercial AI models.
  - No use that violates the law where the output or the model is generated or used (false
    information, discriminatory content, privacy violations), and no use in high-risk scenarios such
    as medical diagnosis, autonomous driving, military applications, critical-infrastructure control,
    large-scale biometric surveillance or automated decision-making.
  - Whoever distributes the model must keep the copyright notices and a copy of the license, and
    bind recipients to it. A distributed derivative must say that its modifications are not endorsed
    by bilibili.
  - The model and its output are provided as is; you answer for what you make with them (including
    other people's rights in a voice you imitate). bilibili can revoke the license on breach.
  - Chinese law governs; disputes go to the Shanghai Arbitration Commission.
- Full text: <https://huggingface.co/IndexTeam/IndexTTS-2.5/blob/main/LICENSE>
- <https://huggingface.co/audio-cpp/audio.cpp-gguf/tree/main/IndexTTS2.5-GGUF>

### Example voices (downloaded with `index-tts-2.5`)

- Eleven speaker recordings (`voice_01.wav` …) from the IndexTTS-2 demo space,
  <https://huggingface.co/spaces/IndexTeam/IndexTTS-2-Demo>, whose card states Apache-2.0. Who the
  speakers are and what they agreed to is not stated there. A voice is imitated by the speech model,
  so use only voices you have the right to use; your own uploads are your responsibility.

### Mel-Band RoFormer (`mel-band-roformer`)

- Voice separation model, audio.cpp's GGUF conversion (`audio-cpp/audio.cpp-gguf`,
  `Mel-Band-RoFormer-GGUF`, Q8_0).
- License: MIT according to audio.cpp's list of model licenses, which names the checkpoint
  <https://huggingface.co/mlx-community/mel-roformer-mlx> (MIT on its card).
- <https://huggingface.co/audio-cpp/audio.cpp-gguf/tree/main/Mel-Band-RoFormer-GGUF>,
  <https://github.com/0xShug0/audio.cpp/blob/main/docs/model_licenses.md>

### MOSS-Transcribe-Diarize (`moss-transcribe-diarize`)

- Transcription model with speakers and times (`POST /transcriptions`, a preview), by OpenMOSS-Team,
  audio.cpp's GGUF conversion (`audio-cpp/audio.cpp-gguf`, `MOSS-Transcribe-Diarize-GGUF`, Q4_K), which
  carries the Apache-2.0 `LICENSE` of the original.
- License: Apache-2.0.
- <https://huggingface.co/OpenMOSS-Team/MOSS-Transcribe-Diarize>,
  <https://huggingface.co/audio-cpp/audio.cpp-gguf/tree/main/MOSS-Transcribe-Diarize-GGUF>
- Downloaded with it: CED-tiny (Consistent Ensemble Distillation, mispeech), an AudioSet audio
  tagger that tells whether a recording has music to take out first, as audio.cpp's GGUF conversion
  (`CED-GGUF`, F32). License: Apache-2.0 (the checkpoint; CED's training code, which is not used,
  is GPL-3.0). The file embeds AudioSet's class labels, from the AudioSet ontology (Google,
  CC BY-SA 4.0).
- <https://huggingface.co/mispeech/ced-tiny>, <https://huggingface.co/audio-cpp/audio.cpp-gguf/tree/main/CED-GGUF>,
  <https://research.google.com/audioset/>

### SaT 3L-SM (`sat-3l-sm`)

- Sentence segmentation model (where reading aloud cuts a text into utterances): `segment-any-text/sat-3l-sm` of
  [wtpsplit](https://github.com/segment-any-text/wtpsplit), as an 8-bit ONNX export by jiangzhuo9357
  (`jiangzhuo9357/sat-3l-sm-onnx`, `model.onnx`), with `tokenizer.json`, which is the tokenizer of
  `FacebookAI/xlm-roberta-base`, unmodified. Both files are downloaded into `models/sat-3l-sm/`.
- License: MIT (the weights; wtpsplit's code, Copyright (c) 2024 Benjamin Minixhofer, Markus Frohmann,
  Igor Sterner; the repository carries wtpsplit's `LICENSE`; and xlm-roberta-base, whose tokenizer it is).
- <https://huggingface.co/jiangzhuo9357/sat-3l-sm-onnx>, <https://huggingface.co/segment-any-text/sat-3l-sm>,
  <https://huggingface.co/FacebookAI/xlm-roberta-base>

### LaBSE (`labse`)

- Sentence embedding model (which sentence of a translation matches which of the source): LaBSE
  (Language-agnostic BERT Sentence Embedding, Feng et al., Google) as `sentence-transformers/LaBSE`,
  as keisuke-miyako's Q8_0 GGUF (`keisuke-miyako/LaBSE-gguf-q8_0`, `LaBSE-Q8_0.gguf`, saved as `model.gguf`;
  llama.cpp's converter output), run by llama.cpp, with Xenova's copy of the WordPiece `vocab.txt`
  (`Xenova/LaBSE`), and the pooling layer of `sentence-transformers/LaBSE` (`2_Dense/model.safetensors`,
  saved as `dense.safetensors`). The files are downloaded into `models/labse/`.
- License: Apache-2.0 (as stated on the sentence-transformers model card; the GGUF repository carries no license
  of its own and names `sentence-transformers/LaBSE` as its base model, as Xenova's does).
- <https://huggingface.co/sentence-transformers/LaBSE>, <https://huggingface.co/keisuke-miyako/LaBSE-gguf-q8_0>, <https://huggingface.co/Xenova/LaBSE>

## Methods from publications

- Sentence alignment (`src/align.ts`) follows the dynamic programming step of AIlign as its paper
  describes it: Olivier Kraif, "Adaptative Bilingual Aligning Using Multilingual Sentence Embedding",
  2024, <https://arxiv.org/abs/2403.11921> (CC BY 4.0). It is our own implementation from the paper;
  no code of AIlign's repository (CC BY-NC) is used.

## Keeping this file true

Changing a pin in `scripts/zigbuild_llamacpp.ts`, `scripts/zigbuild_audiocpp.ts`, `scripts/fetch_zig.ts`, `scripts/zigbuild_soxr.ts`, `scripts/zigbuild_libopus.ts`, `scripts/build_appimage.ts`,
`scripts/fetch_web_libs.ts` or `scripts/fetch_models.ts`, or adding a model, a library or a download, means checking its license and
updating this file and `NOTICES` in `scripts/fetch_models.ts`.

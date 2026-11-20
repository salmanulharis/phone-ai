# Decisions and deviations from the brief

Each entry covers what the brief asked for, what was built, and why. Hard Rule 8 says to explain platform limits rather than work around them silently.

## Process

- **Phase gating.** The brief asked to stop after each phase. A later instruction asked for the whole implementation first and testing at the end, and that instruction was followed. All phases were built, then tested together. Phase 5, which is optional and behind feature flags, was not built (see "Not built").
- **Commits.** The folder was not a git repository, and no commits were made. Committing is left to you.

## Platform and toolchain

| Item | Choice | Reason |
|---|---|---|
| compileSdk | 37 | navigation-compose 2.10 and androidx.hilt 1.4 declare `minCompileSdk=37` |
| targetSdk / minSdk | 36 / 26 | as briefed; LiteRT-LM's AAR minSdk is 24 |
| Kotlin / AGP / Gradle | 2.4.21 / 9.5.0 / 9.8.2 | AGP 9 built-in Kotlin; matches a working sibling project on this machine |
| KSP | 2.3.12 | 2.3.13 is marked defective upstream; 2.3.14 is less than 2 weeks old |
| ABIs | arm64-v8a only | LiteRT-LM and llama.cpp target phones; x86_64 emulators cannot meaningfully run these models |

## Architecture deviations

- **Extra modules.** `:core:network` holds the shared egress-enforcing HTTP client, used by both remote adapters and the downloader, so that code is not duplicated. `:feature:ui` holds the theme and shared components. `:core:model`, `:core:gateway`, `:core:network`, `:remote:openai` and `:remote:comfyui` are plain JVM modules, which makes their tests fast and keeps them free of Android dependencies.
- **Vector search: no sqlite-vec.** Android's framework SQLite cannot load extensions. Bundling a custom SQLite with sqlite-vec would also replace SQLCipher and lose encryption at rest. Instead, embeddings are stored as L2-normalised float32 BLOBs in the encrypted DB, and an exact cosine scan runs in 512-row pages. This is fine up to tens of thousands of chunks. Above that, an ANN index would be needed.
- **Embeddings run on llama.cpp (GGUF), not LiteRT.** EmbeddingGemma ships as GGUF (ggml-org) and as `.tflite` + SentencePiece. Using GGUF reuses the llama.cpp runtime we already ship, avoiding a second tokenizer stack. The catalog offers EmbeddingGemma-300M and nomic-embed-text-v1.5, including their required task prefixes.
- **Speech: platform engines, not LiteRT/ONNX models.**
  - STT uses `SpeechRecognizer.createOnDeviceSpeechRecognizer` (API 31+), which runs on the device. On devices without it, the default recognizer may use a network service. The UI labels this, and it is disabled in privacy-locked chats.
  - TTS uses Android `TextToSpeech`.
  - Remote STT/TTS (Whisper-style `/audio/transcriptions` and `/audio/speech`) is in the OpenAI adapter.
  - A bundled Whisper model plus ONNX Runtime would add 75 MB or more and another runtime. This is listed under Open questions.
- **"Low-confidence local answer → escalate".** Small local models expose no reliable confidence signal, so escalation is (a) automatic on engine failure before any output, falling back once to the next eligible model, and (b) one tap: "Stronger model" re-asks the same turn with the same history on a higher quality tier.
- **Model reasoning.** Qwen3-class models think before answering. LiteRT-LM returns the thinking in `Message.channels`, while llama.cpp and some servers inline `<think>` blocks or `reasoning_content`. All of these are mapped to a separate `Reasoning` event, shown collapsed, stored apart, and never re-sent as history. `SamplingParams.thinking=false`:
  - LiteRT-LM: switches thinking off via `ThinkingConfig`.
  - llama.cpp: pre-fills an empty think block when the model's template uses one, which is what those templates do for `enable_thinking=false`.

## Platform limits (Rule 8)

- **"Backend actually used" for LiteRT-LM.** The Kotlin API has no getter for it. The engine tries GPU (when the probe verified OpenCL works) and falls back to CPU if `initialize()` throws. It reports the backend whose initialisation succeeded, plus a note when GPU failed. Whether the native layer can silently fall back inside a "successful" GPU init is unverified.
- **Thermal headroom.** The probe device (Galaxy M31, Android 16 build) returns `NaN` from `getThermalHeadroom`. The router then relies on `getCurrentThermalStatus` and the status listener. The router treats headroom ≥ 0.85 (SEVERE = 1.0) as hot, so it steps down before the OS throttles.
- **Foreground service type.**
  - Model downloads and the image queue use `dataSync`, the documented type for "data upload or download". On Android 15+ it is capped at 6 h per 24 h, and the queue checkpoints its state in the database.
  - Chat inference runs while the app is in the foreground and needs no foreground service.
  - Long on-device inference in the background was not implemented as a foreground service. No documented type fits: `mediaProcessing` is for media transcoding, and `specialUse` needs Play review. This is an open question.
- **Local image generation (QNN).** Not shipped; see [IMAGE_LOCAL.md](IMAGE_LOCAL.md). The ImageEngine contract, job queue and UI are shared with the remote ComfyUI path, so a local engine can be added later without UI changes.
- **NNAPI** is not used anywhere (Rule 2).

## Not built (open)

- `:engine:aicore` (Gemini Nano via ML Kit GenAI). This module was optional; it was not built or verified.
- Phase 5 features (personal cluster backends, flash-streamed MoE, cross-device speculative decoding). These were optional, flag-gated and benchmark-first, and were not started.
- Hexagon backend for llama.cpp. It is experimental upstream and not wired in. OpenCL is behind `-Ppb.llama.opencl=true` but untested here, because the test device is a Mali GPU and llama.cpp's OpenCL backend targets Adreno.
- Custom ComfyUI workflow templates. The built-in graphs cover single-file SD1.5/SDXL/SD3-class checkpoints. FLUX needs UNET + dual-CLIP loader graphs, which a template import would add.

## Google Play for On-device AI (evaluation)

Play's on-device AI delivery serves model files through AI packs, with device targeting by SoC, which is how the per-chip NPU builds should ship on Play. This repo uses its own HTTPS catalog instead. That keeps sideload builds working, keeps SHA-256 verification under our control, and avoids tying the model catalog to the Play release cycle. The catalog already models per-SoC variants (`socVariants`), so moving NPU variants to AI packs later would change delivery but not the routing or loading code. The current Play program terms and quotas were not verified in this session and must be checked before relying on it.

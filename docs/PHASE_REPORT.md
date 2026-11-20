# Phase report: Phases 0–4 (2026-11-20)

All numbers below were measured in this project on the device listed, from `files/bench.jsonl` written by the instrumented tests. Each figure is a single run unless noted, not an average. No GPU, NPU or distributed performance is claimed beyond what is listed here.

## Device matrix

| Role | Device | Status |
|---|---|---|
| Mid-range (tested) | Samsung Galaxy M31 (SM-M315F): Exynos 9611, Mali-G72 MP3, 5.45 GB RAM, Android 16 / API 36 | all device tests run here |
| Flagship Snapdragon | none available | **not measured** |
| MediaTek / Tensor | none available | **not measured** |
| T2 personal compute | development PC running Ollama, reached from the phone via `adb reverse` (USB) | measured |

The brief asked for three device tiers; only one was available. The Snapdragon and MediaTek/Tensor paths (OpenCL on Adreno, NPU builds, `socVariants`) are implemented but unmeasured.

## Hardware probe (M31)

OpenCL works: Mali-G72 r0p1, OpenCL 3.0, enumerated through the native probe. Vulkan level 1, GLES 3.2, no NPU. The CPU benchmark scores 1.9–3.7 GFLOPS (fp32 matmul in a debuggable build; noisy, best-of-windows since the fix). The device is classified MID. The probe takes 3.6–5.8 s. `getThermalHeadroom` returns NaN on this build, so thermal status comes from `getCurrentThermalStatus` and the listener.

## Measured inference (M31)

| Engine / tier | Model | Backend (actual) | Load | TTFT | Decode | Resident mem (PSS Δ) |
|---|---|---|---|---|---|---|
| LiteRT-LM 0.19.1 (T1) | Qwen3-0.6B int4 `.litertlm` | **GPU** (requested GPU, init succeeded) | 14.3–17.1 s first load | 2.36 s (34-token prompt) | 8.7–8.9 tok/s | ~1.11 GB |
| LiteRT-LM, follow-up turn | same, live Conversation reused | GPU | – | 1.57 s | – | – |
| llama.cpp b12138 (T1) | Qwen3-0.6B Q8_0 GGUF | CPU (4 big cores) | 2.9–3.2 s | 1.14–1.18 s (30–34 tokens) | 10.6–11.0 tok/s | 0.47–1.04 GB |
| llama.cpp vision (T1) | SmolVLM-500M Q8 + mmproj | CPU | – | 23.3 s (256 px image, 158 tokens) | – | – |
| llama.cpp embeddings (T1) | nomic-embed-text-v1.5 Q8 | CPU | – | 3 texts in 376–387 ms | 768 dims | – |
| Ollama (T2) | qwen3:4b-instruct q4_K_M on the PC | REMOTE | – | 0.58 s | 4.9–5.6 tok/s | – |

Notes:
- llama.cpp turn 2 with KV-prefix reuse took 647 ms TTFT for 173 prompt tokens when thinking was on. With `thinking=false`, the injected empty think block diverges from the stored history, so less prefix is reused (2.68 s for 100 tokens). Correctness is not affected.
- Cancelling llama.cpp after 5 tokens left the session immediately reusable (test passed).
- Embeddings: similarity of related sentences was 0.68, unrelated 0.36.
- The T2 decode rate reflects this PC; prompt and decode both run on the PC.

## Soak (Phase 4 acceptance)

The soak ran continuous llama.cpp generation (Qwen3-0.6B Q8, 200 tokens per turn) for **30 minutes: 89 turns and 17,498 tokens, with no crash, no OOM and no thermal kill**. Decode held at 9.6–9.7 tok/s from minute 2 to minute 28, so there was no throttling. PSS was flat at 1.21–1.22 GB, so there was no leak. Thermal status stayed NONE throughout. The phone was charging during the run, so battery drain under load was **not measured**.

## Tests

| Suite | Count | Result |
|---|---|---|
| JVM unit tests (router, scheduler, orchestrator, OpenAI adapter, ComfyUI adapter, egress/TLS policy, catalog, downloader, chunker, vector math, think-tag splitter, TTS chunking, probe classification, local-image verdict) | 102 | all pass |
| Device tests on the M31 (security, probe, LiteRT-LM, llama.cpp text/cancel/embeddings/vision, Ollama) | 10 | all pass |
| End-to-end through the production Hilt graph on the M31 | 6 | all pass |
| 30-minute soak | 1 | pass |
| Android lint | – | 0 errors; remaining warnings are deliberate (cleartext base config, pinned versions) |

The end-to-end tests cover:
- The router sends chat to personal compute, and tier, backend and TTFT are persisted.
- Offline mode with no local model is blocked with its reason.
- A real catalog download from Hugging Face is SHA-256-verified and installed via WorkManager.
- Local knowledge indexing followed by a RAG answer with citations.
- A remote embedder is used only when chosen.
- An image job with no generator fails with a clear message.

The app was also launched on the device and every tab opened with no crash.

## Bugs found by testing and fixed

1. **Qwen3 reasoning was lost or consumed the whole answer.** LiteRT-LM puts reasoning in `Message.channels`, and llama.cpp emits `<think>` inline. Reasoning is now a first-class event, displayed separately, and can be switched off per chat.
2. A Hilt dependency cycle (registry → engine factory → device monitor → residency → registry) was removed by inverting it to a `StateFlow`.
3. The chunker emitted an overlap-only final chunk, and hard-split chunks exceeded the size target.
4. A blocked route said "no model available" without the policy cause, such as offline mode.
5. The device tier flapped between MID and LOW because of benchmark noise. RAM now decides, and CPU speed only demotes clearly slow devices.
6. The Settings layout was broken by a long OpenCL driver string (found in an on-device screenshot).
7. Smaller fixes: a scheduler permit double-release race (caught in review before testing), and a CMake 3.22 incompatibility in FetchContent.

## Known issues

- LiteRT-LM first load takes 14–17 s on this device. The `cacheDir` is set, so later loads should be faster, but this was not measured.
- On-device image generation is not shipped ([IMAGE_LOCAL.md](IMAGE_LOCAL.md)). Images require a ComfyUI server. The ComfyUI adapter is verified against a mock server only; no real ComfyUI was available.
- Remote STT/TTS is implemented but was not exercised against a real server.
- The llama.cpp OpenCL build flag is untested (Mali device; the backend targets Adreno).
- The database schema is at version 1 with no migrations. It changed during development, so test devices must reinstall.

## Open questions for you

1. Which flagship Snapdragon and MediaTek/Tensor devices should complete the device matrix?
2. Image generation: will you run a ComfyUI server (which checkpoints?), or should the QNN on-device path be pursued with a Snapdragon device?
3. Distribution: Play or sideload? This decides the AI-pack model delivery and the foreground-service declarations.
4. Should a bundled offline STT model (Whisper-class) replace or augment platform recognition?
5. NSFW and content policy for image prompts. None is implemented yet.

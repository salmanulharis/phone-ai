# Phone AI

(The repository, Gradle modules and package id keep the original `phonebuddy` name so installed data and builds stay compatible.)

An Android AI app that runs LLM chat, vision, voice, RAG and image generation across three tiers behind one interface:

| Tier | Where | Engines in this repo |
|---|---|---|
| T1 on-device | the phone | LiteRT-LM (CPU/GPU/NPU), llama.cpp (JNI, CPU; OpenCL opt-in), platform speech, llama.cpp embeddings |
| T2 personal compute | your PC / GPU box on LAN or VPN | any OpenAI-compatible server (Ollama, llama.cpp server, vLLM, LM Studio), ComfyUI |
| T3 cloud | hosted APIs | any OpenAI-compatible API (OpenAI, OpenRouter, …), hosted ComfyUI |

A policy router picks the tier per request (privacy lock, offline, cost cap, thermal/battery/RAM, task type, context size, model quality), and every answer shows where it ran, on which backend, and how fast.

## Status

**Working prototype.** Built in November 2026 and tested on one device only, a Samsung Galaxy M31 (Exynos 9611, Mali-G72, Android 16). It is not published on Google Play and has no release builds.

- Verified on the M31: on-device chat with LiteRT-LM and llama.cpp, vision, embeddings and RAG, routing to Ollama on a PC, on-device text-to-image with stable-diffusion.cpp on the CPU, and the AI image planner (quick device suite, 22/22). The full verify-and-refine run on the device was not completed.
- Implemented but not measured: the Snapdragon and MediaTek/Tensor paths (OpenCL on Adreno, NPU builds), the experimental llama.cpp OpenCL flag, and remote speech-to-text and text-to-speech.
- Verified only against a mock server: the ComfyUI adapter.
- Not implemented: NPU (QNN) image generation, which needs proprietary per-SoC runtimes ([docs/IMAGE_LOCAL.md](docs/IMAGE_LOCAL.md)), and a content policy for image prompts.
- The database is at schema version 1 with no migrations.

Built with AI-assisted coding (Claude); commits carry co-author trailers.

The measured results are in [docs/PHASE_REPORT.md](docs/PHASE_REPORT.md) (a snapshot from 2026-11-20, before CPU image generation was added). Every deviation from the original brief, with its reason, is in [docs/DECISIONS.md](docs/DECISIONS.md).

## Modules

```
:app                    Hilt graph, startup, navigation
:core:model             shared types (messages, jobs, capabilities, tiers, device state, policy)
:core:gateway           engine/provider interfaces, Router, ProviderRegistry, PriorityScheduler, Residency, ChatOrchestrator  (pure Kotlin/JVM)
:core:network           egress-enforcing OkHttp clients (TLS, private-LAN-only HTTP, cert pinning)  (JVM)
:core:resources         hardware probe (+ native OpenCL check), CPU benchmark, thermal/battery/RAM/network monitor
:core:modelmanager      catalog, resumable verified downloads (WorkManager, dataSync FGS), quota + LRU eviction
:core:storage           SQLCipher Room DB, Keystore cipher, secret store, settings, encrypted blobs, vector store
:engine:litertlm        LiteRT-LM text/vision engine with GPU→CPU fallback and actual-backend reporting
:engine:llamacpp        llama.cpp b12138 via JNI: text, vision (mtmd), embeddings, KV-cache prefix reuse
:engine:embedding       embedding service (local GGUF by default; remote only if the user picks it)
:engine:speech          on-device speech recognition (API 31+), TextToSpeech, WAV recorder for remote STT
:engine:image-local     on-device diffusion: stable-diffusion.cpp (CPU) via JNI, SDXS preset, inpaint/outpaint, ESRGAN
:remote:openai          OpenAI-compatible chat (SSE, tools, vision), embeddings, STT, TTS  (JVM)
:remote:comfyui         ComfyUI adapter: discovery + validated templates (FLUX.2 klein, SAM 3 text masks), jobs API,
                        client prompt ids, websocket progress/previews, polling fallback  (JVM)
:feature:ui             theme + shared components ("where did this run" badge)
:feature:chat|image|knowledge|models|settings   screens and their services
```

## Build

Requirements: Android SDK with platform 37 and NDK 29.0.14206865, CMake 3.22.1 (SDK), JDK 17+ (Android Studio's JBR works). The first native build downloads the pinned llama.cpp b12138 source archive, which is verified by SHA-256.

```bash
./gradlew :app:assembleDebug                    # APK (arm64-v8a)
./gradlew test testDebugUnitTest                # JVM unit tests
./gradlew :app:connectedDebugAndroidTest        # on-device tests (see below)
./gradlew :app:assembleDebug -Ppb.llama.opencl=true   # experimental: ggml OpenCL (needs OpenCL headers/ICD in the NDK sysroot)
```

### On-device tests

The device tests need small models in the app's external files directory, and Ollama on the host for the T2 test:

```bash
adb shell mkdir -p /sdcard/Android/data/com.techbysh.phonebuddy/files/test-models
adb push Qwen3-0.6B-Q8_0.gguf Qwen3-0.6B_dynamic_wi4b32_afp32.litertlm nomic-embed-text-v1.5.Q8_0.gguf \
         SmolVLM-500M-Instruct-Q8_0.gguf mmproj-SmolVLM-500M-Instruct-Q8_0.gguf \
         /sdcard/Android/data/com.techbysh.phonebuddy/files/test-models/
adb reverse tcp:11434 tcp:11434          # phone → Ollama on this PC
adb shell am instrument -w com.techbysh.phonebuddy.test/androidx.test.runner.AndroidJUnitRunner
adb shell am instrument -w -e soakMinutes 30 -e class com.techbysh.phonebuddy.SoakDeviceTest \
         com.techbysh.phonebuddy.test/androidx.test.runner.AndroidJUnitRunner
adb shell cat /sdcard/Android/data/com.techbysh.phonebuddy/files/bench.jsonl   # measured numbers
```

The URLs and SHA-256 hashes for these files are in `core/modelmanager/src/main/assets/model_catalog.json`. Tests whose model file is missing are skipped, not failed.

## Using the app

1. **Models**: download a model. The card says whether it fits this device's 30%-of-RAM budget. Gated models (Gemma) need a Hugging Face token, which is stored encrypted.
2. **Settings → Providers**: add your PC (presets for Ollama, llama.cpp server, vLLM, ComfyUI) or a cloud API. Plain HTTP is allowed only for private-network hosts, and only when you opt in for that provider.
3. **Chat**: "Auto" lets the router choose, or you can pick a model. Every answer carries a tier badge; tap it for the routing reasons. Each answer also shows tok/s, TTFT and the backend actually used. "Stronger model" re-asks with escalation. Per-chat settings: privacy lock, pin model, allow switching, knowledge base, system prompt.
4. **Knowledge**: add text, Markdown, CSV, JSON or HTML files, or pasted text. Documents are chunked and embedded on the device, and answers cite their sources as [n].
5. **Images**: text-to-image, img2img, inpaint (paint a mask), outpaint and upscale go through the job queue. You get step previews and can cancel, re-use a seed, or save to the gallery.
   - **Describe it**: type what you want; a text model fills an editable plan (mode, style, shape, quality, prompt, checks), code picks the numbers, then you generate. Grammar-constrained JSON on llama.cpp models, `response_format` JSON schema on Ollama/OpenAI, keyword rules as a fallback.
   - **Check & refine** (Settings toggle, or the button on a result): a vision model answers yes/no per check; failed checks trigger a new seed with emphasis, or a SAM 3 region repaint on ComfyUI. Up to 2 extra rounds on the phone, 3 on a PC; the best image is kept and every candidate is shown.
   - **In chat**: "draw me …" or `/image …` plans and generates, and the picture appears in the conversation.
   - With a ComfyUI server, the Images screen shows its GPU, VRAM and which templates are available (or what is missing). See [docs/IMAGE_PLAN.md](docs/IMAGE_PLAN.md).

## Licence

MIT. See [LICENSE](LICENSE). llama.cpp, ggml and stable-diffusion.cpp are fetched at build time under their own MIT licences; Gradle dependencies keep theirs (mostly Apache-2.0). Models are downloaded by the user and are covered by their own licences.

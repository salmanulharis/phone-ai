# Image generation v2: plan and status

Status: **A–E implemented** (C needs a run against the real ComfyUI; D/E device measurements pending, see docs/TESTING.md "To do next"). F–G not started. Researched 2026-11-20 from current repos, model cards and docs. Items marked *(verify)* were not confirmed and will be measured or checked in Phase A before anything depends on them.

## 1. The goal in one picture

```
 "make a cozy cabin at night,        ┌──────────────┐   IntentPlan (JSON)      ┌────────────────────┐
  then make the sky purple"  ──────► │   PLANNER    │ ───────────────────────► │  ROUTER (Kotlin)   │
                                     │ local 0.6B / │  mode, subject, style,   │ ComfyUI reachable? │
                                     │ PC qwen3:4b  │  aspect, quality, edit,  │ VRAM/models fit?   │
                                     └──────────────┘  constraints[≤5]         │ device RAM/heat?   │
                                            ▲                                  └──────┬───────┬─────┘
                                            │ retry with fixes                        │       │
                                     ┌──────┴───────┐                    ┌────────────▼──┐ ┌──▼──────────────┐
                                     │  VERIFIER    │ ◄── image ──────── │ LOCAL ENGINE  │ │ COMFYUI (your PC)│
                                     │ yes/no per   │                    │ sd.cpp (CPU)  │ │ template library │
                                     │ constraint   │ ◄── image ──────── │ SDXS / LCM    │ │ FLUX.2 klein,    │
                                     │ (SmolVLM/PC) │                    │ instant draft │ │ edit, SAM3 mask  │
                                     └──────────────┘                    └───────────────┘ └─────────────────┘
```

**Principles from the research:**
1. **The AI fills a small fixed form and never builds ComfyUI graphs.** ComfyUI's own docs warn that agent-built graphs are error-prone. Graphs come from a vetted template library.
2. **Code chooses the numbers.** Steps, CFG, sampler and resolution come from a preset table keyed by (model, quality, aspect). Seeds are random and logged.
3. **The AI decides intent; Kotlin decides the backend.** The existing Router gets image-specific inputs (ComfyUI reachability, VRAM, which models are installed there).
4. **Verify with yes/no checks, not open critique.** Published gains from refine loops are in composition (position, count, attribute binding), and the judges in those papers are 7B+. On-device we only ask a 500M VLM yes/no questions.

## 2. Why these components (research summary)

### On-device runtime: stable-diffusion.cpp on CPU, plus optional GPU tiers later

| Option | Verdict | Why |
|---|---|---|
| **stable-diffusion.cpp** (MIT, very active) | **Default** | Same ggml family as our llama.cpp. Has progress, step-preview, cancel and upscale APIs. Supports SDXS, SD-Turbo, LCM, SDXL, FLUX.2 klein, inpaint masks and ESRGAN. CPU works everywhere. |
| sd.cpp GPU (Vulkan / OpenCL) | Not on the M31 | OpenCL accepts **Adreno only**. Vulkan needs **1.2** (the M31 has 1.1) and crashed on Mali-G68 and Adreno 750 in third-party tests. Offer only as an opt-in that is benchmarked on each device. |
| MNN diffusion (Apache-2.0) | Later, opt-in GPU tier | The only maintained Mali OpenCL path, but slow (about 158 s for 20 steps at 640 px on one Mali) and gave distorted output on a Dimensity 7300. No cancel or preview API. |
| Qualcomm QNN (AI Hub SD1.5) | Later, Snapdragon tier | NPU; a few seconds per image on 8 Gen 3 class SoCs. Proprietary runtime per SoC. |
| MediaPipe Image Generator | No | Effectively abandoned (last release 2025-07). |
| ONNX Runtime | No for diffusion | Its Android GPU path (NNAPI) is deprecated; we would also have to write the whole pipeline. |
| Local Dream app code | No | CC BY-NC (non-commercial). |
| ncnn SD | No | Needs about 7 GB of RAM. |

**Published phone timings** (other phones, 512 px, one step, sd.cpp CPU):

| Model | Galaxy S24 | Galaxy A53 (Exynos 1280) |
|---|---|---|
| SDXS Q8 | 5.9 s | 26–29 s |
| SD-Turbo | 11.8 s | killed by the low-memory killer |

Peak memory for SDXS is about 1.4 GB. **Estimate for the M31 (Cortex-A73): 40–70 s per image.** This is unmeasured; Phase A measures it.

### Models

| Use | Model (file, size) | License | Device class |
|---|---|---|---|
| Instant draft, 1 step | SDXS-512 DreamShaper: `concedo/sdxs-512-tinySDdistilled-GGUF` Q8_0, 683 MB | openrail++ (commercial OK) | all |
| Better local, 4–8 steps, inpaint, ControlNet | DreamShaper 8 LCM: `haven-ai-companion/dreamshaper8-lcm-gguf` q4_0, 1.63 GB | creativeml-openrail-m | 8 GB+ |
| Live previews | TAESD, 9.8 MB | MIT | all |
| High-end on-device | FLUX.2-klein-4B Q4_0 2.46 GB + Qwen3-4B Q4_0 2.38 GB + VAE 0.17 GB ≈ 5.0 GB | Apache-2.0 | 12 GB+, on demand |
| Upscale on device | RealESRGAN_x4plus 67 MB (sd.cpp ESRGAN); realesr-general-x4v3 4.9 MB if sd.cpp loads SRVGG *(verify)* | BSD-3 | all |
| Tap-to-mask | MediaPipe Interactive Segmenter `magic_touch.tflite`, 6.2 MB | Apache-2.0 | all |
| Background / person cut-out | MediaPipe selfie multiclass, 16.4 MB | Apache-2.0 | all |

**Avoided for licensing:**
- Non-commercial: 4x-UltraSharp, EdgeSAM, RMBG, FLUX.1 Kontext dev.
- AGPL: YOLO-World and YOLOE.
- SD-Turbo is allowed but carries Stability's revenue cap.

### ComfyUI (your PC): what to use there

| Template (API format, shipped in the app) | Model | VRAM | License |
|---|---|---|---|
| Fast txt2img | SDXL Turbo or Z-Image-Turbo | ~8 GB | see notes |
| **Quality txt2img + reference edit (default)** | **FLUX.2 klein 4B** | ~13 GB (8.4 GB with offload) | Apache-2.0 |
| Instruction edit ("make the sky purple") | FLUX.2 klein 4B; Qwen-Image-Edit-2511 + Lightning (best) | 13 / ~24 GB | Apache-2.0 |
| Text in images | Qwen-Image + Lightning | ~24 GB | Apache-2.0 |
| **Text→mask→inpaint** | **SAM 3.1 (`SAM3_Detect`, native)** + inpaint model | – | SAM License |
| Outpaint, img2img, upscale | existing graphs (RealESRGAN x4plus) | low | BSD-3 |
| Optional: ControlNet depth/canny; Wan 2.2 image→video | | | |

**ComfyUI API features to adopt:**
- `/models/{folder}` for discovery.
- `/system_stats` to check VRAM.
- Validating each template against `/object_info` before offering it.
- A client-chosen `prompt_id`, plus `/api/jobs` for status and cancel.
- `front: true` for interactive previews.
- `/free` before a VLM check on the same GPU.
- `/upload/mask`.

**Security:** ComfyUI has no authentication. Recommended setup: **Tailscale** (the app already allows the 100.64/10 range), or a reverse proxy with a bearer token. The app already sends `Authorization` and supports certificate pinning; that needs extending to the WebSocket.

### Planner

**On device:** Qwen3 0.6B/1.7B with llama.cpp **grammar-constrained** JSON. `llama_sampler_init_grammar(vocab, gbnf, root)` exists in our pinned version *(verify)*. It runs with thinking off and temperature 0, and 0.6B is adequate for filling one flat schema with enums.

**On the PC:** Ollama with `format` set to the JSON schema, for complex requests (multiple subjects, edits, text in the image). Qwen3-4B scores 57.6 on BFCL against 60.2 for 8B, which is fine for a single-turn plan. It also writes the natural-language prompt that FLUX/Qwen text encoders prefer.

**Fallback:** if the JSON doesn't parse, deterministic Kotlin keyword rules fill the plan, so the feature never dead-ends.

`IntentPlan` (flat, grammar-friendly):

```json
{ "mode": "txt2img|img2img|inpaint|outpaint|upscale|edit",
  "subject": "…", "style": "photo|illustration|anime|3d|painting|none",
  "aspect": "square|portrait|landscape|wide", "quality": "draft|normal|high",
  "positive_prompt": "…", "negative": "…",
  "edit_instruction": "…|null", "mask_target": "the sky|null",
  "constraints": ["a cabin", "night sky", "sky is purple"] }
```

The user sees the plan as an editable card ("Plan → review → Generate"). The planner can also be called as a **tool from Chat** ("draw me…" starts an image job and shows it inline).

### Verify and refine (optional, off by default)

- **When:** on automatically if the plan has 2 or more constraints, or when the user taps **Refine**.
- **How:** each constraint becomes a yes/no question. SmolVLM-500M answers on the device; a PC VLM (Qwen-VL via Ollama) answers when available.
- **On failure:**
  - A global error (wrong count or style) leads to a rewritten prompt and a new seed.
  - A local error ("the sky isn't purple") leads to an edit or inpaint using a SAM3 mask on ComfyUI, or a tap mask on the device.
- **Acceptance:** a candidate is accepted only if its passed-check count goes up.
- **Limits:**
  - Rounds: at most 2 on the device and 3 on the PC; papers saturate at 3–5.
  - Budgets: GPU seconds and LLM tokens.
  - Results: the best image so far is always kept, and every candidate is shown.
- **Differentiator:** no open-source mobile app we found does this. The closest, Off Grid, only enhances prompts.

## 3. What runs where

| Device | No ComfyUI | ComfyUI reachable |
|---|---|---|
| Low, 4–6 GB (e.g. your M31) | SDXS 1-step draft (~1 min, *(verify)*), tap-mask inpaint via SDXS img2img, ESRGAN upscale. **The chat model is unloaded first.** | Everything on ComfyUI. Planner on the PC. Verifier on the PC, or SmolVLM. |
| Mid, 8 GB | + DreamShaper LCM (4–8 steps, inpaint, depth ControlNet) | same |
| High, 12 GB+ | + FLUX.2 klein Q4 on demand | same |
| Snapdragon / Mali GPU (later) | QNN or MNN tier if the per-device benchmark beats CPU | same |

The ImageEngine contract, job queue and UI that already exist stay unchanged. Each new piece plugs in as a provider.

## 4. Phases (each ends with measured results on the M31)

| Phase | Scope | Exit criteria |
|---|---|---|
| **A. Spike** | Build `libsdcpp.so` (pinned commit at least 2 weeks old, its own ggml statically linked with hidden symbols, so llama.cpp b12138 is untouched). Run SDXS + TAESD on the M31 CPU. Check the Vulkan probe refuses cleanly. Check ESRGAN SRVGG loading. Check `llama_sampler_init_grammar` in b12138. | Measured s/image, peak RAM, temperature, and the cost of unloading/reloading the LLM. Go/no-go: ≤ 90 s and ≤ 1.6 GB peak on the M31. |
| **B. Local engine** | `LocalSdProvider` (ImageEngine): txt2img/img2img/inpaint/upscale, step previews through TAESD, cancel, residency (unload LLM first), catalog entries with SHA-256, a "slow on this device" warning. | Device tests pass; queue, preview and cancel work in the UI. |
| **C. ComfyUI v2** | Template library (API format + slot manifests), discovery and validation, VRAM-aware selection, `/api/jobs` + client `prompt_id`, WS auth header, edit and SAM3 text-mask templates, a "server capabilities" card. | Mock-server tests plus one run against your real ComfyUI. |
| **D. Planner** | `IntentPlan` schema; JNI grammar sampler; Ollama `format`; Kotlin fallback; preset table; plan card UI; chat tool hook. | ≥ 95% valid plans on a 50-prompt test set (local and PC), and a measured latency. |
| **E. Verify & refine** | Constraint checker (SmolVLM / PC VLM), refine strategies, budgets, candidate gallery. | On a fixed prompt set: % of constraints satisfied, before vs after, measured. |
| **F. Editor helpers** | MediaPipe tap-to-mask, person cut-out, mask editing UX. | Device tests. |
| G. Optional | MNN Mali GPU tier and QNN Snapdragon tier behind a per-device benchmark. | Faster than CPU on the device, or disabled. |

A + B make the phone work without your PC. C makes your PC much more capable. D + E are the "AI plans, then generates" layer.

## 5. Risks

- **Speed on the M31.** Local images on the M31 may be about a minute each. If Phase A exceeds 90 s, local generation becomes a manually enabled "offline draft" mode, and ComfyUI stays the default.
- **sd.cpp API churn.** The API was refactored on 2026-11-16, so we pin a commit and wrap it in one JNI file.
- **Memory.** The LLM and diffusion models cannot both be resident on 5.5 GB. The existing Residency manager will handle the hand-off (unload the chat model, generate, reload lazily).
- **Licenses.** The plan uses only commercially usable models by default. Non-commercial ones (FLUX Kontext, UltraSharp) would sit behind an explicit toggle.

## 6. Decisions (2026-11-20)

- No ComfyUI for now. The phone engine comes first; ComfyUI gets added later from Settings.
- Tailscale is the recommended remote access.
- Only commercially usable models by default.
- About 1 minute per local image is acceptable.
- The NSFW prompt filter is **on** by default, with a toggle.

## 7. Phase A results (measured on the Galaxy M31, Exynos 9611, CPU only)

Tested with stable-diffusion.cpp `master-1052-f5df5f8` (2026-11-05) and its ggml `135ce1e`, cross-built with NDK 29 for arm64. Model: `sdxs-512-tinySDdistilled_Q8_0.gguf` (683 MB, SHA-256 verified). Settings: 512×512, cfg 1, seed 42.

| Run | Threads | Sampling | Decode | Total | Peak RSS |
|---|---|---|---|---|---|
| txt2img, 1 step | 4 (big cores) | 37.6 s | 20.2 s | 58.5 s | 1.18 GB |
| **txt2img, 1 step** | **8 (all cores)** | **26.5 s** | **13.5 s** | **40.6 s** | ~1.2 GB |
| txt2img, `--diffusion-fa` | 4 | 38.2 s | 20.0 s | 59.0 s | – |
| txt2img, direct conv | 4 | 38.7 s | 23.2 s | 62.7 s | – |
| txt2img, Q4_0 requantised | 8 | 26.9 s | 14.0 s | 41.5 s, **image broken** | – |
| img2img, 2 steps, strength 0.55 ("purple aurora sky") | 8 | 56.4 s | – | 83.4 s | – |

**Go.** The criteria were ≤ 90 s and ≤ 1.6 GB. Use **Q8_0 with all cores**. Flash attention and direct convolution are already picked automatically, and Q4 gives no speedup and breaks the output. Both txt2img and img2img give good images (checked visually). The SoC was at about 55–62 °C across runs. Not yet measured: inpainting, ESRGAN upscaling, and memory with a chat model resident at the same time. The chat model will be unloaded first, because 1.2 GB plus about 1 GB for the LLM leaves little headroom on 5.5 GB.

## 8. Phase B results: in-app engine (Galaxy M31, measured through the production app)

`:engine:image-local` builds `libpb_sd.so`: stable-diffusion.cpp with its own private ggml, exporting only JNI symbols, next to llama.cpp. It contains `LocalSdProvider` (ImageEngine), catalog entries with SHA-256, presets chosen by code, a prompt filter, and DB migrations v1→v2→v3. All of these ran on the phone with existing data.

| Mode (SDXS, 512 px) | Job time | Check |
|---|---|---|
| txt2img (1 step) | 44–46 s | routed On device / CPU, 512×512 output |
| img2img (2 steps) | 87–92 s | output produced |
| inpaint (2 steps) | 88–92 s | unmasked area preserved; masked area changed (pixel test) |
| outpaint (2 steps) | 88–90 s | output produced, original size |
| cancel | shown as cancelled in < 50 ms | the uninterruptible step finishes in the background; its result is discarded |
| upscale, Real-ESRGAN x4plus | **~28 min** (66 s per tile × 25) | too slow on this phone: catalog limits it to high-tier devices; use ComfyUI |
| upscale, realesr-general-x4v3 (SRVGG) | – | **not supported** by sd.cpp (silently passes the input through) |

Bugs found by device testing and fixed:
- **Two queue drainers ran the same job twice.** Fixed with a process-wide lock and an atomic DB claim.
- **Cancel left jobs stuck in RUNNING.** The DB write ran in an already-cancelled coroutine. Cleanup writes now run in a `NonCancellable` block.
- **The system stopping a worker was recorded as a user cancel.** Such jobs are now re-queued, and on-device jobs drain in the app process instead of under JobScheduler's time window.
- **A startup race** reported "no image generator" before the registry was ready.
- **The multi-word filter regex never matched.**

Tests: 108 JVM tests and 22 device tests pass, including 6 local-image end-to-end tests.

## 8a. Phases C, D and E results (Galaxy M31, deep suite, 2026-11-20)

C, D and E are implemented. D and E meet their exit criteria. C passes its mock-server tests; the run against a real ComfyUI server is still open (see `TESTING.md`).

| Check | Result | Exit criterion |
|---|---|---|
| Planner, on device: Qwen3 0.6B Q8_0 + GBNF grammar, 50 prompts | **100 %** strictly valid; p50 28.2 s, p90 32.9 s (first 15.5 s) | ≥ 95 % ✓ |
| Planner, PC: Ollama `qwen3:4b-instruct` with `response_format`, 50 prompts | **100 %** strictly valid; p50 9.4 s, p90 11.3 s | ≥ 95 % ✓ |
| Check & refine: SDXS + SmolVLM 500M, 3 prompts, 8 constraints | first image 7/8 passed → best 8/8; 2 extra rounds in total, best never worse than first | improvement measured ✓ |
| img2img / inpaint / outpaint (deep) | 65 / 66 / 68 s | all finish; inpaint keeps unmasked area ✓ |
| Soak, 30 min sustained generation | no crash, no OOM | ✓ |

Bugs found by device testing and fixed:
- **`generate()` / `refine()` returned before the session was busy**, so `awaitIdle()` right after them saw the plan-review state and returned at once. Both now mark the session busy before launching, and ignore a second call while busy (a double-tapped Refine started two loops). Chat's workaround for this was removed.
- **The planner hid engine errors** as "returned no usable plan". Its note now carries the engine's error.
- **Stopping a refine marked the session Cancelled** although it had a finished image, which also hid the "Check & refine" button. A stopped run now keeps the best image and returns to Done; it is Cancelled only when no image exists yet.
- **Settings toggles reacted only to the small switch.** The whole row is now the toggle (bigger touch target, one switch for TalkBack).

Hand-checked on the phone: chat "draw me a boat on a lake" shows the picture inline; Images → Describe → Plan → edit the plan → Generate with check & refine (3/3 checks passed, checked with SmolVLM); the Settings refine toggle. The 0.6B planner sometimes writes odd "avoid" terms (e.g. "no sun" for a sunset); the plan card lets the user fix them before generating.

## 9. Original open questions (answered in §6)

1. **ComfyUI GPU:** which card and how much VRAM? This decides FLUX.2 klein (13 GB) vs Qwen-Image-Edit (24 GB) as the default edit model.
2. **Remote access:** Tailscale, or a reverse proxy with a token?
3. **Commercial use?** If not, FLUX Kontext and 4x-UltraSharp can be enabled.
4. **Local speed:** is a roughly 1-minute local draft on the M31 acceptable as the offline fallback?
5. **Content policy** for prompts (NSFW filter on or off)?

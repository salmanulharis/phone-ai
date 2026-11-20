# Testing

Two levels. Run **quick** after every change; run **deep** before a release or after touching engines, the planner or refine.

## Quick (about 10–15 min on a Galaxy M31)

```sh
# JVM: all modules (~1 min)
./gradlew test testDebugUnitTest

# Device: build, install, run everything except @DeepTest
./gradlew :app:assembleDebug :app:assembleDebugAndroidTest
adb install -r app/build/outputs/apk/debug/app-debug.apk
adb install -r app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
adb reverse tcp:11434 tcp:11434        # optional: Ollama on this PC for the personal-compute tests
adb shell am instrument -w -r -e notAnnotation com.techbysh.phonebuddy.DeepTest \
  com.techbysh.phonebuddy.test/androidx.test.runner.AndroidJUnitRunner
```

The pushed test models (see `README.md`, "On-device tests") live in the app's data folder, so uninstalling the app deletes them; push them again after a reinstall or the model tests are skipped.

`connectedDebugAndroidTest` uninstalls the app afterwards and deletes its downloaded models. To keep the models, install with `adb install -r` and run `am instrument` as shown above.

Quick covers:
- Security: Keystore and the encrypted DB.
- Hardware probe.
- llama.cpp: text, cancel, embeddings and vision.
- LiteRT-LM.
- Ollama streaming.
- Router end-to-end and offline blocking.
- Catalog download.
- RAG with citations.
- On-device txt2img, cancel, content filter, upscale refusal.
- A 3-prompt planner smoke test with grammar JSON.
- "/image" in chat.

## Deep (`@DeepTest`, about 60–90 min)

```sh
adb shell am instrument -w -r -e annotation com.techbysh.phonebuddy.DeepTest \
  com.techbysh.phonebuddy.test/androidx.test.runner.AndroidJUnitRunner
# soak length: add -e soakMinutes 30
```

| Test | Checks | Exit criterion |
|---|---|---|
| `SoakDeviceTest` | sustained generation | no crash or OOM |
| `LocalImageEndToEndTest.c` | img2img, inpaint (pixel diff), outpaint | all finish; inpaint keeps unmasked area |
| `PlanAndRefineTest.a` | 50 prompts, local Qwen3 0.6B with GBNF grammar | ≥ 95 % strictly valid plans; p50/p90 latency recorded |
| `PlanAndRefineTest.b` | same 50 prompts on the PC (Ollama `response_format`) | ≥ 95 % valid |
| `PlanAndRefineTest.c` | verify and refine on 3 prompts (SDXS + SmolVLM) | best ≥ first; passed checks before vs after recorded |

## Not yet tested on hardware

- **ComfyUI v2 against a real server.** Covered only by mock-server JVM tests: discovery, FLUX.2 klein and SAM 3 templates, jobs API, cancel fallback, auth header and `/free`. Run once a server is available: add it in Settings, check the server card on the Images screen, then do one txt2img, one "edit" and one text-mask inpaint.

## Results

Device tests append one JSON line per measurement to `/sdcard/Android/data/com.techbysh.phonebuddy/files/bench.jsonl`:

```sh
adb shell cat /sdcard/Android/data/com.techbysh.phonebuddy/files/bench.jsonl
```

Copy the numbers into `docs/IMAGE_PLAN.md` (results sections) when a deep run finishes.

## To do next (status 2026-11-20)

Done:
- Phases C, D and E are implemented: the ComfyUI v2 templates, the AI planner, check & refine, and "/image" in chat.
- The app is renamed to **Phone AI** and has a new icon. The build succeeds, but this build is not installed on the phone yet.
- JVM: 149 tests, 0 failures.
- Device: before the deep run was stopped, these passed on the Galaxy M31: security, hardware probe, llama.cpp, LiteRT-LM, the end-to-end tests, and on-device txt2img. A quick run (`-e notAnnotation …DeepTest`) was started and its result was not reviewed. Its measurements are in `bench.jsonl` on the phone.

Next, in this order:
1. [x] (done 2026-11-20, icon checked in the app drawer) Install the current build (new name and icon). Check the home-screen icon: size, round mask, and themed icons on Android 13+.
2. [x] (done 2026-11-20: **22/22 passed** on the M31. The on-device planner took 25–40 s per plan; the model returned mode txt2img for an image-attached request, which the code's normalisation corrects to img2img.) Run the **quick** device suite (commands above) and fix any failures. Tests not yet seen passing on the device:
   - `LocalImageEndToEndTest` d, e, f. Test f now expects the "no upscaler" refusal at submit time.
   - `PlanAndRefineTest.e_quickPlannerSmoke`
   - `PlanAndRefineTest.d_chatImageRequestShowsPictureInline`
3. [x] (done 2026-11-20; found and fixed the cancelled-refine and settings-toggle issues, see `IMAGE_PLAN.md` §8a) Try it by hand on the phone:
   - Images → "Describe it" → Plan. Edit the plan card, then Generate.
   - Turn on "Check & refine" (needs SmolVLM installed) and use the Refine button.
   - In chat, send `draw me a boat on a lake`. The picture should appear inline.
   - Settings: the new "Check & refine AI-planned images" toggle.
4. [x] (done 2026-11-20, results in `IMAGE_PLAN.md` §8a; the refine test found a race in `ImageStudio`, now fixed) Run the **deep** suite (`-e annotation …DeepTest`, needs Ollama via `adb reverse`). Record in `docs/IMAGE_PLAN.md`:
   - planner validity % (target ≥ 95 %) and p50/p90 latency, for the local model and the PC model
   - checks passed before vs after refine
5. [ ] When the ComfyUI server is ready, check it against the real server. Expect:
   - the server card shows the GPU, the VRAM and the template ✓/✗ list
   - FLUX.2 klein txt2img and "edit" work
   - text-mask inpaint works with SAM 3 (`sam3.1_multiplex_fp16.safetensors` in `models/checkpoints`)
   - cancel works while a job is running
6. [x] (done 2026-11-20, §8a) Update `docs/IMAGE_PLAN.md`: mark C, D and E done and add the measured results (the §8 style table).

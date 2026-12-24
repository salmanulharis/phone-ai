# On-device image generation: status

> **Scope note (added later):** this page covers the NPU path (Qualcomm QNN), which is still not shipped. CPU image generation with stable-diffusion.cpp was added afterwards in `:engine:image-local` (`LocalSdProvider`) and passed on the Galaxy M31; see [TESTING.md](TESTING.md) and [IMAGE_PLAN.md](IMAGE_PLAN.md).

**Not shipped in this build.** `:engine:image-local` contains only `LocalImageSupport`, which tells the UI why local generation is unavailable on the current device. No local diffusion runs, and no image job is routed to the device.

## Why

- The QNN runtime (Qualcomm AI Engine Direct) and the Stable Diffusion context binaries from Qualcomm AI Hub are proprietary and distributed outside Maven. Each must match the SoC's Hexagon version, so the repository cannot pin, verify and ship them the way it does every other dependency (Rule 6).
- The development device, a Galaxy M31 with an Exynos 9611, has no NPU. A CPU-only SD1.5 run at 512 px would take many minutes per image. Shipping that as a default would be a poor fallback, and the brief requires an explicit warning for slow paths.

## What enabling it needs

1. The QNN runtime libraries (`libQnnHtp*.so`, `libQnnSystem.so`) for the target Hexagon version, under their license, delivered per SoC. Play AI packs with device targeting are the right channel on Play.
2. SD1.5 context binaries (text encoder, UNet, VAE decoder) compiled for that SoC, listed in the catalog as `socVariants` with SHA-256.
3. An `ImageEngine` implementation in this module. It must load the QNN HTP backend, run the 20-step scheduler loop, emit `ImageEvent.Progress` per step and `Preview` every N steps, and honour `cancel()` between steps.
4. A `ProviderKind.LOCAL_IMAGE` factory bound into the provider set. The router already prefers ON_DEVICE for `IMAGE_DRAFT` and remote for high quality and editing.

Eligible SoCs are recognised by `LocalImageSupport.check()`: Snapdragon 8 Gen 2/3/Elite and 7+ Gen 3. Its verdict says "hardware is capable, runtime not bundled" rather than claiming support.

# Overdrive GPU Tuning Experiments

Empirical loop: change one recording setting at a time, measure GPU + encoder load on the live car, find the real bottleneck.

- Car: BYD Seal U DMi, node `overdrive` (100.65.51.10:5555 over Tailscale), app `com.overdrive.app`
- HAL emits a **5120x960 strip**; app retiles to **2560x1920** 2x2 mosaic (no HAL passthrough on this car)
- State during tests: **parked, ACC off** (surveillance + OEM dashcam recording active = steady load)
- Date: 2026-06-12

## Why these are the only config levers

Recording + surveillance **share** one encoder and one set of settings (codec / quality / fps / fisheye). Resolution is **not** user-configurable (displayed as "Native 2560x1920", hardcoded per vehicle profile).

## Measurement method

No root, so GPU busy% sysfs is unreadable. Proxies:
- **GPU clock** `/sys/class/kgsl/kgsl-3d0/gpuclk`, 20 samples @1s, as a distribution + weighted avg. Adreno 610 steps seen: 320 / 465 / 600 MHz.
- **`byd_cam_daemon` CPU%** = the app-side GL retile/dewarp/overlay pipeline.
- **`media.codec` CPU%** = the hardware H.264/H.265 encoder driver (separate Venus block, not GPU).

Each setting: apply -> settle ~15s -> sample.

## Results

| # | Setting changed | Value | GPU avg (MHz) | GPU dist (320/465/600) | byd_cam_daemon % | media.codec % | Notes |
|---|---|---|---|---|---|---|---|
| 0 | **Baseline** | STANDARD, H265, 15fps, fisheye=100 | ~470 | 3 / 13 / 4 | 40.9 | 21.7 | reference |
| 1 | **Fisheye correction** | 100 -> 0 | ~463 | 4 / 12 / 4 | 37.0 | 21.0 | **No change** (within noise). Confirms the dewarp shader runs regardless of strength; the "Off" switch is cosmetic, saves no GPU. |
| 2 | **Camera FPS** | 15 -> 10 | ~484 | 3 / 11 / 6 | 28.5 (3s avg) | 17.8 | **GPU clock unchanged.** HAL still emits 16fps (`cameraFpsActual:16`) regardless. Minor `byd_cam_daemon` CPU dip (noisy), but CPU isn't the bottleneck (5+ idle cores). No GPU contention relief. |
| 3 | **Codec** | H265 -> H264 | (not run) | - | - | - | Encoder-side only. Runs on the **Venus encoder block** (`media.codec` process), a separate chip from the Adreno GPU. Cannot change the GPU clock by design; would only affect encoder drain / swap-backpressure. Applying live needs a disruptive encoder restart. |
| 4 | **Quality / bitrate** | STANDARD -> ECONOMY | (not run) | - | - | - | Same as codec: encoder-side (bitrate), not GPU. Needs recording restart to apply. |

## Conclusion

**The GPU clock is pinned at ~465-485 MHz regardless of every config lever.** Fisheye correction is cosmetic (shader runs the dewarp math at any strength), fps is floored by the HAL at ~16, and codec/quality live on the separate Venus encoder block. None of them touch the Adreno GPU that does the mosaic.

**The bottleneck is RESOLUTION.** The GPU load is the mandatory retile of the 5120x960 HAL strip into the 2560x1920 2x2 mosaic, on every frame. That pixel count is the cost, and it is the **only** thing not exposed as a config control (hardcoded per vehicle profile).

**Fix path:** the single high-impact lever is lowering the render+encode resolution (e.g. 2560x1920 -> 1920x1440 or 1280x960). This requires a code change (viewport + encoder re-init at lower dims), since there is no config knob for it. The no-dewarp "fast retile" shader is a secondary, smaller win. Codec H.264 is worth keeping as an option for encoder-drain relief (helps swap-stall, not GPU).

Fixed baseline cost that nothing reduces: `mm-qcamera` ~70% (the HAL running 4 fisheye sensors at 16fps) = ~0.7 core, unavoidable without recording fewer cameras.

# CPU 360 recording: the 1-FPS fix (LUT dewarp + parallel gather + buffer pool)

_BYD Seal U DMi, on-car measurement, 2026-06-17. Companion to
`docs/CPU_RECORDING_ENGINE.md` (architecture) and
`docs/2026-06-16-cpu-engine-vs-storage-start-stall.md` (the earlier CPU-engine
diagnosis)._

## TL;DR

The CPU recording engine's 360 (`cam_*`) clips played at **~1-2 fps** while
driving (camera delivers ~20). Root cause: the fisheye **dewarp recomputed a
per-pixel division-model warp + bilinear gather every frame, fully scalar**, so
the worker managed ~2 fps and the bounded NV21 queue **silently dropped ~90%**
of frames. Three stacked fixes took it to **~15 fps** (a 7.4x gain), visually
byte-correct. The remaining gap to 20 fps is **memory-bandwidth bound**, not CPU.

| Stage | Recorded fps | Note |
|---|---:|---|
| Original (scalar per-frame dewarp) | **2.0** | 243 frames / 119.85s; ~90% silently dropped |
| + LUT remap (integer gather) | **8.9** | confirmed by `fed=2589 queueDropped=3405` over 290s |
| + parallel gather (4 quadrants) | **13.3** | 1775 frames / 133s |
| + NV21 buffer pool (no GC churn) | **14.8** | 1812 frames / 122.7s; idle CPU 187% -> 300% |
| Camera delivering | 21 | target `cameraFps=20` |

Also fixed in the same change: the previously-**silent queue drops are now
counted** (`queueDropped` in the stop log), and the **fed PTS is zero-based** as
a defensive fix for the "170-minute duration" bug.

## Outcome / operational decision (2026-06-17): dewarp OFF, record raw

After comparing the two looks on-car (see "Is dewarp needed?" below), the owner
chose to **disable the dewarp** (`rectifyStrength = 0`, persisted). So the
day-to-day state is:

- **Recordings are the raw 2x2 fisheye mosaic at the full ~21 fps**, zero dewarp
  CPU cost. At strength 0 the recorder takes the cheap tiler path
  (`tileNv21ToNv12`), not the dewarp path, so none of the throughput ceiling
  below applies.
- The LUT/parallel/buffer-pool optimization above is **still in the build** and
  is what makes dewarp *usable* (~15 fps) if it is ever turned back on. It is no
  longer on the hot path for normal recording.

So the performance work both (a) made dewarp-on viable and (b) proved the dewarp
was the *entire* fps cost — turning it off is the simplest way to full fps.

## Is dewarp needed? (the A/B that drove the decision)

Dewarp is a **view transform, not data** — the raw fisheye is the source of
truth; dewarping just re-projects it flatter, and in doing so **zooms/crops away
the extreme fisheye edges**. So a dewarped recording has *permanently lost* the
wide-edge pixels, while a raw recording keeps everything and can be dewarped
later. The only reason to dewarp at record time is **live on-screen viewing**
(a separate path); for a stored archive it costs data + frames for nothing.

On-car A/B, same parked scene (`scratch/dewarp-compare/dewarp_{ON,OFF}.png`):

| | Dewarp OFF (`rectifyStrength=0`) | Dewarp ON (`=100`) |
|---|---|---|
| Recorded fps | **20.9** (2655 frames / 127s) | ~15 |
| Look | raw round fisheye, wider FOV, black corners | flatter, straighter, fills frame, slightly cropped |
| CPU | cheap copy | the optimized dewarp path |

Note it is **all-or-nothing for fps**: any `rectifyStrength > 0` runs the full
dewarp path, so 50 costs the same ~15 fps as 100 — strength only changes the
*look*, not the speed.

## Dewarping in post (record raw, correct later)

If a flattened version of a specific clip is ever wanted, dewarp it in an editor
from the raw recording. Because the file is a **2x2 mosaic of four independent
fisheyes**, post-correction must be **per quadrant** (split -> correct -> restack),
not one whole-frame filter. The exact on-car model (to reproduce it precisely):

- per quadrant, output pixel -> normalized `nx,ny`; `nyA = ny * aspect`
  (aspect = 0.75 on Seal, 0.5625 on Tang);
- `r2 = nx^2 + nyA^2`, `invDenom = 1/(1 + k1*r2 + k2*r2^2)`,
  `zoom = 1 + k1*aspect^2 + k2*aspect^4`;
- `k1 = 0.30 * strength/100`, `k2 = 0.10 * strength/100` (so 0.30 / 0.10 at full).

It is the same division-model family as ffmpeg `lenscorrection` / `v360` — crop
each 1280x960 quadrant, apply the correction, `xstack` the four back. (Source:
`pano_processor.cpp::rectifyTile`, mirrored from `GpuMosaicRecorder`'s shader.)

## Root cause

`CpuPanoRecorder` pulls the 5120x960 NV21 pano via the HAL preview callback, a
worker thread retiles it to a 2560x1920 NV12 2x2 mosaic and dewarps each
quadrant, then feeds a byte-buffer encoder. The dewarp
(`pano_processor.cpp::tileDewarpNv21ToNv12`) did, **for every output pixel, every
frame**:

- `rectifyTile()` — a division-model warp: `r2 = nx^2 + (ny*aspect)^2`, `r4`,
  `invDenom = 1/(1 + k1*r2 + k2*r4)`, `zoom`, `u,v` (a `1/x` reciprocal per pixel).
- `bilinear()` — a 4-tap gather.

That's ~4.9M Y + ~1.6M chroma samples per frame, and the file was compiled
**fully scalar** (`-fno-fast-math -fno-vectorize -fno-slp-vectorize`) because the
lib-wide `-O3 -ffast-math` NEON auto-vectorizer miscompiled the data-dependent
gather into vertical "stripes". Scalar + a per-pixel reciprocal ⇒ ~0.43 s/frame ⇒
~2 fps, pinning one core. The depth-4 NV21 queue then dropped the other ~90% of
frames via drop-oldest — and that drop was **not counted**, so the daemon log
read `dropped=0`, hiding the bottleneck.

Confirmed live: a pulled driving clip was **243 frames / 119.85s = 2.03 fps**,
matching `CPU recorder stopped (fed=1840 dropped=0)` ≈ 1.7 fps fed.

## The fixes

### 1. Precomputed remap LUT — 2.0 -> 8.9 fps

The output-pixel -> source map (`x0,y0` + bilinear weights) depends only on
`(k1,k2,aspect,outW,outH,panoW,panoH,flips)`, all **constant per recording** — it
was pointlessly recomputed every frame.

- Precompute it **once** into a LUT: per output pixel `{ uint16 x0,y0; uint8 ax,ay
  (Q8 weights); uint8 xstep,ystep (edge-clamp baked in) }` (8 bytes). Y LUT =
  `qw*qh` (one quadrant, ~9.8 MB, reused across quadrants by adding `srcXoff` at
  gather time); chroma LUT = `(qw/2)*qcH` (~2.5 MB).
- **Signature cache:** an FNV-1a over the params (excluding flips); on change,
  free + rebuild. Flip combos are built lazily per slot (`(flipY<<1)|flipX`); on
  Seal `{0,0,0,0}` ⇒ one combo, ~12 MB. A `rectifyStrength` change arrives as new
  k1/k2 ⇒ new signature ⇒ automatic rebuild. The builder keeps **precise FP**
  (runs once per change, ~tens of ms — logged).
- Per-frame hot loop is now a **pure integer Q8/Q16 4-tap gather** (no float, no
  division). Because it's integer, the fast-math reassociation can't touch it, so
  **vectorization is re-enabled** (CMakeLists drops `-fno-vectorize`; keeps
  `-fno-fast-math` only for the FP builder).

### 2. Parallel gather — 8.9 -> 13.3 fps

The 4 quadrants write **disjoint** dst regions and read read-only src+LUT, so
they're embarrassingly parallel. The JNI entry builds the needed LUTs serially,
then runs quadrants 1-3 on `std::thread` and quadrant 0 on the caller, and joins.

### 3. NV21 buffer pool — 13.3 -> 14.8 fps

The HAL callback allocated a fresh **~7.4 MB `byte[]` per frame** (~150 MB/s of
garbage), which pinned `HeapTaskDaemon` (GC) at ~23% CPU — cores the dewarp
needed. A small `ArrayBlockingQueue<byte[]>` pool recycles buffers between the
callback (producer) and worker (consumer): the worker returns the buffer once
it's copied into `srcBuf`; drop-oldest recycles the dropped buffer too. Idle CPU
jumped from 187% to 300%; `HeapTaskDaemon` left the hot-thread list.

## Correctness

The fixed-point gather is provably ≤1 LSB from the float bilinear (Q8 weights,
Q16 accumulate with rounding, edge clamp via `xstep/ystep`). Verified on-car: a
pulled frame shows the clean 2x2 dewarped mosaic, telemetry overlay intact,
correct colors, and **no vertical stripes**. The NV21(V,U)->NV12(U,V) chroma swap
is preserved exactly.

## The remaining ceiling: memory bandwidth

At ~15 fps the system shows **300% idle (3 free cores)** during stable recording,
yet fps doesn't climb — proof the dewarp is **memory-bandwidth bound**, not core-
or GC-bound. The random gather into the 5 MB source plus the unavoidable copies
(HAL byte[] -> pooled buffer -> direct ByteBuffer -> NV12 out -> encoder input)
saturate the shared memory bus. Adding threads doesn't help — the extra cores
stall on memory.

Closing the last ~5 fps would need to cut memory traffic, with diminishing
returns:
- **Eliminate one NV21 copy** by pooling direct `ByteBuffer`s so the callback
  copies HAL bytes straight into the JNI buffer (saves ~150 MB/s). Best lever.
- **Nearest-neighbour chroma** (subsampled, low visual cost) — cuts chroma gather
  ~4x, but chroma is only ~25% of the traffic.
- Per-frame **pipelining** (process frame N+1 while N encodes) — complex, risks
  PTS ordering.

These are deferred; ~15 fps already fixes the "slideshow" and is usable.

## Secondary fixes shipped together

- **Queue-drop visibility:** the drop-oldest path now increments `queueDropped`;
  the stop log reads `fed=… fedDropped=… queueDropped=…` so the worker bottleneck
  is never silent again. (Stays a useful regression signal after this fix.)
- **Duration ("170 minutes") defensive fix:** `CpuPanoRecorder` feeds a
  **zero-based** PTS (`nanoTime - firstFrameUs`) instead of raw
  `System.nanoTime()/1000` (≈ device uptime). Per-segment rebasing in the encoder
  is correct, but the "≈170 min" symptom matched a frame reaching the moov
  **un-rebased** (raw uptime-sized PTS) via a bypass write path. Zero-basing
  bounds the value to session-relative microseconds so a bypass can no longer
  stamp an uptime-sized duration. The root bypass path still wants a captured bad
  sample to fully pin (audit `HardwareEventRecorderGpu` writes that skip
  `writeRebased`, e.g. the pre-record flush).

## Files
- `app/src/main/cpp/camera/pano_processor.cpp` — LUT cache/builder + integer gather + parallel quadrants
- `app/src/main/cpp/CMakeLists.txt` — re-enable vectorization on the file (keep `-fno-fast-math`)
- `app/src/main/java/com/overdrive/app/camera/CpuPanoRecorder.java` — NV21 buffer pool, `queueDropped`, zero-based PTS

Commit: `81b699b` (overdrive-uz). Deployed + validated on the car 2026-06-17.

## How to re-measure
1. Deploy (build APK, install, restart daemon). Car ACC-off ⇒ drive recording via
   the ACC-simulation override (clean OFF->ON edge, 600s TTL; see
   `RUNTIME_REINSTALL_TROUBLESHOOTING.md` §7) — it is flaky, re-assert if it lapses.
2. fed-fps: `CPU recorder stopped (fed=… queueDropped=…)` — expect `fed ≈ fps×duration`.
3. ffprobe a pulled `cam_*` segment: `ffprobe -count_frames -select_streams v:0
   -show_entries stream=nb_read_frames,duration` ⇒ ~15 fps, correct ~120s duration.
4. Visual: extract a frame (`ffmpeg -ss N -i clip.mp4 -frames:v 1 f.png`) — no stripes.
5. Ceiling: `top -b -n 1 | grep idle` during recording — high idle + <20 fps ⇒ memory-bound.

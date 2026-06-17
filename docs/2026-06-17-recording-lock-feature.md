# Recording Lock — protect clips from auto-delete + LOCKED filter

**Date:** 2026-06-17
**Status:** Implemented, audited, validated on-car (owner's BYD Seal U DMi).
**Commits:** `03f5e84` (feature), `72b9e41` (audit fixes).

## Outcome

A recording can now be **locked** so retention auto-cleanup never deletes it,
and a **LOCKED** filter surfaces locked clips in both recordings lists (web
gallery + native library). Manual deletion is still allowed (with a stronger
confirmation); only automatic retention is blocked.

Validated on the real car: the production `StorageManager` retention engine
skipped a locked clip and deleted an unlocked one during a live cleanup sweep
(evidence below).

## Problem

Nothing protected a clip from retention. Both reapers
(`StorageManager.ensureSpace` and `HardwareEventRecorderGpu.cleanupOldSegments`)
delete **oldest-first by `lastModified()`** with no exceptions, and there was no
lock / pinned / favorite concept anywhere. A clip the owner cared about (a crash,
an incident) would silently age out once storage hit the ~16 GB retention cap.

## Design — hybrid marker + DB mirror

The recordings list is served from the H2 `RecordingsIndex` (the documented
single source of truth — `RecordingsIndex.java:76-80`), **not** a directory scan.
That shaped the design and ruled out the two naive options:

| Option | Verdict |
|---|---|
| Rename to `<name>.locked` | ❌ breaks everything: `filename` is the index PK and the `/video/<name>` + `/thumb/<name>` URLs key off it. A rename orphans the row, 404s playback + thumbnails, and the inotify watcher treats it as delete+create. |
| `.lock` sidecar only | ⚠️ invisible to DB-backed list/filter queries. |
| DB `locked` column only | ⚠️ lost if the index is ever rebuilt/corrupted — unacceptable for a "never delete" guarantee. |

**Chosen: hybrid.** A zero-byte marker `<name>.mp4.lock` next to the `.mp4` is
the **durable source of truth**, mirrored into a `locked` BOOLEAN column on the
index for fast filtering.

- The reapers check the marker with a pure `File.exists()` — so the guarantee
  holds **even if the H2 index is down or wiped**.
- Works for every type, including OEM `dvr_*` clips that carry no `.json` sidecar.
- The marker lives in the recordings/surveillance/proximity dir, never the H2
  dir, so it cannot collide with H2's own `*.lock.db`.

### The critical correctness rule

`upsert` is a full-row `MERGE` (`RecordingsIndex.java:323-360`) run on every
sidecar/geo update. If `locked` were written independently, a later geo-update
upsert would clobber it back to false. So **`parse()` re-derives `row.locked`
from the marker on every upsert** (`RecordingsIndex.parse()`), making the marker
authoritative and the column self-consistent.

## Implementation

| Layer | Change |
|---|---|
| Helper | `storage/RecordingLockMarker.java` — `markerFor` / `isLocked` / `lock` / `unlock` |
| Index | `RecordingsIndex`: `locked` column, additive `ALTER TABLE ... ADD COLUMN IF NOT EXISTS` (schema **v2**), `parse()` reads marker, `setLocked()`, `locked` filter in `buildWhere`, `locked` in list JSON |
| Reapers | `StorageManager.ensureSpace` + `HardwareEventRecorderGpu.cleanupOldSegments` skip when the marker exists; marker dropped when a clip is legitimately deleted (no stale-marker inheritance) |
| API | `POST /api/recordings/<name>/lock` and `/unlock`; `?locked=true` list param; marker removed in delete / batch-delete |
| Web UI | LOCKED tab (`events.html`), per-item lock toggle + badge, locked-aware delete confirm, i18n + CSS (`events.js`) |
| Native UI | `RecordingFile.locked`, adapter lock button + `ic_lock`/`ic_lock_open`, "Locked only" filter chip, stronger delete dialog, FS-fallback marker read |
| Test | `RecordingLockMarkerTest` (9 tests) |

### Setter endpoints

```
POST /api/recordings/<filename>/lock     -> {"success":true,"locked":true}
POST /api/recordings/<filename>/unlock   -> {"success":true,"locked":false}
GET  /api/recordings?locked=true         -> only locked clips
```

The lock API mirrors the column **only when the marker op succeeds**, so the DB
can never claim a lock state the on-disk truth lacks.

## Audit (Codex sub-agent) + fixes — `72b9e41`

Cleared: the `MERGE` positional ordinal-26 binding (reproduced on H2 2.2.224 —
`ALTER`-added columns land last), the `/lock|unlock` route parsing + ordering,
the DiffUtil rebind, the OkHttp empty body, and the `Filter` query plumbing.

Fixed:

1. **Web** — `loadPlaceChips()` sent `type=locked` on the LOCKED tab, scoping
   the place-chip endpoint to a non-existent type. Now sends `locked=true`.
2. **API** — `setRecordingLock()` mirrored to the DB column even when the marker
   op failed. Now mirrors only on success.
3. **Native** — the direct-FS delete fallback left the marker behind; now swept
   in `cleanupLocalSidecars`.
4. **Surveillance** — `cleanupOldSegments` now drops the marker after a
   successful delete (belt-and-braces).

Deliberately not changed (with rationale):

- **`reconcile()` doesn't re-derive `locked` on existing rows.** Theoretical:
  the API is the only marker writer and fix #2 keeps column+marker consistent;
  adding a per-row `exists()` would reintroduce the FUSE-stall cost that pass was
  written to avoid.
- **No cross-thread lock between the reaper and `/lock`.** The TOCTOU window is
  the few microseconds between `isLocked()` and `file.delete()` in the reaper
  loop, on a single-user car; the marker guarantee already holds for any clip
  locked before it becomes the oldest deletion candidate.

## On-car validation

**API round-trip** (non-destructive): lock → marker appears on disk +
`?locked=true` returns the clip + row shows `locked:true`; unlock removes the
marker, drops it from the filter, and reports `locked:false`. A bad filename
returns `{"success":false,"Recording not found"}` (no crash). Schema migrated on
a live **343-row v1** database to v2 without a wipe.

**Retention engine** (the real proof): two year-2000 dummy clips were planted as
the absolute oldest files; the older one (A) was locked. With the car actively
recording near the storage cap, the production cleanup fired on its own:

```
17:23:32  POST .../cam_20000101_000000.mp4/lock                              (A, mtime 00:00, OLDEST)
17:31:49  StorageManager: Deleted old file: .../cam_20000101_000100.mp4 (2.1 MB)   (B, mtime 00:01, unlocked)
```

The reaper deletes oldest-first, so A (older) should have died first. Instead it
**skipped locked A and deleted unlocked B**, and A remained on disk. That
ordering is impossible unless the lock guard fired. (Test artifacts cleaned up
afterward.)

## Files

- `app/src/main/java/com/overdrive/app/storage/RecordingLockMarker.java`
- `app/src/main/java/com/overdrive/app/server/RecordingsIndex.java`
- `app/src/main/java/com/overdrive/app/server/RecordingsApiHandler.java`
- `app/src/main/java/com/overdrive/app/storage/StorageManager.java`
- `app/src/main/java/com/overdrive/app/surveillance/HardwareEventRecorderGpu.java`
- `app/src/main/assets/web/local/events.html`, `app/src/main/assets/web/shared/events.js`
- `app/src/main/java/com/overdrive/app/ui/{model/RecordingFile.kt, adapter/RecordingAdapter.kt, fragment/RecordingLibraryFragment.kt, util/RecordingsApiClient.kt, util/RecordingScanner.kt}`
- `app/src/main/res/drawable/ic_lock.xml`, `ic_lock_open.xml`, layout + strings
- `app/src/test/java/com/overdrive/app/storage/RecordingLockMarkerTest.java`

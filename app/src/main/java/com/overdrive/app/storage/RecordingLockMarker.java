package com.overdrive.app.storage;

import android.util.Log;

import java.io.File;
import java.io.IOException;

/**
 * RecordingLockMarker - the durable, on-disk source of truth for "locked"
 * recordings.
 *
 * <p>A locked recording is one the user has pinned so retention auto-cleanup
 * never deletes it. The lock is represented by a zero-byte sibling marker
 * named {@code <videoFilename>.lock} living in the SAME directory as the
 * {@code .mp4} (e.g. {@code cam_20260617_055530.mp4.lock}).
 *
 * <p>Why a marker file and not just a DB column:
 * <ul>
 *   <li><b>Durable.</b> It survives an H2 {@code RecordingsIndex} rebuild or
 *       corruption. The retention reapers ({@code StorageManager.ensureSpace},
 *       {@code HardwareEventRecorderGpu.cleanupOldSegments}) check it with a
 *       pure {@link File#exists()} call, so the "never delete" guarantee holds
 *       even if the index is down.</li>
 *   <li><b>Universal.</b> Works for every recording type including OEM
 *       {@code dvr_} clips that may carry no {@code .json} sidecar.</li>
 * </ul>
 *
 * <p>The H2 index mirrors this into a {@code locked} column purely for fast
 * filtering and the list JSON; {@code RecordingsIndex.parse()} re-derives the
 * column from this marker on every upsert/reconcile, so the marker is always
 * authoritative and the column self-heals.
 *
 * <p>The marker lives in the recordings/surveillance/proximity dirs, never the
 * H2 data dir, so it cannot collide with H2's own {@code *.lock.db} file.
 */
public final class RecordingLockMarker {

    private static final String TAG = "RecordingLockMarker";

    /** Suffix appended to the full video filename to form the marker name. */
    public static final String SUFFIX = ".lock";

    private RecordingLockMarker() {}

    /**
     * The marker {@link File} for a given video file, resolved relative to the
     * video's own parent dir (so SD/USB mirror copies each carry their own
     * marker beside them). Returns null for a null input.
     */
    public static File markerFor(File mp4) {
        if (mp4 == null) return null;
        File parent = mp4.getParentFile();
        return new File(parent, mp4.getName() + SUFFIX);
    }

    /** True when {@code mp4} has a lock marker beside it. */
    public static boolean isLocked(File mp4) {
        File marker = markerFor(mp4);
        return marker != null && marker.exists();
    }

    /**
     * Create the lock marker (idempotent). Returns true when the marker exists
     * after the call.
     */
    public static boolean lock(File mp4) {
        File marker = markerFor(mp4);
        if (marker == null) return false;
        if (marker.exists()) return true;
        try {
            return marker.createNewFile() || marker.exists();
        } catch (IOException e) {
            Log.w(TAG, "lock() failed for " + mp4 + ": " + e.getMessage());
            return marker.exists();
        }
    }

    /**
     * Delete the lock marker (idempotent). Returns true when no marker remains
     * after the call.
     */
    public static boolean unlock(File mp4) {
        File marker = markerFor(mp4);
        if (marker == null) return false;
        if (!marker.exists()) return true;
        boolean deleted = marker.delete();
        if (!deleted && marker.exists()) {
            Log.w(TAG, "unlock() could not delete marker for " + mp4);
        }
        return !marker.exists();
    }
}

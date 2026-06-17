package com.overdrive.app.storage;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.File;

import org.junit.Test;

/**
 * Unit tests for {@link RecordingLockMarker} — the durable, on-disk source of
 * truth for "locked" recordings that the retention reapers check.
 *
 * <p>These cover the marker contract the reapers depend on:
 * {@code StorageManager.ensureSpace} and
 * {@code HardwareEventRecorderGpu.cleanupOldSegments} both skip a clip when
 * {@link RecordingLockMarker#isLocked(File)} is true, so the path math and the
 * create/delete idempotency must be exact. Pure file ops — no Android
 * framework, so the happy paths never touch {@code android.util.Log}.
 */
public class RecordingLockMarkerTest {

    private static File freshMp4() throws Exception {
        File dir = new File(System.getProperty("java.io.tmpdir"),
                "od-lockmarker-test-" + System.nanoTime());
        assertTrue("temp dir must be creatable", dir.mkdirs());
        dir.deleteOnExit();
        File mp4 = new File(dir, "cam_20260617_055530.mp4");
        assertTrue("temp mp4 must be creatable", mp4.createNewFile());
        mp4.deleteOnExit();
        return mp4;
    }

    @Test
    public void markerFor_appendsSuffixInSameDir() throws Exception {
        File mp4 = freshMp4();
        File marker = RecordingLockMarker.markerFor(mp4);
        assertEquals("cam_20260617_055530.mp4.lock", marker.getName());
        assertEquals("marker must live beside the mp4",
                mp4.getParentFile(), marker.getParentFile());
    }

    @Test
    public void markerFor_nullInput_returnsNull() {
        assertNull(RecordingLockMarker.markerFor(null));
    }

    @Test
    public void unlockedClip_isNotLocked() throws Exception {
        File mp4 = freshMp4();
        assertFalse("a clip with no marker must read unlocked",
                RecordingLockMarker.isLocked(mp4));
    }

    @Test
    public void lock_createsMarker_andIsLockedReportsTrue() throws Exception {
        File mp4 = freshMp4();
        assertTrue("lock() must report success", RecordingLockMarker.lock(mp4));
        assertTrue("marker file must exist after lock",
                RecordingLockMarker.markerFor(mp4).exists());
        assertTrue("isLocked must be true after lock",
                RecordingLockMarker.isLocked(mp4));
    }

    @Test
    public void lock_isIdempotent() throws Exception {
        File mp4 = freshMp4();
        assertTrue(RecordingLockMarker.lock(mp4));
        assertTrue("locking an already-locked clip must still succeed",
                RecordingLockMarker.lock(mp4));
        assertTrue(RecordingLockMarker.isLocked(mp4));
    }

    @Test
    public void unlock_removesMarker() throws Exception {
        File mp4 = freshMp4();
        RecordingLockMarker.lock(mp4);
        assertTrue("unlock() must report success",
                RecordingLockMarker.unlock(mp4));
        assertFalse("marker must be gone after unlock",
                RecordingLockMarker.markerFor(mp4).exists());
        assertFalse("isLocked must be false after unlock",
                RecordingLockMarker.isLocked(mp4));
    }

    @Test
    public void unlock_isIdempotent_onUnlockedClip() throws Exception {
        File mp4 = freshMp4();
        assertTrue("unlocking a never-locked clip must succeed (no-op)",
                RecordingLockMarker.unlock(mp4));
        assertFalse(RecordingLockMarker.isLocked(mp4));
    }

    @Test
    public void lockThenUnlockThenRelock_roundTrips() throws Exception {
        File mp4 = freshMp4();
        RecordingLockMarker.lock(mp4);
        RecordingLockMarker.unlock(mp4);
        assertFalse(RecordingLockMarker.isLocked(mp4));
        assertTrue("must be able to re-lock after an unlock",
                RecordingLockMarker.lock(mp4));
        assertTrue(RecordingLockMarker.isLocked(mp4));
    }

    @Test
    public void marker_isDistinctPerSiblingClip() throws Exception {
        File mp4 = freshMp4();
        File sibling = new File(mp4.getParentFile(), "cam_20260617_060000.mp4");
        assertTrue(sibling.createNewFile());
        sibling.deleteOnExit();
        RecordingLockMarker.lock(mp4);
        assertTrue("locked clip reads locked", RecordingLockMarker.isLocked(mp4));
        assertFalse("an unlocked sibling must not inherit the lock",
                RecordingLockMarker.isLocked(sibling));
    }
}

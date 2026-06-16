package com.overdrive.app.daemon;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.File;

import org.junit.Test;

/**
 * Regression test for the daemon duplicate-prevention contract.
 *
 * <p>{@code SentryDaemon} (and, by the same mechanism, {@code CameraDaemon} /
 * {@code AccSentryDaemon}) rely on {@link DaemonSingletonLock} so that boot,
 * health-check, UI, and ACC-cycle launch races cannot stack a second live
 * daemon. These tests pin that behaviour: exclusive acquisition, rejection of a
 * concurrent acquirer, cleanup on release, and re-acquire after release.
 */
public class DaemonSingletonLockTest {

    private static String tmpLockPath() {
        File f = new File(System.getProperty("java.io.tmpdir"),
                "od-singleton-test-" + System.nanoTime() + ".lock");
        f.deleteOnExit();
        return f.getAbsolutePath();
    }

    @Test
    public void acquire_freshPath_obtainsLockAndStampsOwner() throws Exception {
        String path = tmpLockPath();
        DaemonSingletonLock lock = DaemonSingletonLock.acquire(path, 4242);
        try {
            assertNotNull("first acquire on a fresh path must succeed", lock);
            File f = new File(path);
            assertTrue("lock file should exist while held", f.exists());
            // Owner PID is stamped into the file; assert via metadata length so
            // the check does not read the OS-locked region (Windows-safe).
            assertTrue("owner pid should be written to the lock file", f.length() > 0);
        } finally {
            if (lock != null) lock.release();
        }
    }

    @Test
    public void acquire_whileHeld_secondCallerIsRejected() throws Exception {
        String path = tmpLockPath();
        DaemonSingletonLock first = DaemonSingletonLock.acquire(path, 1);
        assertNotNull(first);
        try {
            DaemonSingletonLock second = DaemonSingletonLock.acquire(path, 2);
            assertNull("a second acquire while the lock is held must return null", second);
        } finally {
            first.release();
        }
    }

    @Test
    public void release_deletesLockFile_andAllowsReacquire() throws Exception {
        String path = tmpLockPath();
        DaemonSingletonLock first = DaemonSingletonLock.acquire(path, 100);
        assertNotNull(first);
        first.release();
        assertFalse("release must delete the lock file", new File(path).exists());

        DaemonSingletonLock again = DaemonSingletonLock.acquire(path, 200);
        try {
            assertNotNull("after release the path must be re-acquirable", again);
        } finally {
            if (again != null) again.release();
        }
    }

    @Test
    public void release_isIdempotent() throws Exception {
        String path = tmpLockPath();
        DaemonSingletonLock lock = DaemonSingletonLock.acquire(path, 7);
        assertNotNull(lock);
        lock.release();
        // A second release must not throw and must leave the file removed.
        lock.release();
        assertFalse(new File(path).exists());
    }
}

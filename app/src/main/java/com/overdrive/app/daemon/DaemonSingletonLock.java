package com.overdrive.app.daemon;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;

/**
 * Process-wide singleton guard backed by an exclusive file lock.
 *
 * <p>Mirrors the acquire/release semantics already used by {@code CameraDaemon}
 * and {@code AccSentryDaemon}: open the lock path {@code "rw"}, take an
 * exclusive {@link FileChannel} lock, stamp the owner PID, and on release drop
 * the lock + delete the file.
 *
 * <p>This is intentionally pure JVM (no {@code android.*}) so the
 * duplicate-prevention contract is unit-testable off-device. A second
 * {@link #acquire} on the same path while a handle is held returns {@code null},
 * whether the contender is another process ({@code tryLock() == null}) or the
 * same JVM ({@link OverlappingFileLockException}).
 */
final class DaemonSingletonLock {
    private final File file;
    private RandomAccessFile handle;
    private FileLock lock;

    private DaemonSingletonLock(File file, RandomAccessFile handle, FileLock lock) {
        this.file = file;
        this.handle = handle;
        this.lock = lock;
    }

    /**
     * Try to become the single owner of {@code path}.
     *
     * @return a live handle on success, or {@code null} if another owner already
     *     holds the lock. The contended case never throws; only genuine IO
     *     faults propagate.
     */
    static DaemonSingletonLock acquire(String path, long ownerPid) throws IOException {
        File file = new File(path);
        RandomAccessFile handle = new RandomAccessFile(file, "rw");
        FileLock lock;
        try {
            lock = handle.getChannel().tryLock();
        } catch (OverlappingFileLockException e) {
            // Already held within this JVM.
            closeQuietly(handle);
            return null;
        }
        if (lock == null) {
            // Already held by another process.
            closeQuietly(handle);
            return null;
        }
        try {
            handle.setLength(0);
            handle.writeBytes(String.valueOf(ownerPid));
        } catch (IOException e) {
            // PID stamping failed after the lock was taken — unwind the partial
            // acquire (drop the lock + close the handle) before propagating so
            // we don't leak the FileLock/RandomAccessFile.
            try { lock.release(); } catch (Exception ignored) { /* best effort */ }
            closeQuietly(handle);
            throw e;
        }
        return new DaemonSingletonLock(file, handle, lock);
    }

    /** Release the lock, close the handle, and delete the lock file. Idempotent. */
    void release() {
        try {
            if (lock != null) {
                lock.release();
                lock = null;
            }
        } catch (Exception ignored) {
            // best effort
        }
        closeQuietly(handle);
        handle = null;
        try {
            file.delete();
        } catch (Exception ignored) {
            // best effort
        }
    }

    private static void closeQuietly(RandomAccessFile f) {
        if (f == null) return;
        try {
            f.close();
        } catch (Exception ignored) {
            // best effort
        }
    }
}

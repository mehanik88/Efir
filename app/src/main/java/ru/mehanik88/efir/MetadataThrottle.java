package ru.mehanik88.efir;

import java.io.InterruptedIOException;
import java.util.concurrent.Semaphore;

final class MetadataThrottle {
    private final Semaphore access = new Semaphore(1, true);
    private final long interval;
    private volatile long blockedUntil;
    private long nextRequest;

    MetadataThrottle(long interval) { this.interval = interval; }

    long blockedUntil() { return blockedUntil; }

    // Only the worker holding the permit may change the next request time.
    void acquire() throws InterruptedIOException {
        boolean acquired = false;
        try {
            access.acquire();
            acquired = true;
            long now = System.currentTimeMillis();
            if (blockedUntil <= now && nextRequest > now) Thread.sleep(nextRequest - now);
        } catch (InterruptedException interrupted) {
            if (acquired) access.release();
            Thread.currentThread().interrupt();
            throw new InterruptedIOException("Metadata lookup interrupted");
        }
    }

    void blockUntil(long until) { blockedUntil = Math.max(blockedUntil, until); }

    void release() {
        nextRequest = System.currentTimeMillis() + interval;
        access.release();
    }
}

package com.yourcompany.couchbase;

import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.LongSupplier;

/**
 * Shares expensive resources between operation executions, keyed by connection settings.
 *
 * <p>A resource stays open while it is idle and is reused by the next acquire with the same key.
 * It is closed only when it has been idle longer than the idle timeout and no operation holds it.
 * Idle resources are checked on each acquire, so a pool that sees no traffic keeps its last
 * resources open until traffic returns.
 *
 * <p>Thread-safe. Opening and closing happen while the pool's lock is held, so a slow open delays
 * other callers of the same pool.
 *
 * @param <T> the pooled resource type
 */
final class ResourcePool<T> {

    private static final class Slot<T> {
        private final T _resource;
        private int _inUse;
        private long _lastUsedMillis;

        Slot(T resource, long now) {
            _resource = resource;
            _lastUsedMillis = now;
        }
    }

    private final Map<String, Slot<T>> _slots = new HashMap<>();
    private final Consumer<T> _closer;
    private final LongSupplier _clock;
    private final long _idleMillis;

    /**
     * @param closer     closes one resource; exceptions are swallowed so one bad close cannot break the pool
     * @param clock      current time in milliseconds
     * @param idleMillis how long an unused resource may stay open
     */
    ResourcePool(Consumer<T> closer, LongSupplier clock, long idleMillis) {
        _closer = closer;
        _clock = clock;
        _idleMillis = idleMillis;
    }

    /**
     * Returns the resource for {@code key}, opening it with {@code factory} if none is pooled.
     * The caller must pass the result to {@link #release} when finished.
     */
    synchronized T acquire(String key, Function<String, T> factory) {
        long now = _clock.getAsLong();
        evictIdle(now);
        Slot<T> slot = _slots.get(key);
        if (slot == null) {
            slot = new Slot<>(factory.apply(key), now);
            _slots.put(key, slot);
        }
        slot._inUse++;
        slot._lastUsedMillis = now;
        return slot._resource;
    }

    /** Marks a previously acquired resource as no longer in use. Unknown resources are ignored. */
    synchronized void release(String key, T resource) {
        Slot<T> slot = _slots.get(key);
        if (slot == null || slot._resource != resource || slot._inUse == 0) {
            return;
        }
        slot._inUse--;
        slot._lastUsedMillis = _clock.getAsLong();
    }

    /** Number of resources currently pooled. Intended for tests. */
    synchronized int size() {
        return _slots.size();
    }

    /** Number of acquisitions not yet released for {@code key}. Intended for tests. */
    synchronized int inUse(String key) {
        Slot<T> slot = _slots.get(key);
        return slot == null ? 0 : slot._inUse;
    }

    private void evictIdle(long now) {
        Iterator<Map.Entry<String, Slot<T>>> entries = _slots.entrySet().iterator();
        while (entries.hasNext()) {
            Slot<T> slot = entries.next().getValue();
            if (slot._inUse == 0 && now - slot._lastUsedMillis > _idleMillis) {
                entries.remove();
                closeQuietly(slot._resource);
            }
        }
    }

    private void closeQuietly(T resource) {
        try {
            _closer.accept(resource);
        } catch (RuntimeException ignored) {
            // The closer logs its own failures; an idle resource that fails to close is simply dropped.
        }
    }
}

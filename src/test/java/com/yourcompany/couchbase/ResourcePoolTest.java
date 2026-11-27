package com.yourcompany.couchbase;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.fail;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.LongSupplier;

import org.junit.Test;

public class ResourcePoolTest {

    private static final long IDLE = 1000L;

    /** Clock the test moves forward by hand. */
    private static final class ManualClock implements LongSupplier {
        private long _now;

        @Override
        public long getAsLong() {
            return _now;
        }

        void advance(long millis) {
            _now += millis;
        }
    }

    private final ManualClock _clock = new ManualClock();
    private final List<String> _closed = new ArrayList<>();
    private final AtomicInteger _opened = new AtomicInteger();

    private ResourcePool<String> newPool() {
        return new ResourcePool<>(_closed::add, _clock, IDLE);
    }

    private String open(String key) {
        return key + "#" + _opened.incrementAndGet();
    }

    @Test
    public void reusesResourceForSameKeyWhileReleased() {
        ResourcePool<String> pool = newPool();

        String first = pool.acquire("a", this::open);
        pool.release("a", first);
        String second = pool.acquire("a", this::open);

        assertSame(first, second);
        assertEquals(1, _opened.get());
    }

    @Test
    public void keepsSeparateResourcesPerKey() {
        ResourcePool<String> pool = newPool();

        String a = pool.acquire("a", this::open);
        String b = pool.acquire("b", this::open);

        assertNotSame(a, b);
        assertEquals(2, pool.size());
    }

    @Test
    public void tracksUsageCountPerKey() {
        ResourcePool<String> pool = newPool();

        String first = pool.acquire("a", this::open);
        String second = pool.acquire("a", this::open);
        assertSame(first, second);
        assertEquals(2, pool.inUse("a"));

        pool.release("a", first);
        assertEquals(1, pool.inUse("a"));
    }

    @Test
    public void closesIdleResourceAfterTimeout() {
        ResourcePool<String> pool = newPool();
        String resource = pool.acquire("a", this::open);
        pool.release("a", resource);

        _clock.advance(IDLE + 1);
        pool.acquire("b", this::open);

        assertEquals(1, _closed.size());
        assertEquals(resource, _closed.get(0));
        assertEquals(1, pool.size());
    }

    @Test
    public void keepsResourceThatIsStillInUse() {
        ResourcePool<String> pool = newPool();
        pool.acquire("a", this::open);

        _clock.advance(IDLE * 10);
        pool.acquire("b", this::open);

        assertEquals(0, _closed.size());
        assertEquals(2, pool.size());
    }

    @Test
    public void keepsResourceUsedWithinTimeout() {
        ResourcePool<String> pool = newPool();
        String resource = pool.acquire("a", this::open);
        pool.release("a", resource);

        _clock.advance(IDLE);
        pool.acquire("b", this::open);

        assertEquals(0, _closed.size());
    }

    @Test
    public void ignoresReleaseOfUnknownResource() {
        ResourcePool<String> pool = newPool();
        String resource = pool.acquire("a", this::open);

        pool.release("a", "not-the-pooled-object");
        pool.release("missing", resource);

        assertEquals(1, pool.inUse("a"));
    }

    @Test
    public void failedOpenStoresNothing() {
        ResourcePool<String> pool = newPool();

        try {
            pool.acquire("a", key -> {
                throw new IllegalStateException("cannot connect");
            });
            fail("expected the factory failure to propagate");
        } catch (IllegalStateException expected) {
            assertEquals("cannot connect", expected.getMessage());
        }

        assertEquals(0, pool.size());
    }

    @Test
    public void closeFailureDoesNotBreakPool() {
        ResourcePool<String> pool = new ResourcePool<>(r -> {
            throw new IllegalStateException("close failed");
        }, _clock, IDLE);
        String resource = pool.acquire("a", this::open);
        pool.release("a", resource);

        _clock.advance(IDLE + 1);
        String next = pool.acquire("b", this::open);

        assertEquals("b#2", next);
        assertEquals(1, pool.size());
    }
}

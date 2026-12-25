package com.deepseek.demo.store;

import org.junit.jupiter.api.Test;

import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class LocalCacheTest {

    @Test
    void shouldEvictWhenCapacityExceeded() {
        LocalCache<String, Integer> cache = new LocalCache<>(2, 1, TimeUnit.MINUTES);
        try {
            cache.put("a", 1);
            cache.put("b", 2);
            cache.put("c", 3);
            assertEquals(2, cache.size());
        } finally {
            cache.destroy();
        }
    }

    @Test
    void shouldExpireEntriesAfterTtl() throws InterruptedException {
        LocalCache<String, Integer> cache = new LocalCache<>(2, 20, TimeUnit.MILLISECONDS);
        try {
            cache.put("a", 1);
            Thread.sleep(50);
            assertNull(cache.get("a"));
            assertEquals(0, cache.size());
        } finally {
            cache.destroy();
        }
    }
}

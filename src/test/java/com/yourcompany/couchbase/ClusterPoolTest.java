package com.yourcompany.couchbase;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;

import org.junit.Test;

public class ClusterPoolTest {

    private static final String URL = "couchbases://cb.example.com";

    @Test
    public void sameSettingsGiveSameKey() {
        assertEquals(ClusterPool.keyFor(URL, "alice", "secret"), ClusterPool.keyFor(URL, "alice", "secret"));
    }

    @Test
    public void changedPasswordGivesNewKey() {
        assertNotEquals(ClusterPool.keyFor(URL, "alice", "secret"), ClusterPool.keyFor(URL, "alice", "other"));
    }

    @Test
    public void changedUserOrHostGivesNewKey() {
        String base = ClusterPool.keyFor(URL, "alice", "secret");
        assertNotEquals(base, ClusterPool.keyFor(URL, "bob", "secret"));
        assertNotEquals(base, ClusterPool.keyFor("couchbases://other.example.com", "alice", "secret"));
    }

    @Test
    public void keyDoesNotContainThePassword() {
        String key = ClusterPool.keyFor(URL, "alice", "super-secret-value");
        assertFalse(key.contains("super-secret-value"));
        assertEquals(64, key.length());
    }

    @Test
    public void lengthPrefixPreventsAmbiguousConcatenation() {
        // Without length prefixes these two would concatenate to the same text.
        assertNotEquals(ClusterPool.keyFor("ab", "c", "d"), ClusterPool.keyFor("a", "bc", "d"));
    }
}

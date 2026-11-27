package com.yourcompany.couchbase;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.fail;

import org.junit.Test;

import com.boomi.connector.api.ConnectorException;
import com.couchbase.client.core.msg.kv.DurabilityLevel;
import com.couchbase.client.java.json.JsonObject;
import com.couchbase.client.java.kv.MutateInSpec;

public class WriteOptionsTest {

    @Test
    public void blankDurabilityDefaultsToMajority() {
        assertEquals(DurabilityLevel.MAJORITY, WriteOptions.durabilityFrom(null));
        assertEquals(DurabilityLevel.MAJORITY, WriteOptions.durabilityFrom("  "));
    }

    @Test
    public void durabilityValuesMapToCouchbaseLevels() {
        assertEquals(DurabilityLevel.NONE, WriteOptions.durabilityFrom("none"));
        assertEquals(DurabilityLevel.MAJORITY, WriteOptions.durabilityFrom("majority"));
        assertEquals(DurabilityLevel.MAJORITY_AND_PERSIST_TO_ACTIVE, WriteOptions.durabilityFrom("majorityAndPersist"));
        assertEquals(DurabilityLevel.PERSIST_TO_MAJORITY, WriteOptions.durabilityFrom("persistToMajority"));
    }

    @Test
    public void unknownDurabilityIsRejected() {
        try {
            WriteOptions.durabilityFrom("forever");
            fail("expected ConnectorException");
        } catch (ConnectorException e) {
            assertEquals(true, e.getMessage().contains("forever"));
        }
    }

    @Test
    public void casParsesWholeNumbers() {
        assertEquals(1234567890123L, WriteOptions.casFrom(" 1234567890123 "));
    }

    @Test
    public void casRejectsBlankAndNonNumeric() {
        assertRejectedCas(null);
        assertRejectedCas("");
        assertRejectedCas("abc");
    }

    @Test
    public void partialSpecsCreateOneUpsertPerTopLevelField() {
        JsonObject document = JsonObject.create().put("name", "Air").put("country", "US").put("id", 7);
        assertEquals(3, WriteOptions.partialSpecs(document).size());
    }

    @Test
    public void partialSpecsRejectAnEmptyDocument() {
        try {
            WriteOptions.partialSpecs(JsonObject.create());
            fail("expected ConnectorException");
        } catch (ConnectorException e) {
            assertEquals(true, e.getMessage().contains("at least one field"));
        }
    }

    @Test
    public void kvTimeoutDefaultsToTenSeconds() {
        assertEquals(10, WriteOptions.kvTimeoutFrom(null));
        assertEquals(10, WriteOptions.kvTimeoutFrom(" "));
        assertEquals(25, WriteOptions.kvTimeoutFrom("25"));
    }

    @Test
    public void kvTimeoutRejectsZeroNegativeAndText() {
        assertRejectedSeconds("0");
        assertRejectedSeconds("-5");
        assertRejectedSeconds("soon");
    }

    @Test
    public void transactionTimeoutDefaultsToTwoMinutes() {
        assertEquals(120, WriteOptions.transactionTimeoutFrom(""));
        assertEquals(60, WriteOptions.transactionTimeoutFrom("60"));
    }

    @Test
    public void transactionDurabilityFollowsWriteDurability() {
        assertEquals(com.couchbase.transactions.TransactionDurabilityLevel.NONE,
                WriteOptions.transactionDurabilityFrom(DurabilityLevel.NONE));
        assertEquals(com.couchbase.transactions.TransactionDurabilityLevel.PERSIST_TO_MAJORITY,
                WriteOptions.transactionDurabilityFrom(DurabilityLevel.PERSIST_TO_MAJORITY));
    }

    @Test
    public void secondOccurrenceOfAKeyIsADuplicate() {
        java.util.Set<String> seen = new java.util.HashSet<>();
        assertEquals(false, WriteOptions.isDuplicate(seen, "airline_1"));
        assertEquals(true, WriteOptions.isDuplicate(seen, "airline_1"));
        assertEquals(false, WriteOptions.isDuplicate(seen, "airline_2"));
    }

    @Test
    public void poolKeyChangesWithKvTimeout() {
        String url = "couchbases://example.com";
        assertEquals(false, ClusterPool.keyFor(url, "alice", "secret", 10)
                .equals(ClusterPool.keyFor(url, "alice", "secret", 30)));
    }

    private static void assertRejectedSeconds(String text) {
        try {
            WriteOptions.kvTimeoutFrom(text);
            fail("expected ConnectorException for: " + text);
        } catch (ConnectorException e) {
            assertEquals(true, e.getMessage().contains("KV Timeout"));
        }
    }

    private static void assertRejectedCas(String text) {
        try {
            WriteOptions.casFrom(text);
            fail("expected ConnectorException for: " + text);
        } catch (ConnectorException e) {
            assertEquals(true, e.getMessage() != null);
        }
    }
}

package com.couchbase.boomi.connector;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/** Infer Mutation change types map to their own writes: INSERT is an insert, REPLACE a replace. No cluster needed. */
class MutationKindTest {

    @Test
    void insertIsAnInsertNotAnUpsert() {
        assertEquals(MutationKind.CREATE, MutationKind.fromChangeType("INSERT"));
    }

    @Test
    void replaceIsAReplaceNotAnUpsert() {
        assertEquals(MutationKind.UPDATE, MutationKind.fromChangeType("REPLACE"));
    }

    @Test
    void upsertDeleteAndCaseAndSpacesAreHandled() {
        assertEquals(MutationKind.UPSERT, MutationKind.fromChangeType("UPSERT"));
        assertEquals(MutationKind.DELETE, MutationKind.fromChangeType(" delete "));
    }

    @Test
    void unknownChangeTypeIsRejected() {
        assertNull(MutationKind.fromChangeType("BOGUS"));
        assertNull(MutationKind.fromChangeType(null));
    }

    @Test
    void resultLabelsMatchTheWrite() {
        assertEquals("Inserted", MutationKind.CREATE.pastTense());
        assertEquals("Replaced", MutationKind.UPDATE.pastTense());
    }
}

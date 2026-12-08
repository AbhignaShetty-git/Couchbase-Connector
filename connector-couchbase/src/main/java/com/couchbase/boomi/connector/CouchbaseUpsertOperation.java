package com.couchbase.boomi.connector;

import com.boomi.connector.api.OperationContext;

/**
 * KV upsert: write the document whether or not the key exists.
 *
 * <p>The right default for this platform's CDC sink, where the same change can
 * legitimately arrive twice (a replayed slot batch, an at-least-once Kafka
 * consumer) and "it was already there" is not an error. Use
 * {@link CouchbaseCreateOperation} or {@link CouchbaseUpdateOperation} when the
 * key's prior existence is something you want enforced.
 *
 * <p>All behaviour lives in {@link CouchbaseWriteOperation}, including the
 * "Use Transaction" mode and what it trades away.
 */
public class CouchbaseUpsertOperation extends CouchbaseWriteOperation {

    protected CouchbaseUpsertOperation(OperationContext context) {
        super(context, MutationKind.UPSERT);
    }
}

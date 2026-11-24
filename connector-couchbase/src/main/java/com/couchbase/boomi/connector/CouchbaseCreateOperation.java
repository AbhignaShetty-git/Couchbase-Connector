package com.couchbase.boomi.connector;

import com.boomi.connector.api.OperationContext;

/**
 * KV insert: write the document only if the key does NOT already exist.
 *
 * <p>An existing key fails that document with {@code DocumentExistsException}
 * rather than overwriting it, which is the point -- this is the operation to
 * choose when a duplicate key means the upstream sent something twice and you
 * want to hear about it instead of silently losing the earlier version.
 *
 * <p>Note the interaction with retries: because insert is not idempotent, a
 * replayed batch reports DocumentExistsException for everything it already
 * wrote. That is correct, not a bug, but it makes CREATE a poor fit for an
 * at-least-once CDC feed -- use {@link CouchbaseUpsertOperation} there.
 *
 * <p>All behaviour lives in {@link CouchbaseWriteOperation}.
 */
public class CouchbaseCreateOperation extends CouchbaseWriteOperation {

    protected CouchbaseCreateOperation(OperationContext context) {
        super(context, MutationKind.CREATE);
    }
}

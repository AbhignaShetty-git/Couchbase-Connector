package com.couchbase.boomi.connector;

import com.boomi.connector.api.OperationContext;

/**
 * KV replace: write the document only if the key ALREADY exists.
 *
 * <p>A missing key fails that document with
 * {@code DocumentNotFoundException} rather than creating it, so a write aimed
 * at a document that should already be there surfaces as an error instead of
 * quietly becoming an insert.
 *
 * <p>This replaces the whole document; it is not a partial/sub-document
 * update. Read-modify-write against a subset of fields is not implemented --
 * fetch with the Get operation, merge upstream, and write the full document
 * back. Doing that safely against concurrent writers needs CAS, which this
 * connector does not yet surface.
 *
 * <p>All behaviour lives in {@link CouchbaseWriteOperation}.
 */
public class CouchbaseUpdateOperation extends CouchbaseWriteOperation {

    protected CouchbaseUpdateOperation(OperationContext context) {
        super(context, MutationKind.UPDATE);
    }
}

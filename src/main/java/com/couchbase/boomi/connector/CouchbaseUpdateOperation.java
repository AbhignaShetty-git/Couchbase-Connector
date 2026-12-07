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
 * <p>This replaces the whole document. With Check CAS on, the update is rejected
 * if the document changed after it was read; the CAS value comes from the input
 * document's 'cas' field.
 *
 * <p>All behaviour lives in {@link CouchbaseWriteOperation}.
 */
public class CouchbaseUpdateOperation extends CouchbaseWriteOperation {

    protected CouchbaseUpdateOperation(OperationContext context) {
        super(context, MutationKind.UPDATE);
    }
}

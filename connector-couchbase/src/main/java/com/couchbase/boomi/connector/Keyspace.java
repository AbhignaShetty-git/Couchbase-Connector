package com.couchbase.boomi.connector;

import com.boomi.connector.api.ConnectorException;

/**
 * A bucket.scope.collection triple. This is the shape of the object type id
 * that {@link CouchbaseBrowser#getObjectTypes()} hands back to the platform
 * and that every operation receives again via
 * {@code OperationContext#getObjectTypeId()} once a user picks an object in
 * the UI.
 */
final class Keyspace {

    private final String bucket;
    private final String scope;
    private final String collection;

    private Keyspace(String bucket, String scope, String collection) {
        this.bucket = bucket;
        this.scope = scope;
        this.collection = collection;
    }

    static Keyspace parse(String objectTypeId) {
        if (objectTypeId == null) {
            throw new ConnectorException("No object type selected -- Browse the connection to pick a Couchbase collection first");
        }
        String[] parts = objectTypeId.split("\\.", 3);
        if (parts.length != 3) {
            throw new ConnectorException("Object type id '" + objectTypeId + "' is not a bucket.scope.collection triple");
        }
        return new Keyspace(parts[0], parts[1], parts[2]);
    }

    String bucket() {
        return bucket;
    }

    String scope() {
        return scope;
    }

    String collection() {
        return collection;
    }

    String id() {
        return bucket + "." + scope + "." + collection;
    }

    /** Backtick-quoted `bucket`.`scope`.`collection` for splicing into SQL++. */
    String quoted() {
        return "`" + bucket + "`.`" + scope + "`.`" + collection + "`";
    }

    @Override
    public String toString() {
        return id();
    }
}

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

    /**
     * The keyspace an operation runs against: the object type the user picked in the Operation if
     * there is one, otherwise the connection's Default Bucket with its scope and collection.
     *
     * @throws ConnectorException if no object is selected and the connection has no Default Bucket
     */
    static Keyspace resolve(String objectTypeId, CouchbaseConnectorConfig config) {
        return resolve(objectTypeId, config, Constants.DEFAULT_SCOPE, Constants.DEFAULT_COLLECTION);
    }

    /** An object type chosen in Browse wins. Otherwise the operation's Scope and Collection are used. */
    static Keyspace resolve(String objectTypeId, CouchbaseConnectorConfig config, String scope, String collection) {
        if (objectTypeId != null && !objectTypeId.trim().isEmpty()) {
            return parse(objectTypeId);
        }
        if (config.bucket() == null || config.bucket().trim().isEmpty()) {
            throw ConnectorError.configuration("No object type selected in the Operation and no Bucket set on the connection");
        }
        return new Keyspace(config.bucket().trim(), scope, collection);
    }

    static Keyspace parse(String objectTypeId) {
        if (objectTypeId == null) {
            throw ConnectorError.configuration("No object type selected -- Browse the connection to pick a Couchbase collection first");
        }
        String[] parts = objectTypeId.split("\\.", 3);
        if (parts.length != 3) {
            throw ConnectorError.configuration("Object type id '" + objectTypeId + "' is not a bucket.scope.collection triple");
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

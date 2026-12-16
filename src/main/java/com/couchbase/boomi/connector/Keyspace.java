package com.couchbase.boomi.connector;

import com.boomi.connector.api.ConnectorException;
import com.boomi.connector.api.DynamicPropertyMap;
import com.boomi.connector.api.TrackedData;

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

    /**
     * The keyspace for one document. A bucket, scope or collection set as a dynamic operation property on
     * that document wins. Any part it leaves unset comes from {@link #resolve} (the object type, else the
     * connection's bucket and the operation's scope and collection).
     */
    static Keyspace forDocument(String objectTypeId, CouchbaseConnectorConfig config, String scope,
            String collection, TrackedData input) {
        DynamicPropertyMap overrides = input == null ? null : input.getDynamicOperationProperties();
        String bucketOverride = override(overrides, "bucket");
        String scopeOverride = override(overrides, "scope");
        String collectionOverride = override(overrides, "collection");
        if (bucketOverride != null && scopeOverride != null && collectionOverride != null) {
            return new Keyspace(bucketOverride, scopeOverride, collectionOverride);
        }
        Keyspace base = resolve(objectTypeId, config, scope, collection);
        return new Keyspace(
                bucketOverride != null ? bucketOverride : base.bucket,
                scopeOverride != null ? scopeOverride : base.scope,
                collectionOverride != null ? collectionOverride : base.collection);
    }

    private static String override(DynamicPropertyMap overrides, String name) {
        if (overrides == null) {
            return null;
        }
        String value = overrides.getProperty(name);
        if (value == null || value.trim().isEmpty()) {
            return null;
        }
        value = value.trim();
        if (value.contains(".") || value.contains("`")) {
            throw ConnectorError.configuration("Dynamic operation property '" + name + "' value '" + value
                    + "' must be a single name without dots or backticks");
        }
        return value;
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

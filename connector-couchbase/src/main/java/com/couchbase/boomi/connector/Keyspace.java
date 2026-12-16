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

    /**
     * The keyspace for one document. A bucket, scope or collection that the
     * process sets as a dynamic operation property on that document wins; any
     * part it leaves unset falls back to the object type picked at design time,
     * so processes that set nothing behave exactly as before.
     */
    static Keyspace resolve(String objectTypeId, TrackedData input) {
        DynamicPropertyMap overrides = input == null ? null : input.getDynamicOperationProperties();
        String bucket = override(overrides, "bucket");
        String scope = override(overrides, "scope");
        String collection = override(overrides, "collection");
        if (bucket != null && scope != null && collection != null) {
            return new Keyspace(bucket, scope, collection);
        }
        Keyspace fallback = parse(objectTypeId);
        return new Keyspace(
                bucket != null ? bucket : fallback.bucket,
                scope != null ? scope : fallback.scope,
                collection != null ? collection : fallback.collection);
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
            throw new ConnectorException("Dynamic operation property '" + name + "' value '" + value
                    + "' must be a single name without dots or backticks");
        }
        return value;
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

package com.couchbase.boomi.connector;

import com.couchbase.client.java.Cluster;
import com.couchbase.client.java.json.JsonArray;
import com.couchbase.client.java.json.JsonObject;
import com.couchbase.client.java.query.QueryOptions;
import com.couchbase.client.java.query.QueryResult;
import com.couchbase.client.java.query.QueryScanConsistency;

import java.util.ArrayList;
import java.util.List;

/**
 * One row of {@code system:indexes} for a keyspace, per
 * docs/connector-deployment-research.md (repo root), section 7
 * ("Enumerating secondary indexes via system:indexes"). Requires the
 * connector's Couchbase user to hold the "Query System Catalog" role.
 *
 * <p>Used at Browse time to tell a connector user, before they build a
 * Query operation, which fields actually have a supporting index -- so a
 * filter on an unindexed field fails fast at design time with a message
 * instead of falling back to a sequential/full scan in production (which is
 * separately withheld at the RBAC layer -- see README.md).
 */
final class IndexMetadata {

    private final String name;
    private final List<String> indexKeys;
    private final String condition;
    private final String state;
    private final boolean primary;

    private IndexMetadata(String name, List<String> indexKeys, String condition, String state, boolean primary) {
        this.name = name;
        this.indexKeys = indexKeys;
        this.condition = condition;
        this.state = state;
        this.primary = primary;
    }

    String name() {
        return name;
    }

    /** SQL++ expression strings, e.g. {@code lower(name)} -- not necessarily plain field names. */
    List<String> indexKeys() {
        return indexKeys;
    }

    /** Leading key, i.e. {@code indexKeys().get(0)}, or {@code null} for a primary index. */
    String leadingKey() {
        return indexKeys.isEmpty() ? null : indexKeys.get(0);
    }

    /** WHERE-clause predicate for a partial index, or {@code null}. */
    String condition() {
        return condition;
    }

    String state() {
        return state;
    }

    boolean isPrimary() {
        return primary;
    }

    static List<IndexMetadata> load(Cluster cluster, Keyspace keyspace) {
        // Field names (name, index_key, condition, state, is_primary) match
        // documented system:indexes columns; verify against the target
        // server version before relying on this in production.
        String statement = "SELECT name, index_key, condition, state, is_primary "
                + "FROM system:indexes "
                + "WHERE bucket_id = $bucket AND scope_id = $scope AND keyspace_id = $collection";

        QueryResult result = cluster.query(statement, QueryOptions.queryOptions()
                .parameters(JsonObject.create()
                        .put("bucket", keyspace.bucket())
                        .put("scope", keyspace.scope())
                        .put("collection", keyspace.collection()))
                .scanConsistency(QueryScanConsistency.NOT_BOUNDED));

        List<IndexMetadata> indexes = new ArrayList<>();
        for (JsonObject row : result.rowsAsObject()) {
            List<String> keys = new ArrayList<>();
            JsonArray indexKey = row.getArray("index_key");
            if (indexKey != null) {
                for (Object key : indexKey) {
                    keys.add(String.valueOf(key));
                }
            }
            indexes.add(new IndexMetadata(
                    row.getString("name"),
                    keys,
                    row.getString("condition"),
                    row.getString("state"),
                    Boolean.TRUE.equals(row.getBoolean("is_primary"))));
        }
        return indexes;
    }
}

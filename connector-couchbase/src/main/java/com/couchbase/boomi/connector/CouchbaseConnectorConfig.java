package com.couchbase.boomi.connector;

import com.boomi.connector.api.ConnectorContext;
import com.boomi.connector.api.ConnectorException;
import com.couchbase.client.core.env.SeedNode;
import com.couchbase.client.core.msg.kv.DurabilityLevel;
import com.couchbase.client.java.query.QueryScanConsistency;

import java.time.Duration;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Typed view over {@link ConnectorContext#getConnectionProperties()} (this
 * connector's own credentials) and, where relevant,
 * {@code OperationContext#getOperationProperties()} (the per-operation
 * fields from {@code connector-descriptor.xml}).
 *
 * <p>Modelled on {@code PravegaConfig} in the reference connector at
 * github.com/pravega/boomi-connector -- same {@code getConnectionProperties()}
 * / defensive-parse pattern, adapted for Couchbase's connection + KV/query
 * knobs instead of Pravega's stream coordinates.
 */
final class CouchbaseConnectorConfig {

    private final String connectionString;
    private final String username;
    private final String password;
    private final Integer kvPort;
    private final Integer managerPort;

    private CouchbaseConnectorConfig(String connectionString, String username, String password,
                                     Integer kvPort, Integer managerPort) {
        this.connectionString = connectionString;
        this.username = username;
        this.password = password;
        this.kvPort = kvPort;
        this.managerPort = managerPort;
    }

    static CouchbaseConnectorConfig from(ConnectorContext context) {
        Map<String, Object> props = context.getConnectionProperties();

        String connectionString = stringOf(props, Constants.CONNECTION_STRING);
        if (isBlank(connectionString)) {
            throw new ConnectorException("Couchbase Connection String must be set");
        }
        String username = stringOf(props, Constants.USERNAME);
        if (isBlank(username)) {
            throw new ConnectorException("Couchbase Username must be set");
        }
        String password = stringOf(props, Constants.PASSWORD);
        if (isBlank(password)) {
            throw new ConnectorException("Couchbase Password must be set");
        }
        return new CouchbaseConnectorConfig(connectionString, username, password,
                intOrNull(props, Constants.KV_PORT), intOrNull(props, Constants.MANAGER_PORT));
    }

    /**
     * Explicit seed nodes, or {@code null} to connect by connection string.
     *
     * <p>Returns non-null only when a custom KV and/or cluster-manager port is
     * configured. A connection string cannot express a non-default manager
     * port -- {@code couchbase://host:12000} overrides only the KV port, and
     * the SDK goes on identifying the node as {@code host:8091}, so its
     * carrier config request targets a node absent from the topology and
     * retries {@code NODE_NOT_AVAILABLE} until {@code waitUntilReady} times
     * out in stage WAIT_FOR_CONFIG. {@link SeedNode} carries both ports, which
     * is the SDK's supported way to reach such a deployment.
     *
     * <p>Only the host part of each comma-separated entry in the connection
     * string is used; any {@code :port} there is superseded by {@code kvPort}.
     * A bracketed IPv6 literal is passed through as-is -- a host is only split
     * on {@code :} when it contains exactly one, so {@code [::1]:12000} is not
     * parsed here. Give IPv6 hosts without a port and set the ports as fields.
     */
    Set<SeedNode> seedNodes() {
        if (kvPort == null && managerPort == null) {
            return null;
        }
        String s = connectionString.trim();
        int scheme = s.indexOf("://");
        if (scheme >= 0) {
            s = s.substring(scheme + 3);
        }
        int query = s.indexOf('?');
        if (query >= 0) {
            s = s.substring(0, query);
        }
        Set<SeedNode> nodes = new LinkedHashSet<SeedNode>();
        for (String entry : s.split(",")) {
            String host = entry.trim();
            if (host.isEmpty()) {
                continue;
            }
            int colon = host.indexOf(':');
            if (colon > 0 && colon == host.lastIndexOf(':')) {
                host = host.substring(0, colon);
            }
            nodes.add(SeedNode.create(host,
                    Optional.ofNullable(kvPort), Optional.ofNullable(managerPort)));
        }
        if (nodes.isEmpty()) {
            throw new ConnectorException(
                    "Couchbase Connection String '" + connectionString + "' yielded no host to connect to");
        }
        return nodes;
    }

    String connectionString() {
        return connectionString;
    }

    String username() {
        return username;
    }

    String password() {
        return password;
    }

    /**
     * Identity of the underlying cluster connection for
     * {@link CouchbaseClusterCache} keying: same connection string + user
     * should share one pooled {@code Cluster}, and a credential change
     * (rotation via EnvironmentExtensions) should mint a new cache entry
     * rather than silently keep using stale sockets under the old key.
     */
    String cacheKey() {
        return connectionString + "|" + username + "|" + kvPort + "|" + managerPort;
    }

    // ---- operation-level fields -------------------------------------------------

    static String documentIdField(Map<String, Object> operationProps) {
        String value = stringOf(operationProps, Constants.DOCUMENT_ID_FIELD);
        return isBlank(value) ? Constants.DEFAULT_DOCUMENT_ID_FIELD : value;
    }

    static DurabilityLevel durabilityLevel(Map<String, Object> operationProps) {
        String value = stringOf(operationProps, Constants.DURABILITY_LEVEL);
        if (isBlank(value)) {
            return DurabilityLevel.MAJORITY;
        }
        try {
            return DurabilityLevel.valueOf(value.trim());
        } catch (IllegalArgumentException e) {
            throw new ConnectorException("Unknown Durability Level '" + value + "'", e);
        }
    }

    static Duration kvTimeout(Map<String, Object> operationProps) {
        return Duration.ofSeconds(longOf(operationProps, Constants.KV_TIMEOUT_SECONDS, 10));
    }

    static int batchConcurrency(Map<String, Object> operationProps) {
        long value = longOf(operationProps, Constants.BATCH_CONCURRENCY, 32);
        return (int) Math.max(1, Math.min(value, 256));
    }

    /**
     * Whether to run the whole batch as one Couchbase distributed ACID
     * transaction. Off by default: the non-transactional path reports a real
     * per-document outcome, and most sink traffic here is idempotent CDC that
     * does not need cross-document atomicity. See
     * {@link CouchbaseWriteOperation} for exactly what turning this on trades
     * away.
     */
    /**
     * Name of the Dynamic Document Property carrying each document's CDC change
     * type, or null to use the shape's own fixed operation for every document.
     *
     * <p>Set it and one connector shape handles a mixed stream: the change type
     * on each document decides insert / replace / upsert / remove, so a CDC
     * feed does not have to be split into one branch per mutation before it
     * reaches Couchbase.
     */
    static String inferMutationFrom(Map<String, Object> operationProps) {
        String value = stringOf(operationProps, Constants.INFER_MUTATION_FROM);
        return isBlank(value) ? null : value.trim();
    }

    /**
     * Whether a CREATE whose key already exists should fall back to an upsert
     * instead of failing that document.
     *
     * <p>Off by default, because failing is the entire reason to choose CREATE
     * over UPSERT. Turn it on for a CDC sink, where it is not optional: an
     * at-least-once feed replays batches, a replayed insert lands on a key its
     * own earlier run created, and a strict insert then fails the batch. If the
     * pipeline advances its cursor only on success -- as a replication-slot
     * pipeline must -- that failure is permanent: the same batch is retried
     * forever and the slot never moves again.
     */
    static boolean treatExistingAsUpsert(Map<String, Object> operationProps) {
        Object value = operationProps.get(Constants.TREAT_EXISTING_AS_UPSERT);
        if (value == null) {
            return false;
        }
        return Boolean.parseBoolean(String.valueOf(value));
    }

    static boolean useTransaction(Map<String, Object> operationProps) {
        Object value = operationProps.get(Constants.USE_TRANSACTION);
        if (value == null) {
            return false;
        }
        return Boolean.parseBoolean(String.valueOf(value));
    }

    /**
     * Ceiling for one transaction, covering every attempt the library makes
     * including its internal retries -- not a per-document timeout. Defaults
     * well above the KV timeout because a transaction commits a whole batch.
     */
    static Duration transactionTimeout(Map<String, Object> operationProps) {
        return Duration.ofSeconds(longOf(operationProps, Constants.TRANSACTION_TIMEOUT_SECONDS, 120));
    }

    static boolean treatMissingAsSuccess(Map<String, Object> operationProps) {
        Object value = operationProps.get(Constants.TREAT_MISSING_AS_SUCCESS);
        if (value == null) {
            return true;
        }
        return Boolean.parseBoolean(String.valueOf(value));
    }

    static QueryScanConsistency scanConsistency(Map<String, Object> operationProps) {
        String value = stringOf(operationProps, Constants.SCAN_CONSISTENCY);
        if (isBlank(value) || "NOT_BOUNDED".equalsIgnoreCase(value)) {
            return QueryScanConsistency.NOT_BOUNDED;
        }
        return QueryScanConsistency.REQUEST_PLUS;
    }

    static Duration queryTimeout(Map<String, Object> operationProps) {
        return Duration.ofSeconds(longOf(operationProps, Constants.QUERY_TIMEOUT_SECONDS, 75));
    }

    // ---- helpers ------------------------------------------------------------

    private static String stringOf(Map<String, Object> props, String key) {
        Object value = props.get(key);
        return value == null ? null : String.valueOf(value);
    }

    private static long longOf(Map<String, Object> props, String key, long defaultValue) {
        Object value = props.get(key);
        if (value == null) {
            return defaultValue;
        }
        if (value instanceof Number) {
            return ((Number) value).longValue();
        }
        String s = String.valueOf(value).trim();
        if (s.isEmpty()) {
            return defaultValue;
        }
        try {
            return Long.parseLong(s);
        } catch (NumberFormatException e) {
            return defaultValue;
        }
    }

    /** Null when unset/blank/unparseable, so an empty optional port field means "use the default". */
    private static Integer intOrNull(Map<String, Object> props, String key) {
        Object value = props.get(key);
        if (value == null) {
            return null;
        }
        if (value instanceof Number) {
            return Integer.valueOf(((Number) value).intValue());
        }
        String s = String.valueOf(value).trim();
        if (s.isEmpty()) {
            return null;
        }
        try {
            return Integer.valueOf(s);
        } catch (NumberFormatException e) {
            throw new ConnectorException("Couchbase port '" + key + "' is not a number: " + s, e);
        }
    }

    private static boolean isBlank(String s) {
        return s == null || s.trim().isEmpty();
    }
}

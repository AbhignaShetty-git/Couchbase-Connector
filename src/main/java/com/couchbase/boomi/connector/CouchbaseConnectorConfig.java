package com.couchbase.boomi.connector;

import com.boomi.connector.api.ConnectorContext;
import com.boomi.connector.api.ConnectorException;
import com.couchbase.client.core.retry.BestEffortRetryStrategy;
import com.couchbase.client.core.retry.FailFastRetryStrategy;
import com.couchbase.client.core.retry.RetryStrategy;
import com.boomi.connector.api.PrivateKeyStore;
import com.boomi.connector.api.PublicKeyStore;
import com.couchbase.client.core.env.SeedNode;
import com.couchbase.client.core.msg.kv.DurabilityLevel;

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

    /** Optional couchbase:// or couchbases://, then one or more comma-separated hosts with an optional port. */
    private static final java.util.regex.Pattern CONNECTION_STRING_FORMAT = java.util.regex.Pattern.compile(
            "^(couchbases?://)?([A-Za-z0-9.-]+|\\[[0-9a-fA-F:.]+\\])(:\\d{1,5})?"
                    + "(,([A-Za-z0-9.-]+|\\[[0-9a-fA-F:.]+\\])(:\\d{1,5})?)*$");

    private final String connectionString;
    private final String authType;
    private final String username;
    private final String password;
    private final PrivateKeyStore clientCertificate;
    private final Integer kvPort;
    private final Integer managerPort;
    private final String bucket;
    private final boolean useSsl;
    private final PublicKeyStore trustedCertificate;
    private final Integer connectTimeout;
    private final RetryStrategy retry;
    private final Integer defaultKvTimeoutMs;
    private final Integer defaultQueryTimeoutSeconds;

    private CouchbaseConnectorConfig(String connectionString, String authType, String username, String password,
                                     PrivateKeyStore clientCertificate, Integer kvPort, Integer managerPort,
                                     String bucket, boolean useSsl, PublicKeyStore trustedCertificate,
                                     Integer connectTimeout, RetryStrategy retry, Integer defaultKvTimeoutMs,
                                     Integer defaultQueryTimeoutSeconds) {
        this.connectionString = connectionString;
        this.authType = authType;
        this.username = username;
        this.password = password;
        this.clientCertificate = clientCertificate;
        this.kvPort = kvPort;
        this.managerPort = managerPort;
        this.bucket = bucket;
        this.useSsl = useSsl;
        this.trustedCertificate = trustedCertificate;
        this.connectTimeout = connectTimeout;
        this.retry = retry;
        this.defaultKvTimeoutMs = defaultKvTimeoutMs;
        this.defaultQueryTimeoutSeconds = defaultQueryTimeoutSeconds;
    }

    /**
     * Reads the connection fields. Only the credentials for the chosen Authentication Type are
     * required: username and password for Username and Password, or a client certificate (over
     * TLS) for Certificate. Bucket, scope and collection are optional defaults for operations.
     */
    static CouchbaseConnectorConfig from(ConnectorContext context) {
        Map<String, Object> props = context.getConnectionProperties();

        String connectionString = stringOf(props, Constants.CONNECTION_STRING);
        if (isBlank(connectionString)) {
            throw ConnectorError.configuration("Couchbase Connection String must be set");
        }
        if (!CONNECTION_STRING_FORMAT.matcher(connectionString.trim()).matches()) {
            throw ConnectorError.step("INVALID_CONNECTION_STRING",
                    "Connection String must be a Couchbase address such as couchbases://cb.example.com or "
                            + "10.0.0.1,10.0.0.2 (host names, IP addresses or a DNS+SRV record, optional port).",
                    "connectionString");
        }
        boolean useSsl = Boolean.parseBoolean(String.valueOf(props.get(Constants.USE_SSL)));
        boolean secureScheme = isTlsConnectionString(connectionString);
        if (useSsl && !secureScheme) {
            throw ConnectorError.configuration("Use SSL is on, so the Connection String must start with couchbases://.");
        }
        if (!useSsl && secureScheme) {
            throw ConnectorError.configuration("The Connection String starts with couchbases://, so Use SSL must be turned on.");
        }
        String authType = orDefault(stringOf(props, Constants.AUTH_TYPE), Constants.AUTH_USERNAME_PASSWORD);
        String authLocation = stringOf(props, Constants.AUTH_LOCATION);
        if (!isBlank(authLocation) && !"local".equalsIgnoreCase(authLocation.trim())) {
            throw ConnectorError.configuration("Auth Location must be Local.");
        }

        String username = null;
        String password = null;
        PrivateKeyStore clientCertificate = null;
        if (Constants.AUTH_CERTIFICATE.equals(authType)) {
            if (!useSsl) {
                throw ConnectorError.configuration("Client Certificate authentication needs Use SSL turned on.");
            }
            clientCertificate = context.getConnectionProperties().getPrivateKeyStoreProperty(Constants.CLIENT_CERTIFICATE);
            if (clientCertificate == null) {
                throw ConnectorError.configuration(
                        "Certificate authentication needs a client certificate in the Client Certificate field.");
            }
        } else if (Constants.AUTH_USERNAME_PASSWORD.equals(authType)) {
            username = stringOf(props, Constants.USERNAME);
            if (isBlank(username)) {
                throw ConnectorError.configuration("Couchbase Username must be set");
            }
            password = stringOf(props, Constants.PASSWORD);
            if (isBlank(password)) {
                throw ConnectorError.configuration("Couchbase Password must be set");
            }
        } else {
            throw ConnectorError.configuration("Unknown Authentication Type '" + authType + "'");
        }

        PublicKeyStore trustedCertificate = context.getConnectionProperties()
                .getPublicKeyStoreProperty(Constants.TRUSTED_CERTIFICATE);
        if (trustedCertificate != null && !useSsl) {
            throw ConnectorError.configuration("A Certificate for the server needs Use SSL turned on.");
        }

        String bucket = stringOf(props, Constants.BUCKET);
        if (isBlank(bucket)) {
            throw ConnectorError.configuration("Couchbase Bucket must be set");
        }

        return new CouchbaseConnectorConfig(connectionString, authType, username, password, clientCertificate,
                intOrNull(props, Constants.KV_PORT), intOrNull(props, Constants.MANAGER_PORT),
                bucket.trim(), useSsl, trustedCertificate,
                intOrNull(props, Constants.CONNECT_TIMEOUT_SECONDS), retryStrategy(stringOf(props, Constants.RETRY_STRATEGY)),
                intOrNull(props, Constants.DEFAULT_KV_TIMEOUT_MS),
                intOrNull(props, Constants.DEFAULT_QUERY_TIMEOUT_SECONDS));
    }

    private static String orDefault(String value, String fallback) {
        return isBlank(value) ? fallback : value.trim();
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
            throw ConnectorError.configuration(
                    "Couchbase Connection String '" + connectionString + "' yielded no host to connect to");
        }
        return nodes;
    }

    String connectionString() {
        return connectionString;
    }

    /** True when the connection string uses the TLS scheme {@code couchbases://}. */
    boolean isTls() {
        return useSsl;
    }

    /** The CA certificate that signed the server's certificate, or {@code null} to use the default trust. */
    PublicKeyStore trustedCertificate() {
        return trustedCertificate;
    }

    private static boolean isTlsConnectionString(String connectionString) {
        String scheme = "couchbases://";
        return connectionString.trim().regionMatches(true, 0, scheme, 0, scheme.length());
    }

    boolean isCertificate() {
        return Constants.AUTH_CERTIFICATE.equals(authType);
    }

    /** Client certificate for certificate authentication, or {@code null} for username and password. */
    PrivateKeyStore clientCertificate() {
        return clientCertificate;
    }

    String username() {
        return username;
    }

    String password() {
        return password;
    }

    String bucket() {
        return bucket;
    }


    /**
     * Identity of the underlying cluster connection for
     * {@link CouchbaseClusterCache} keying: same connection string + user
     * should share one pooled {@code Cluster}, and a credential change
     * (rotation via EnvironmentExtensions) should mint a new cache entry
     * rather than silently keep using stale sockets under the old key.
     */
    String cacheKey() {
        String identity = isCertificate()
                ? "certificate:" + clientCertificate.getUniqueId()
                : "usernamePassword:" + username;
        return connectionString + "|" + identity + "|" + kvPort + "|" + managerPort + "|" + connectTimeout()
                + "|ssl=" + useSsl + "|trust="
                + (trustedCertificate == null ? "default" : trustedCertificate.getUniqueId());
    }

    /** Retry Strategy for the key-value calls. Default BestEffortRetryStrategy, as in the connection spec. */
    RetryStrategy retryStrategy() {
        return retry;
    }

    static RetryStrategy retryStrategy(String value) {
        if (isBlank(value) || Constants.RETRY_BEST_EFFORT.equalsIgnoreCase(value.trim())) {
            return BestEffortRetryStrategy.INSTANCE;
        }
        if (Constants.RETRY_FAIL_FAST.equalsIgnoreCase(value.trim())) {
            return FailFastRetryStrategy.INSTANCE;
        }
        throw ConnectorError.configuration("Unknown Retry Strategy '" + value + "'");
    }

    /** How long to wait to open a connection. Default 10 seconds, as in the connection spec. */
    Duration connectTimeout() {
        return Duration.ofSeconds(connectTimeout == null ? 10 : connectTimeout);
    }

    // ---- operation-level fields -------------------------------------------------

    static String documentIdField(Map<String, Object> operationProps) {
        String value = stringOf(operationProps, Constants.DOCUMENT_ID_FIELD);
        return isBlank(value) ? Constants.DEFAULT_DOCUMENT_ID_FIELD : value;
    }

    /**
     * Maps the Durability field. A blank value means majority. Anything else that is not a known
     * level is rejected before any document is written.
     */
    static DurabilityLevel durabilityLevel(Map<String, Object> operationProps) {
        String value = stringOf(operationProps, Constants.DURABILITY_LEVEL);
        if (isBlank(value)) {
            return DurabilityLevel.NONE;
        }
        switch (value.trim()) {
            case "none":
                return DurabilityLevel.NONE;
            case "majority":
                return DurabilityLevel.MAJORITY;
            case "majorityAndPersist":
                return DurabilityLevel.MAJORITY_AND_PERSIST_TO_ACTIVE;
            case "persistToMajority":
                return DurabilityLevel.PERSIST_TO_MAJORITY;
            default:
                throw ConnectorError.configuration("Durability Level must be none, majority, majorityAndPersist "
                        + "or persistToMajority. Got '" + value + "'.");
        }
    }

    /** A true/false operation field. A missing value uses the given default. */
    static boolean flag(Map<String, Object> operationProps, String key, boolean defaultValue) {
        Object value = operationProps.get(key);
        return value == null ? defaultValue : Boolean.parseBoolean(String.valueOf(value));
    }

    /** Reads a CAS value typed into an operation field, such as the 'cas' input or field. */
    static long casValue(String text) {
        if (isBlank(text)) {
            throw ConnectorError.configuration("Check CAS is on, so the CAS value must be set.");
        }
        try {
            return Long.parseLong(text.trim());
        } catch (NumberFormatException e) {
            throw ConnectorError.configuration("CAS must be a whole number. Got '" + text + "'.");
        }
    }

    /** The raw SQL++ statement to run, without LIMIT or OFFSET, or null to build one from the filter. */
    static String queryText(Map<String, Object> operationProps) {
        String value = stringOf(operationProps, Constants.QUERY_TEXT);
        if (isBlank(value)) {
            return null;
        }
        String trimmed = value.trim();
        while (trimmed.endsWith(";")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1).trim();
        }
        return trimmed;
    }

    /** Connection default KV Timeout in milliseconds. Default 2500, as in the connection spec. */
    Duration defaultKvTimeout() {
        return Duration.ofMillis(defaultKvTimeoutMs == null ? 2500 : defaultKvTimeoutMs);
    }

    /** Connection default Query Timeout in seconds. Default 75, as in the connection spec. */
    Duration defaultQueryTimeout() {
        return Duration.ofSeconds(defaultQueryTimeoutSeconds == null ? 75 : defaultQueryTimeoutSeconds);
    }

    /** Expiration of the mutation, in seconds. Default 0: the document never expires. */
    static Duration expiry(Map<String, Object> operationProps) {
        Long value = optionalLong(operationProps, Constants.EXPIRATION);
        return value == null ? Duration.ZERO : Duration.ofSeconds(value);
    }

    /** Operation KV Timeout in milliseconds. Blank means the connection's Default KV Timeout. */
    static Duration kvTimeout(Map<String, Object> operationProps, CouchbaseConnectorConfig config) {
        Long value = optionalLong(operationProps, Constants.KV_TIMEOUT_SECONDS);
        return value == null ? config.defaultKvTimeout() : Duration.ofMillis(value);
    }

    /** Operation Retry Strategy. "Import From Connection settings" (the default) uses the connection's. */
    static RetryStrategy operationRetryStrategy(Map<String, Object> operationProps, CouchbaseConnectorConfig config) {
        String value = stringOf(operationProps, Constants.OPERATION_RETRY_STRATEGY);
        if (isBlank(value) || Constants.RETRY_IMPORT_FROM_CONNECTION.equalsIgnoreCase(value.trim())) {
            return config.retryStrategy();
        }
        return retryStrategy(value);
    }

    static String operationScope(Map<String, Object> operationProps) {
        return orDefault(stringOf(operationProps, Constants.SCOPE), Constants.DEFAULT_SCOPE);
    }

    static String operationCollection(Map<String, Object> operationProps) {
        return orDefault(stringOf(operationProps, Constants.COLLECTION), Constants.DEFAULT_COLLECTION);
    }

    private static Long optionalLong(Map<String, Object> props, String key) {
        String value = stringOf(props, key);
        return isBlank(value) ? null : Long.parseLong(value.trim());
    }

    static int batchConcurrency(Map<String, Object> operationProps) {
        long value = longOf(operationProps, Constants.BATCH_CONCURRENCY, 32);
        return (int) Math.max(1, Math.min(value, 256));
    }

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

    /** Inverse of "Delete operation raise exception on Key Not Found", which defaults to off. */
    static boolean treatMissingAsSuccess(Map<String, Object> operationProps) {
        return !flag(operationProps, Constants.RAISE_ON_KEY_NOT_FOUND, false);
    }

    /** Operation Query Timeout in seconds. Blank means the connection's Default Query Timeout. */
    static Duration queryTimeout(Map<String, Object> operationProps, CouchbaseConnectorConfig config) {
        Long value = optionalLong(operationProps, Constants.QUERY_TIMEOUT_SECONDS);
        return value == null ? config.defaultQueryTimeout() : Duration.ofSeconds(value);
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
            throw ConnectorError.configuration("Couchbase port '" + key + "' is not a number: " + s, e);
        }
    }

    private static boolean isBlank(String s) {
        return s == null || s.trim().isEmpty();
    }
}

package com.couchbase.boomi.connector;

/**
 * Field ids as declared in {@code connector-descriptor.xml}. Keep these two
 * files in lockstep -- a typo here silently reads back {@code null} from
 * {@link com.boomi.connector.api.ConnectorContext#getConnectionProperties()}
 * / {@code getOperationProperties()} instead of failing loudly.
 */
final class Constants {

    private Constants() {
    }

    // Connection fields
    static final String CONNECTION_STRING = "connectionString";
    static final String USERNAME = "username";
    static final String PASSWORD = "password";

    // Optional, and only needed for a Couchbase that does not use the default
    // ports. A connection string can override the KV port
    // (couchbase://host:12000) but NOT the cluster-manager port: the SDK still
    // identifies every node by manager port 8091, so a carrier config request
    // is dispatched to a node that is not in the topology and retries
    // NODE_NOT_AVAILABLE until it times out. Setting these switches the
    // connect path to explicit SeedNodes, which can carry both ports.
    static final String KV_PORT = "kvPort";
    static final String MANAGER_PORT = "managerPort";

    // Operation fields shared by UPSERT / DELETE
    static final String DOCUMENT_ID_FIELD = "documentIdField";
    static final String DURABILITY_LEVEL = "durabilityLevel";
    static final String KV_TIMEOUT_SECONDS = "kvTimeoutSeconds";
    static final String BATCH_CONCURRENCY = "batchConcurrency";

    // DELETE-only
    static final String TREAT_MISSING_AS_SUCCESS = "treatMissingAsSuccess";

    // Shared by CREATE / UPDATE / UPSERT / DELETE
    static final String INFER_MUTATION_FROM = "inferMutationFrom";
    static final String TREAT_EXISTING_AS_UPSERT = "treatExistingAsUpsert";
    static final String USE_TRANSACTION = "useTransaction";
    static final String TRANSACTION_TIMEOUT_SECONDS = "transactionTimeoutSeconds";

    // QUERY-only
    static final String SCAN_CONSISTENCY = "scanConsistency";
    static final String QUERY_TIMEOUT_SECONDS = "queryTimeoutSeconds";

    static final String DEFAULT_DOCUMENT_ID_FIELD = "documentKey";
}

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
    static final String AUTH_TYPE = "authType";
    static final String CLIENT_CERTIFICATE = "clientCertificate";
    static final String BUCKET = "bucket";
    static final String SCOPE = "scope";
    static final String COLLECTION = "collection";
    static final String TARGET_DOCUMENT_STRUCTURE = "targetDocumentStructure";

    // Values of the Authentication Type list
    static final String AUTH_USERNAME_PASSWORD = "usernamePassword";
    static final String AUTH_CERTIFICATE = "certificate";
    static final String DEFAULT_SCOPE = "_default";
    static final String DEFAULT_COLLECTION = "_default";

    // Optional, and only needed for a Couchbase that does not use the default
    // ports. A connection string can override the KV port
    // (couchbase://host:12000) but NOT the cluster-manager port: the SDK still
    // identifies every node by manager port 8091, so a carrier config request
    // is dispatched to a node that is not in the topology and retries
    // NODE_NOT_AVAILABLE until it times out. Setting these switches the
    // connect path to explicit SeedNodes, which can carry both ports.
    static final String KV_PORT = "kvPort";
    static final String CONNECT_TIMEOUT_SECONDS = "connectTimeout";
    static final String AUTH_LOCATION = "authLocation";
    static final String RETRY_STRATEGY = "retryStrategy";
    static final String DEFAULT_KV_TIMEOUT_MS = "defaultKvTimeout";
    static final String DEFAULT_QUERY_TIMEOUT_SECONDS = "defaultQueryTimeout";
    static final String OPERATION_RETRY_STRATEGY = "operationRetryStrategy";
    static final String RETRY_IMPORT_FROM_CONNECTION = "importFromConnection";
    static final String RETRY_BEST_EFFORT = "bestEffort";
    static final String RETRY_FAIL_FAST = "failFast";
    static final String USE_SSL = "useSsl";
    static final String TRUSTED_CERTIFICATES_PATH = "trustedCertificatesPath";
    static final String MANAGER_PORT = "managerPort";

    // Operation fields shared by UPSERT / DELETE
    static final String DOCUMENT_ID_FIELD = "documentIdField";
    static final String DURABILITY_LEVEL = "durability";
    static final String KV_TIMEOUT_SECONDS = "kvTimeout";
    static final String BATCH_CONCURRENCY = "batchConcurrency";

    // Operation fields matching the other connector's operation page
    static final String ID = "id";
    static final String CHECK_CAS = "checkCas";
    static final String CAS = "cas";
    static final String REJECT_DUPLICATE_KEYS = "rejectDuplicateKeys";
    static final String RETURN_APPLICATION_ERRORS = "returnApplicationErrors";
    static final String QUERY_TEXT = "query";
    static final String ADHOC = "adhoc";
    static final String RAISE_ON_KEY_ALREADY_EXISTS = "raiseOnKeyAlreadyExists";
    static final String EXPIRATION = "expiration";
    static final String READONLY = "readonly";

    // DELETE-only
    static final String RAISE_ON_KEY_NOT_FOUND = "raiseOnKeyNotFound";

    // Shared by CREATE / UPDATE / UPSERT / DELETE
    static final String INFER_MUTATION_FROM = "inferMutationFrom";
    static final String TREAT_EXISTING_AS_UPSERT = "treatExistingAsUpsert";

    // QUERY-only
    static final String QUERY_TIMEOUT_SECONDS = "queryTimeoutSeconds";

    static final String DEFAULT_DOCUMENT_ID_FIELD = "documentKey";
}

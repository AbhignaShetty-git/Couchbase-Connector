package com.yourcompany.couchbase;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.security.GeneralSecurityException;
import javax.net.ssl.KeyManagerFactory;
import com.couchbase.client.core.env.Authenticator;
import com.couchbase.client.core.env.CertificateAuthenticator;
import com.couchbase.client.core.env.PasswordAuthenticator;
import java.nio.charset.StandardCharsets;
import java.util.logging.Logger;

import java.util.List;

import com.boomi.connector.api.ConnectorContext;
import com.boomi.connector.api.ConnectorException;
import com.boomi.connector.api.DynamicPropertyMap;
import com.boomi.connector.api.ObjectData;
import com.boomi.connector.api.OperationContext;
import com.boomi.connector.api.OperationResponse;
import com.boomi.connector.api.OperationStatus;
import com.boomi.connector.api.Payload;
import com.boomi.connector.api.PayloadMetadata;
import com.boomi.connector.api.PrivateKeyStore;
import com.boomi.connector.api.PropertyMap;
import com.boomi.connector.api.TrackedData;
import com.boomi.connector.util.BaseConnection;
import com.boomi.connector.util.PayloadUtil;
import com.boomi.util.LogUtil;
import com.couchbase.client.core.error.AuthenticationFailureException;
import com.couchbase.client.core.error.CasMismatchException;
import com.couchbase.client.core.error.DocumentExistsException;
import com.couchbase.client.core.error.DocumentNotFoundException;
import com.couchbase.client.core.error.ServiceNotAvailableException;
import com.couchbase.client.core.error.TimeoutException;
import com.couchbase.client.java.Cluster;
import com.couchbase.client.java.Collection;
import com.couchbase.client.java.Scope;
import com.couchbase.client.java.json.JsonObject;
import com.couchbase.client.java.query.QueryResult;

/**
 * One Couchbase cluster session, scoped to a single operation execution.
 *
 * <p>The connector keeps no static or per-account state: credentials are read from the connection
 * properties each time a session opens. Callers must use try-with-resources so the cluster is
 * disconnected on both success and error paths.
 *
 * <p>Also holds the small helpers shared by the operations: document key resolution, JSON
 * parsing, result payload construction, and the split between document-level failures (recorded
 * as APPLICATION_ERROR results) and server-level failures (thrown as ConnectorException).
 */
public class CouchbaseConnection extends BaseConnection<ConnectorContext> implements AutoCloseable {

    /** Operation property (or per-document dynamic property) that carries the document key. */
    static final String ID_PROPERTY = "id";

    /** Tracked property names set on document results. */
    static final String TRACKED_DOCUMENT_KEY = "documentKey";
    static final String TRACKED_CAS = "cas";

    /** Connection property names for the Authentication Type setting and the certificate field. */
    static final String AUTH_TYPE_PROPERTY = "authType";
    static final String AUTH_USERNAME_PASSWORD = "usernamePassword";
    static final String AUTH_CERTIFICATE = "certificate";
    static final String CLIENT_CERTIFICATE_PROPERTY = "clientCertificate";

    static final String DEFAULT_SCOPE = "_default";
    static final String DEFAULT_COLLECTION = "_default";
    /** Key probed by the connection test. The document does not need to exist. */
    private static final String CONNECTION_TEST_KEY = "boomi-connection-test";
    static final String MISSING_KEY_MESSAGE =
            "Missing document key: set the 'id' operation property (or a dynamic document property named 'id')";

    private static final Logger LOG = LogUtil.getLogger(CouchbaseConnection.class);

    /** Pool the cluster is borrowed from, or null when no connector cache is available. */
    private ResourcePool<Cluster> _pool;
    private String _poolKey;
    /** Non-secret description of this connection, written to the process log. */
    private String _connectionInfo;
    private Cluster _cluster;
    private Scope _scope;
    private Collection _collection;

    /**
     * Opens a cluster session from the connection properties and waits until it is ready.
     *
     * <p>Accepts any connector context, so both operations and browsers can open a session.
     *
     * @throws ConnectorException if the connection properties are incomplete or the cluster cannot be reached
     */
    public CouchbaseConnection(ConnectorContext context) {
        this(context, 0);
    }

    /**
     * As above, with a Key-Value timeout in seconds. A value of 0 or less keeps the SDK default.
     *
     * @throws ConnectorException if the connection properties are incomplete or the cluster cannot be reached
     */
    CouchbaseConnection(ConnectorContext context, int kvTimeoutSeconds) {
        super(context);
        PropertyMap props = context.getConnectionProperties();
        String connectionString = requiredProperty(props, "connectionString");
        String bucketName = requiredProperty(props, "bucket");
        String scopeName = optionalProperty(props, "scope", DEFAULT_SCOPE);
        String collectionName = optionalProperty(props, "collection", DEFAULT_COLLECTION);

        // Authentication: either username and password, or a client certificate.
        // poolUser and poolSecret only identify this login for the cluster pool; they are never logged.
        final Authenticator authenticator;
        final String poolUser;
        final String poolSecret;
        String authType = optionalProperty(props, AUTH_TYPE_PROPERTY, AUTH_USERNAME_PASSWORD);
        if (AUTH_CERTIFICATE.equals(authType)) {
            PrivateKeyStore keyStore = clientCertificate(connectionString, props);
            authenticator = CertificateAuthenticator.fromKeyManagerFactory(() -> keyManagerFactory(keyStore));
            poolUser = "";
            poolSecret = "certificate:" + keyStore.getUniqueId();
            _connectionInfo = "client certificate @" + connectionString;
        } else {
            String username = requiredProperty(props, "username");
            String password = requiredProperty(props, "password");
            authenticator = PasswordAuthenticator.create(username, password);
            poolUser = username;
            poolSecret = password;
            _connectionInfo = username + "@" + connectionString;
        }
        _connectionInfo += " (bucket " + bucketName + ", scope " + scopeName + ", collection " + collectionName + ")";

        // Borrow a shared cluster when the connector cache is available; otherwise own a private one.
        ResourcePool<Cluster> pool = ClusterPool.forContext(context);
        if (pool == null) {
            _cluster = ClusterPool.open(connectionString, authenticator, kvTimeoutSeconds);
        } else {
            _pool = pool;
            _poolKey = ClusterPool.keyFor(connectionString, poolUser, poolSecret, kvTimeoutSeconds);
            _cluster = pool.acquire(_poolKey, key -> ClusterPool.open(connectionString, authenticator, kvTimeoutSeconds));
        }

        try {
            Scope scope = _cluster.bucket(bucketName).scope(scopeName);
            _scope = scope;
            _collection = scope.collection(collectionName);
        } catch (RuntimeException e) {
            release();
            throw new ConnectorException("Could not open bucket '" + bucketName + "': " + describe(e), e);
        }
        LOG.info("Connected to Couchbase bucket '" + bucketName + "', scope '" + scopeName
                + "', collection '" + collectionName + "'");
    }

    Scope scope() {
        return _scope;
    }

    /** The cluster this session is using. Transactions run against it. */
    Cluster cluster() {
        return _cluster;
    }

    Collection collection() {
        return _collection;
    }

    /**
     * Checks that the cluster answers and that the configured collection is reachable. Used by the
     * Test Connection button. Any failure is reported as a ConnectorException.
     */
    void verify() {
        try {
            _cluster.ping();
            _collection.exists(CONNECTION_TEST_KEY);
        } catch (RuntimeException e) {
            throw new ConnectorException("Connection test failed: " + describe(e), e);
        }
    }

    /**
     * Returns one document from the configured collection, or null if the collection is empty.
     * Used to infer a typed profile for Map shapes. Query failures (for example a missing index)
     * are thrown as ConnectorException with the reason, so the cause is visible in Boomi.
     */
    JsonObject sampleDocument() {
        String name = _collection.name().replace("`", "``");
        try {
            QueryResult result = _scope.query("SELECT RAW d FROM `" + name + "` AS d LIMIT 1");
            List<JsonObject> rows = result.rowsAsObject();
            return rows.isEmpty() ? null : rows.get(0);
        } catch (RuntimeException e) {
            throw new ConnectorException("Could not read a sample document for the profile: " + describe(e), e);
        }
    }

    /**
     * Returns the cluster to the pool, so later operations reuse it. A privately owned cluster is
     * disconnected instead. Safe to call more than once.
     */
    @Override
    public void close() {
        release();
        _scope = null;
        _collection = null;
    }

    private void release() {
        if (_cluster == null) {
            return;
        }
        if (_pool != null) {
            _pool.release(_poolKey, _cluster);
        } else {
            ClusterPool.close(_cluster);
        }
        _cluster = null;
    }

    // ----- Document key and payload helpers -------------------------------------------------

    /**
     * Resolves the key for one input: the per-document dynamic 'id' property wins, then the
     * operation-level 'id' property. Returns null when neither is set; keys are never generated.
     */
    static String operationKey(TrackedData data, OperationContext context) {
        DynamicPropertyMap dynamic = data.getDynamicOperationProperties();
        String key = (dynamic == null) ? null : dynamic.getProperty(ID_PROPERTY);
        if (isBlank(key)) {
            key = context.getOperationProperties().getProperty(ID_PROPERTY);
        }
        return isBlank(key) ? null : key;
    }

    /**
     * Returns the client certificate from the Client Certificate field. Certificate login needs TLS,
     * so the connection string must start with couchbases://.
     *
     * @throws ConnectorException if the field is empty or the connection string does not use TLS
     */
    private static PrivateKeyStore clientCertificate(String connectionString, PropertyMap props) {
        if (!connectionString.startsWith("couchbases://")) {
            throw new ConnectorException("Certificate authentication needs a connection string that starts with couchbases:// (TLS).");
        }
        PrivateKeyStore keyStore = props.getPrivateKeyStoreProperty(CLIENT_CERTIFICATE_PROPERTY);
        if (keyStore == null) {
            throw new ConnectorException("Certificate authentication needs a client certificate in the Client Certificate field.");
        }
        return keyStore;
    }

    /** Builds the key manager the SDK uses to present the client certificate. */
    private static KeyManagerFactory keyManagerFactory(PrivateKeyStore keyStore) {
        try {
            String password = keyStore.getPassword() == null ? "" : keyStore.getPassword();
            KeyManagerFactory factory = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
            factory.init(keyStore.getKeyStore(), password.toCharArray());
            return factory;
        } catch (GeneralSecurityException e) {
            throw new ConnectorException("Could not read the client certificate: " + describe(e), e);
        }
    }

    /** Reads an input document and parses it as a JSON object. */
    static JsonObject readJsonDocument(ObjectData input) throws IOException {
        return JsonObject.fromJson(readText(input.getData()));
    }

    /** Returns the document key from the document's required string field 'id'. */
    static String documentIdFrom(JsonObject document) {
        Object raw = document.get(ID_PROPERTY);
        if (raw == null) {
            throw new IllegalArgumentException("Input document is missing the required 'id' field");
        }
        if (!(raw instanceof String) || isBlank((String) raw)) {
            throw new IllegalArgumentException("The 'id' field of the input document must be a non-empty string");
        }
        return (String) raw;
    }

    /** Structured JSON payload for a document or a row. */
    static Payload jsonPayload(String json) {
        return PayloadUtil.toPayload(json);
    }

    /**
     * Document JSON with the document key attached as a tracked property, so later shapes and
     * Process Reporting can read the key without parsing the payload.
     */
    static Payload documentPayload(OperationResponse response, String key, String json) {
        PayloadMetadata metadata = response.createMetadata();
        metadata.setTrackedProperty(TRACKED_DOCUMENT_KEY, key);
        return PayloadUtil.toPayload(json, metadata);
    }

    /**
     * Structured JSON payload describing the outcome of a write: key, CAS, and status. The key and
     * CAS are also attached as tracked properties.
     */
    static Payload resultPayload(OperationResponse response, String id, long cas, String status) {
        JsonObject body = JsonObject.create().put("id", id).put("cas", cas).put("status", status);
        PayloadMetadata metadata = response.createMetadata();
        metadata.setTrackedProperty(TRACKED_DOCUMENT_KEY, id);
        metadata.setTrackedProperty(TRACKED_CAS, String.valueOf(cas));
        return PayloadUtil.toPayload(body.toString(), metadata);
    }

    // ----- Error classification -------------------------------------------------------------

    /** True for failures that affect the whole connection rather than one document. */
    static boolean isServerLevel(Throwable e) {
        return e instanceof AuthenticationFailureException
                || e instanceof ServiceNotAvailableException
                || e instanceof TimeoutException;
    }

    /**
     * Records a failed document with an APPLICATION_ERROR result, or throws a ConnectorException
     * when the failure is server-level. Every other document in the batch is still processed.
     */
    static void failDocument(OperationResponse response, TrackedData input, Exception error) {
        failDocument(response, input, error, true);
    }

    /**
     * As above. When {@code returnApplicationErrors} is false (Return Application Error Responses
     * unchecked), the first document failure stops the operation with a ConnectorException instead.
     */
    static void failDocument(OperationResponse response, TrackedData input, Exception error,
            boolean returnApplicationErrors) {
        if (isServerLevel(error)) {
            throw serverError(error);
        }
        if (!returnApplicationErrors) {
            throw new ConnectorException("Stopped at a failed document: " + describe(error), error);
        }
        response.addResult(input, OperationStatus.APPLICATION_ERROR, statusCodeFor(error), describe(error),
                errorPayload(error));
    }

    /**
     * Records a document-level rejection that is not an exception, such as a missing key or a
     * duplicate key in the batch. Respects Return Application Error Responses like failDocument.
     */
    static void rejectDocument(OperationResponse response, TrackedData input, String statusCode,
            String errorType, String message, boolean returnApplicationErrors) {
        if (!returnApplicationErrors) {
            throw new ConnectorException("Stopped at a rejected document: " + message);
        }
        response.addResult(input, OperationStatus.APPLICATION_ERROR, statusCode, message,
                errorPayload(statusCode, errorType, message));
    }

    /** Result payload for a write where the CAS is not known, such as a transactional write. */
    static Payload statusPayload(OperationResponse response, String id, String status) {
        JsonObject body = JsonObject.create().put("id", id).put("status", status);
        PayloadMetadata metadata = response.createMetadata();
        metadata.setTrackedProperty(TRACKED_DOCUMENT_KEY, id);
        return PayloadUtil.toPayload(body.toString(), metadata);
    }

    /**
     * Structured JSON describing a document-level error, so process designers can read the reason
     * from the payload. Contains only the error type and message, never document content.
     */
    static Payload errorPayload(String statusCode, String errorType, String message) {
        JsonObject body = JsonObject.create()
                .put("status", OperationStatus.APPLICATION_ERROR.toString())
                .put("statusCode", statusCode)
                .put("error", errorType)
                .put("message", message == null ? "" : message);
        return jsonPayload(body.toString());
    }

    static Payload errorPayload(Exception error) {
        return errorPayload(statusCodeFor(error), error.getClass().getSimpleName(), error.getMessage());
    }

    /**
     * Written to the process execution log: the username and endpoint, without the password, so
     * users can see which connection a run used.
     */
    @Override
    public String generateConnectionInfo() {
        return _connectionInfo;
    }

    /** Wraps a server-level failure so it can be thrown from an operation. */
    static ConnectorException serverError(Exception error) {
        return new ConnectorException("Couchbase server error: " + describe(error), error);
    }

    static String statusCodeFor(Exception error) {
        if (error instanceof DocumentNotFoundException) {
            return "404";
        }
        if (error instanceof DocumentExistsException || error instanceof CasMismatchException) {
            return "409";
        }
        return "400";
    }

    /** Short, non-sensitive description: exception type and message only (no document content). */
    static String describe(Throwable error) {
        String message = error.getMessage();
        return error.getClass().getSimpleName() + (isBlank(message) ? "" : ": " + message);
    }

    static boolean isBlank(String value) {
        return value == null || value.trim().isEmpty();
    }

    // ----- Internals ------------------------------------------------------------------------

    private static String requiredProperty(PropertyMap props, String name) {
        String value = props.getProperty(name);
        if (isBlank(value)) {
            throw new ConnectorException("Connection property '" + name + "' is required");
        }
        return value;
    }

    private static String optionalProperty(PropertyMap props, String name, String defaultValue) {
        String value = props.getProperty(name);
        return isBlank(value) ? defaultValue : value;
    }

    private static String readText(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        int read;
        while ((read = in.read(buffer)) != -1) {
            out.write(buffer, 0, read);
        }
        return new String(out.toByteArray(), StandardCharsets.UTF_8);
    }

}

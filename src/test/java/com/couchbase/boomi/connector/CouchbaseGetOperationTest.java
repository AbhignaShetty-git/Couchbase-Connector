package com.couchbase.boomi.connector;

import com.boomi.connector.api.ObjectDefinitionRole;
import com.boomi.connector.api.OperationStatus;
import com.boomi.connector.api.OperationType;
import com.boomi.connector.testutil.ConnectorTester;
import com.boomi.connector.testutil.SimpleOperationResult;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * GET operation tests driven through {@link ConnectorTester}.
 *
 * <p>Two tests need no cluster: they assert the connector rejects bad configuration before any
 * network call. The two that read real documents run only when the test-cluster environment
 * variables are set, and are skipped otherwise, so no credentials are read from {@code .env}:
 * <pre>
 *   COUCHBASE_TEST_CONNECTION_STRING   e.g. couchbases://cb.example.com
 *   COUCHBASE_TEST_USERNAME
 *   COUCHBASE_TEST_PASSWORD
 *   COUCHBASE_TEST_BUCKET              e.g. travel-sample
 *   COUCHBASE_TEST_OBJECT_TYPE         optional, bucket.scope.collection (default travel-sample.inventory.airline)
 *   COUCHBASE_TEST_GET_KEY             optional, an existing document key (default airline_10)
 * </pre>
 */
class CouchbaseGetOperationTest {

    private static final String OBJECT_TYPE_DEFAULT = "travel-sample.inventory.airline";
    private static final String EXISTING_KEY_DEFAULT = "airline_10";

    @Test
    void rejectsMissingDocumentIdFieldBeforeAnyNetworkCall() {
        ConnectorTester tester = tester(localConnectionProps(), operationProps(null), OBJECT_TYPE_DEFAULT);

        RuntimeException e = assertThrows(RuntimeException.class,
                () -> tester.executeGetOperation("airline_10"));
        assertTrue(String.valueOf(e.getMessage()).contains("MISSING_DOCUMENT_ID_FIELD")
                        || causeChainContains(e, "Document ID Field is mandatory"),
                "expected the mandatory Document ID Field error, got: " + e);
    }

    @Test
    void rejectsMissingConnectionStringBeforeAnyNetworkCall() {
        Map<String, Object> connection = localConnectionProps();
        connection.remove(Constants.CONNECTION_STRING);
        ConnectorTester tester = tester(connection, operationProps("documentKey"), OBJECT_TYPE_DEFAULT);

        RuntimeException e = assertThrows(RuntimeException.class,
                () -> tester.executeGetOperation("airline_10"));
        assertTrue(causeChainContains(e, "Connection String must be set"),
                "expected the Connection String error, got: " + e);
    }

    @Test
    void getExistingDocumentReturnsSuccessWithJsonBody() {
        Map<String, Object> connection = clusterConnectionPropsFromEnv();
        String key = env("COUCHBASE_TEST_GET_KEY", EXISTING_KEY_DEFAULT);
        ConnectorTester tester = tester(connection, operationProps("documentKey"), objectTypeFromEnv());

        List<SimpleOperationResult> results = tester.executeGetOperation(key);

        assertEquals(1, results.size(), "one input in, one result out");
        SimpleOperationResult result = results.get(0);
        assertEquals(OperationStatus.SUCCESS, result.getStatus(), "status; message=" + result.getMessage());
        assertEquals(1, result.getPayloads().size(), "exactly one document payload");
        String body = new String(result.getPayloads().get(0), StandardCharsets.UTF_8);
        assertTrue(body.trim().startsWith("{"), "payload should be a JSON object, got: " + body);
    }

    /** Same call the Operation Import wizard makes: lists object types through the connector's Browser. */
    @Test
    void browseListsObjectTypesLikeTheImportWizard() {
        ConnectorTester tester = new ConnectorTester(new CouchbaseConnector());
        tester.setBrowseContext(OperationType.GET, clusterConnectionPropsFromEnv(), operationProps("documentKey"));
        String types = tester.browseTypes();
        System.out.println("BROWSE_OBJECT_TYPES=" + types);
        assertTrue(types != null && types.contains("travel-sample.inventory.airline"),
                "browse returned no travel-sample.inventory.airline: " + types);
    }

    /** The Query panel's Fields tab is built from the output schema, so the schema must list 'country'. */
    @Test
    void browseOffersAirlineFieldsForTheQueryPanel() {
        ConnectorTester tester = new ConnectorTester(new CouchbaseConnector());
        tester.setBrowseContext(OperationType.QUERY, clusterConnectionPropsFromEnv(), operationProps("documentKey"));
        CouchbaseBrowser browser = new CouchbaseBrowser(tester.getBrowseContext());
        String schema = browser.getObjectDefinitions(objectTypeFromEnv(),
                java.util.EnumSet.of(ObjectDefinitionRole.OUTPUT)).getDefinitions().get(0).getJsonSchema();
        System.out.println("OUTPUT_SCHEMA=" + schema);
        assertTrue(schema.contains("\"country\""), "output schema should list 'country': " + schema);
    }

    /** A query that matches nothing still returns one document saying so, so the process has something to show. */
    @Test
    void emptyQueryResultReturnsACountZeroDocument() {
        Map<String, Object> connection = clusterConnectionPropsFromEnv();
        Map<String, Object> operation = new HashMap<>();
        operation.put(Constants.QUERY_TEXT,
                "SELECT a.id FROM `travel-sample`.inventory.airline AS a WHERE a.country = \"No Such Country\"");
        ConnectorTester tester = new ConnectorTester(new CouchbaseConnector());
        tester.setOperationContext(OperationType.QUERY, connection, operation, null, null);

        List<SimpleOperationResult> results = tester.executeQueryOperation(new com.boomi.connector.api.QueryFilter());

        SimpleOperationResult result = results.get(0);
        assertEquals(OperationStatus.SUCCESS, result.getStatus(), "status; message=" + result.getMessage());
        assertEquals(1, result.getPayloads().size(), "one message document for an empty result");
        String body = new String(result.getPayloads().get(0), StandardCharsets.UTF_8);
        assertTrue(body.contains("\"count\":0"), "payload should report count 0: " + body);
    }

    /** A broken query fails with a short SQL++ message, not the server's full response. */
    @Test
    void syntaxErrorIsReportedInShortForm() {
        Map<String, Object> connection = clusterConnectionPropsFromEnv();
        Map<String, Object> operation = new HashMap<>();
        operation.put(Constants.QUERY_TEXT,
                "SELECT a.id FORM `travel-sample`.inventory.airline AS a WHERE a.country = \"United States\"");
        ConnectorTester tester = new ConnectorTester(new CouchbaseConnector());
        tester.setOperationContext(OperationType.QUERY, connection, operation, null, null);

        RuntimeException e = assertThrows(RuntimeException.class,
                () -> tester.executeQueryOperation(new com.boomi.connector.api.QueryFilter()));
        String message = String.valueOf(e.getMessage());
        System.out.println("SYNTAX_ERROR_MESSAGE=" + message);
        assertTrue(message.contains("syntax error"), "message should name the syntax error: " + message);
        assertFalse(message.contains("coreId"), "message should not carry the server response: " + message);
    }

    /** Runs the connector's own Test Connection code (the same check the GUI's Test Connection button runs). */
    @Test
    void testConnectionPassesWithTheTestCredentials() {
        ConnectorTester tester = new ConnectorTester(new CouchbaseConnector());
        tester.setBrowseContext(OperationType.GET, clusterConnectionPropsFromEnv(), operationProps("documentKey"));
        CouchbaseBrowser browser = new CouchbaseBrowser(tester.getBrowseContext());
        browser.testConnection();
    }

    @Test
    void getMissingDocumentReturnsDocumentNotFoundNotSuccess() {
        Map<String, Object> connection = clusterConnectionPropsFromEnv();
        String missingKey = "no-such-key-" + UUID.randomUUID();
        ConnectorTester tester = tester(connection, operationProps("documentKey"), objectTypeFromEnv());

        List<SimpleOperationResult> results = tester.executeGetOperation(missingKey);

        assertEquals(1, results.size());
        SimpleOperationResult result = results.get(0);
        assertEquals(OperationStatus.APPLICATION_ERROR, result.getStatus());
        assertEquals("DOCUMENT_NOT_FOUND", result.getStatusCode());
        assertFalse(result.getPayloads() != null && !result.getPayloads().isEmpty(),
                "a missing document must not produce a payload");
    }

    // ---- helpers ----

    private static ConnectorTester tester(Map<String, Object> connection, Map<String, Object> operation,
            String objectTypeId) {
        ConnectorTester tester = new ConnectorTester(new CouchbaseConnector());
        tester.setOperationContext(OperationType.GET, connection, operation, objectTypeId, null);
        return tester;
    }

    private static Map<String, Object> operationProps(String documentIdField) {
        Map<String, Object> props = new HashMap<>();
        if (documentIdField != null) {
            props.put(Constants.DOCUMENT_ID_FIELD, documentIdField);
        }
        return props;
    }

    /** Connection properties that pass config validation but never reach a server. */
    private static Map<String, Object> localConnectionProps() {
        Map<String, Object> props = new HashMap<>();
        props.put(Constants.CONNECTION_STRING, "couchbase://127.0.0.1");
        props.put(Constants.AUTH_TYPE, Constants.AUTH_USERNAME_PASSWORD);
        props.put(Constants.USERNAME, "unused");
        props.put(Constants.PASSWORD, "unused");
        props.put(Constants.BUCKET, "travel-sample");
        props.put(Constants.USE_SSL, "false");
        return props;
    }

    private static Map<String, Object> clusterConnectionPropsFromEnv() {
        String connectionString = System.getenv("COUCHBASE_TEST_CONNECTION_STRING");
        String username = System.getenv("COUCHBASE_TEST_USERNAME");
        String password = System.getenv("COUCHBASE_TEST_PASSWORD");
        String bucket = System.getenv("COUCHBASE_TEST_BUCKET");
        Assumptions.assumeTrue(notBlank(connectionString) && notBlank(username)
                        && notBlank(password) && notBlank(bucket),
                "set COUCHBASE_TEST_CONNECTION_STRING / _USERNAME / _PASSWORD / _BUCKET to run cluster tests");

        boolean tls = connectionString.trim().startsWith("couchbases://");
        Map<String, Object> props = new HashMap<>();
        props.put(Constants.CONNECTION_STRING, connectionString.trim());
        props.put(Constants.AUTH_TYPE, Constants.AUTH_USERNAME_PASSWORD);
        props.put(Constants.USERNAME, username);
        props.put(Constants.PASSWORD, password);
        props.put(Constants.BUCKET, bucket.trim());
        props.put(Constants.USE_SSL, String.valueOf(tls));
        // A cold bucket can take longer than the 2500 ms default to open; give the test cluster room.
        props.put(Constants.DEFAULT_KV_TIMEOUT_MS, "30000");
        return props;
    }

    private static String objectTypeFromEnv() {
        return env("COUCHBASE_TEST_OBJECT_TYPE", OBJECT_TYPE_DEFAULT);
    }

    private static String env(String name, String fallback) {
        String value = System.getenv(name);
        return notBlank(value) ? value.trim() : fallback;
    }

    private static boolean notBlank(String s) {
        return s != null && !s.trim().isEmpty();
    }

    private static boolean causeChainContains(Throwable t, String text) {
        for (Throwable c = t; c != null; c = c.getCause()) {
            if (String.valueOf(c.getMessage()).contains(text)) {
                return true;
            }
        }
        return false;
    }
}

package com.couchbase.boomi.connector;

import com.boomi.connector.api.BrowseContext;
import com.boomi.connector.api.ConnectionTester;
import com.boomi.connector.api.ConnectorException;
import com.boomi.connector.api.ContentType;
import com.boomi.connector.api.ObjectDefinition;
import com.boomi.connector.api.ObjectDefinitionRole;
import com.boomi.connector.api.ObjectDefinitions;
import com.boomi.connector.api.ObjectType;
import com.boomi.connector.api.ObjectTypes;
import com.boomi.connector.api.ui.BrowseField;
import com.boomi.connector.api.ui.DataType;
import com.boomi.connector.util.BaseBrowser;
import com.couchbase.client.java.Cluster;
import com.couchbase.client.java.json.JsonArray;
import com.couchbase.client.java.json.JsonObject;
import com.couchbase.client.java.kv.ExistsOptions;
import com.couchbase.client.java.query.QueryOptions;
import com.couchbase.client.java.query.QueryResult;
import com.couchbase.client.java.query.QueryScanConsistency;

import java.time.Duration;
import java.util.Collection;
import java.util.List;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Runs on the Atom at design time (Browse is never evaluated on the Boomi
 * platform itself -- see
 * docs/connector-deployment-research.md (repo root), section 4,
 * "Browse / ObjectDefinition (design-time)"). Every method here therefore
 * needs the same live cluster connection an operation would use, which is
 * why {@code requireConnectionForBrowse="true"} is set in
 * connector-descriptor.xml: without a reachable Atom + Couchbase cluster at
 * design time, Browse simply fails and the user cannot pick an object type.
 */
public class CouchbaseBrowser extends BaseBrowser implements ConnectionTester {

    private static final Logger LOG = Logger.getLogger(CouchbaseBrowser.class.getName());

    /**
     * Couchbase documents are schemaless, so the profile is deliberately a
     * passthrough "any JSON object" schema rather than a field-by-field
     * shape -- the same posture the HTTP-connector integration in the
     * platform this connector was extracted from takes, just enforced here
     * instead of left to a Groovy Data Process step.
     */
    private static final String PASSTHROUGH_JSON_SCHEMA =
            "{\"$schema\":\"http://json-schema.org/draft-04/schema#\",\"type\":\"object\",\"additionalProperties\":true}";

    public CouchbaseBrowser(BrowseContext context) {
        super(context);
    }

    @Override
    public ObjectTypes getObjectTypes() {
        Cluster cluster = clusterForBrowse();

        // system:keyspaces exposes the bucket and scope as `bucket` and `scope` (there is no bucket_id or scope_id
        // column, so filtering on bucket_id returned no rows and the Import wizard found no object types).
        // The aliases keep the KeyspaceRow mapping below unchanged.
        QueryResult result = cluster.query(
                "SELECT `bucket` AS bucket_id, `scope` AS scope_id, id AS keyspace_id FROM system:keyspaces "
                        + "WHERE `bucket` IS NOT MISSING ORDER BY `bucket`, `scope`, id",
                QueryOptions.queryOptions().scanConsistency(QueryScanConsistency.NOT_BOUNDED));

        ObjectTypes types = new ObjectTypes();
        for (JsonObject row : result.rowsAsObject()) {
            Keyspace keyspace = new KeyspaceRow(row).toKeyspace();
            types.getTypes().add(new ObjectType().withId(keyspace.id()).withLabel(keyspace.id()));
        }
        return types;
    }

    @Override
    public ObjectDefinitions getObjectDefinitions(String objectTypeId, Collection<ObjectDefinitionRole> roles) {
        Keyspace keyspace = Keyspace.parse(objectTypeId);
        Cluster cluster = clusterForBrowse();

        List<IndexMetadata> indexes = IndexMetadata.load(cluster, keyspace);
        boolean hasSecondaryIndex = indexes.stream().anyMatch(idx -> !idx.isPrimary());
        if (!hasSecondaryIndex) {
            LOG.log(Level.WARNING, "Keyspace {0} has no secondary index -- a Query operation''s filter "
                    + "will fail rather than fall back to a sequential scan unless the connector''s "
                    + "Couchbase user has been granted Query Use Sequential Scans (not recommended in "
                    + "production; see README.md, \"RBAC on the Couchbase user\").",
                    keyspace.id());
        }

        ObjectDefinitions definitions = new ObjectDefinitions();
        // The Query panel's Fields tab is built from the object's JSON schema, so the output schema describes the
        // fields of one sample document. Input stays a pass-through schema.
        String sampleSchema = sampleSchema(cluster, keyspace);
        for (ObjectDefinitionRole role : roles) {
            ObjectDefinition definition = new ObjectDefinition()
                    .withInputType(ContentType.JSON)
                    .withOutputType(ContentType.JSON)
                    .withElementName("")
                    .withJsonSchema(role == ObjectDefinitionRole.OUTPUT ? sampleSchema : PASSTHROUGH_JSON_SCHEMA);
            definitions.getDefinitions().add(definition);
        }

        // Per-document overrides: scope and collection can be set as dynamic operation properties on a document
        // (see Keyspace.forDocument). Unset values use the object type, else the connection and operation settings.
        // Bucket is not declared here: it stays on the connection.
        addOverrideableKeyspaceField(definitions, "scope", "Scope");
        addOverrideableKeyspaceField(definitions, "collection", "Collection");
        return definitions;
    }

    private static void addOverrideableKeyspaceField(ObjectDefinitions definitions, String id, String label) {
        BrowseField field = new BrowseField().withId(id).withLabel(label);
        field.setType(DataType.STRING);
        field.setOverrideable(true);
        definitions.getOperationFields().add(field);
    }

    /** A JSON schema whose properties are the top-level fields of one sample document in the keyspace. */
    private static String sampleSchema(Cluster cluster, Keyspace keyspace) {
        String from = quoted(keyspace.bucket()) + "." + quoted(keyspace.scope()) + "." + quoted(keyspace.collection());
        QueryResult result = cluster.query("SELECT t.* FROM " + from + " AS t LIMIT 1",
                QueryOptions.queryOptions().scanConsistency(QueryScanConsistency.NOT_BOUNDED));
        List<JsonObject> rows = result.rowsAsObject();
        if (rows.isEmpty()) {
            return PASSTHROUGH_JSON_SCHEMA;
        }
        JsonObject document = rows.get(0);
        JsonObject properties = JsonObject.create();
        for (String name : document.getNames()) {
            properties.put(name, JsonObject.create().put("type", jsonType(document.get(name))));
        }
        return JsonObject.create()
                .put("$schema", "http://json-schema.org/draft-04/schema#")
                .put("type", "object")
                .put("properties", properties)
                .put("additionalProperties", true)
                .toString();
    }

    private static String jsonType(Object value) {
        if (value instanceof Boolean) {
            return "boolean";
        }
        if (value instanceof Number) {
            return "number";
        }
        if (value instanceof JsonArray) {
            return "array";
        }
        if (value instanceof JsonObject) {
            return "object";
        }
        return "string";
    }

    private static String quoted(String identifier) {
        return "`" + identifier.replace("`", "``") + "`";
    }

    @Override
    public void testConnection() {
        // Local check first: bad sample JSON fails without a network call.
        validateSampleJson(getContext().getConnectionProperties().getProperty(Constants.TARGET_DOCUMENT_STRUCTURE));
        try {
            CouchbaseConnectorConfig config = CouchbaseConnectorConfig.from(getContext());
            Cluster cluster = CouchbaseClusterCache.getOrCreate(getContext(), config).cluster();
            cluster.waitUntilReady(Duration.ofSeconds(15));
            if (config.bucket() != null && !config.bucket().trim().isEmpty()) {
                // A missing Default Bucket, scope or collection would otherwise only show up at run time.
                // The bucket opens on its own schedule, which on a cloud cluster can outlast the SDK's
                // default KV timeout, so wait for the bucket first and give the check a longer timeout.
                String bucketName = config.bucket().trim();
                try {
                    cluster.bucket(bucketName).waitUntilReady(BUCKET_READY_TIMEOUT);
                } catch (Exception e) {
                    throw new ConnectorException("Bucket '" + bucketName + "' is not ready after "
                            + BUCKET_READY_TIMEOUT.getSeconds() + " seconds. Check in Couchbase that the bucket "
                            + "exists, is loaded and is healthy, and that this Runtime can reach the cluster.", e);
                }
                cluster.bucket(bucketName)
                        .scope(Constants.DEFAULT_SCOPE)
                        .collection(Constants.DEFAULT_COLLECTION)
                        .exists(CONNECTION_TEST_KEY, ExistsOptions.existsOptions().timeout(CONNECTION_TEST_TIMEOUT));
            }
        } catch (ConnectorException e) {
            throw e;
        } catch (Exception e) {
            throw ConnectorError.isAuthenticationFailure(e) ? ConnectorError.authentication(e)
                    : new ConnectorException("Could not connect to Couchbase", e);
        }
    }

    /** Key checked by Test Connection when a Default Bucket is set. It need not exist. */
    private static final String CONNECTION_TEST_KEY = "__boomi_connection_test__";

    /** How long Test Connection waits for the Default Bucket to open. */
    private static final Duration BUCKET_READY_TIMEOUT = Duration.ofSeconds(30);

    /** Timeout for the Test Connection key check, longer than the SDK's default KV timeout. */
    private static final Duration CONNECTION_TEST_TIMEOUT = Duration.ofSeconds(10);

    /**
     * Checks the Target Document Structure field. A blank value is allowed, because the field is
     * optional. Otherwise the text must be one JSON object.
     *
     * @return the parsed sample, or {@code null} when the field is blank
     * @throws ConnectorException if the text is not a valid JSON object
     */
    static JsonObject validateSampleJson(String text) {
        if (text == null || text.trim().isEmpty()) {
            return null;
        }
        try {
            return JsonObject.fromJson(text);
        } catch (RuntimeException e) {
            throw new ConnectorException(
                    "Target Document Structure must be a valid JSON object, for example {\"id\": 0, \"name\": \"\"}.", e);
        }
    }

    private Cluster clusterForBrowse() {
        CouchbaseConnectorConfig config = CouchbaseConnectorConfig.from(getContext());
        return CouchbaseClusterCache.getOrCreate(getContext(), config).cluster();
    }

    /** Small adapter so a raw system:keyspaces row can hand back a {@link Keyspace}. */
    private static final class KeyspaceRow {
        private final JsonObject row;

        KeyspaceRow(JsonObject row) {
            this.row = row;
        }

        Keyspace toKeyspace() {
            String id = String.join(".",
                    row.getString("bucket_id"), row.getString("scope_id"), row.getString("keyspace_id"));
            return Keyspace.parse(id);
        }
    }
}

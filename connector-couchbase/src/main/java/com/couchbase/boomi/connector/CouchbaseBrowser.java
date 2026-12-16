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
import com.couchbase.client.java.json.JsonObject;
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

        // Field names (bucket_id, scope_id, id) match documented
        // system:keyspaces columns for the 7.x+ collections model; verify
        // against the target server version if this comes back empty.
        QueryResult result = cluster.query(
                "SELECT bucket_id, scope_id, id AS keyspace_id FROM system:keyspaces "
                        + "WHERE bucket_id IS NOT MISSING ORDER BY bucket_id, scope_id, id",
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
        for (ObjectDefinitionRole role : roles) {
            ObjectDefinition definition = new ObjectDefinition()
                    .withInputType(ContentType.JSON)
                    .withOutputType(ContentType.JSON)
                    .withElementName("")
                    .withJsonSchema(PASSTHROUGH_JSON_SCHEMA);
            definitions.getDefinitions().add(definition);
        }

        // Per-document overrides: each of these can be set as a dynamic operation
        // property on a document (see Keyspace.resolve). Unset values fall back to
        // the object type picked at design time.
        addOverrideableKeyspaceField(definitions, "bucket", "Bucket");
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

    @Override
    public void testConnection() {
        try {
            Cluster cluster = clusterForBrowse();
            cluster.waitUntilReady(Duration.ofSeconds(15));
        } catch (Exception e) {
            throw new ConnectorException("Could not connect to Couchbase", e);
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

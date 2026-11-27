package com.yourcompany.couchbase;

import java.util.Collection;
import java.util.logging.Logger;

import com.boomi.connector.api.BrowseContext;
import com.boomi.connector.api.ConnectionTester;
import com.boomi.connector.api.ConnectorException;
import com.boomi.connector.api.ContentType;
import com.boomi.connector.api.ObjectDefinition;
import com.boomi.connector.api.ObjectDefinitionRole;
import com.boomi.connector.api.ObjectDefinitions;
import com.boomi.connector.api.ObjectType;
import com.boomi.connector.api.ObjectTypes;
import com.boomi.connector.api.OperationType;
import com.boomi.connector.util.BaseBrowser;
import com.boomi.util.LogUtil;
import com.couchbase.client.java.json.JsonObject;

/**
 * Browser for the Couchbase connection.
 *
 * <ul>
 *   <li>Test Connection: pings the cluster and checks the configured collection.</li>
 *   <li>Object types: a single "Document" type.</li>
 *   <li>Object definitions: typed JSON profiles inferred from one sample document in the configured
 *       collection, so Map shapes can show the fields. If the collection is empty, the profiles
 *       fall back to untyped JSON.</li>
 * </ul>
 */
public class CouchbaseBrowser extends BaseBrowser implements ConnectionTester {

    static final String DOCUMENT_OBJECT_TYPE = "Document";
    static final String TARGET_STRUCTURE_PROPERTY = "targetDocumentStructure";

    private static final Logger LOG = LogUtil.getLogger(CouchbaseBrowser.class);

    public CouchbaseBrowser(BrowseContext context) {
        super(context);
    }

    @Override
    public void testConnection() {
        // Check the sample document first: it is a local check, so bad JSON fails without a network call.
        validateSampleJson(getContext().getConnectionProperties().getProperty(TARGET_STRUCTURE_PROPERTY));
        try (CouchbaseConnection connection = new CouchbaseConnection(getContext())) {
            connection.verify();
        }
    }

    /**
     * Checks the "Target Document Structure (sample JSON)" connection field. A blank value is allowed,
     * because the field is optional. Otherwise the text must be one JSON object.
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

    @Override
    public ObjectTypes getObjectTypes() {
        return new ObjectTypes().withTypes(new ObjectType().withId(DOCUMENT_OBJECT_TYPE).withLabel("Document"));
    }

    @Override
    public ObjectDefinitions getObjectDefinitions(String objectTypeId, Collection<ObjectDefinitionRole> roles) {
        OperationType operation = getContext().getOperationType();
        JsonObject sample = needsSample(operation) ? sampleDocument() : null;

        ObjectDefinitions definitions = new ObjectDefinitions();
        for (ObjectDefinitionRole role : roles) {
            definitions.withDefinitions(definitionFor(role, operation, sample));
        }
        return definitions;
    }

    /** Create, Update, Retrieve and Query describe document content, so they need a sample. */
    private static boolean needsSample(OperationType operation) {
        return operation == OperationType.CREATE || operation == OperationType.UPDATE
                || operation == OperationType.GET || operation == OperationType.QUERY;
    }

    private JsonObject sampleDocument() {
        try (CouchbaseConnection connection = new CouchbaseConnection(getContext())) {
            JsonObject sample = connection.sampleDocument();
            if (sample == null) {
                LOG.warning("Collection has no documents: the profile is untyped JSON until one exists");
            }
            return sample;
        }
    }

    private static ObjectDefinition definitionFor(ObjectDefinitionRole role, OperationType operation,
            JsonObject sample) {
        ObjectDefinition definition = new ObjectDefinition();
        if (role == ObjectDefinitionRole.INPUT) {
            // Create and Update take a document; Retrieve, Delete and Query take none.
            boolean takesDocument = operation == OperationType.CREATE || operation == OperationType.UPDATE;
            definition.withInputType(takesDocument ? ContentType.JSON : ContentType.NONE);
            if (takesDocument) {
                applyDocumentSchema(definition, sample);
            }
            definition.withOutputType(ContentType.NONE);
        } else if (role == ObjectDefinitionRole.OUTPUT) {
            definition.withInputType(ContentType.NONE);
            definition.withOutputType(ContentType.JSON);
            if (operation == OperationType.GET || operation == OperationType.QUERY) {
                // Retrieve and Query return the stored document (or one row of it).
                applyDocumentSchema(definition, sample);
            } else if (operation == OperationType.CREATE || operation == OperationType.UPDATE
                    || operation == OperationType.DELETE) {
                // Write operations return the id, CAS, and status payload.
                definition.withJsonSchema(DocumentSchemaBuilder.resultSchema());
            }
        }
        return definition;
    }

    private static void applyDocumentSchema(ObjectDefinition definition, JsonObject sample) {
        if (sample != null) {
            definition.withJsonSchema(DocumentSchemaBuilder.forDocument(sample));
        }
    }
}

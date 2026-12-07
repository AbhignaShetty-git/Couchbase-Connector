package com.couchbase.boomi.connector;

import com.boomi.connector.api.TrackedData;
import com.couchbase.client.java.json.JsonObject;

import java.util.Map;

/**
 * Resolves the document key for one input, the same way for every operation.
 *
 * <p>The sources, in the order they are tried:
 * <ol>
 *   <li>The {@code id} field of the input JSON document (Create and Upsert only).</li>
 *   <li>The {@code id} dynamic operation property, which can be set per document in the shape,
 *       and otherwise the {@code id} operation field.</li>
 *   <li>The dynamic document property named by "Document ID Property" (default {@code documentKey}).</li>
 * </ol>
 * A key is never generated. If none of the sources has a value, the document fails.
 */
final class DocumentKeys {

    static final String MISSING_KEY_MESSAGE =
            "Missing document key: set the 'id' operation field, the 'id' dynamic operation property, "
                    + "or the 'id' field in the input document";

    private DocumentKeys() {
    }

    /** The 'id' field of a JSON document, or null when the document has none. */
    static String fromBody(JsonObject body) {
        if (body == null || !body.containsKey(Constants.ID)) {
            return null;
        }
        Object value = body.get(Constants.ID);
        if (value == null) {
            return null;
        }
        String key = String.valueOf(value);
        return isBlank(key) ? null : key;
    }

    /** The per-document 'id' dynamic operation property, then the 'id' operation field, or null. */
    static String fromOperation(TrackedData data, Map<String, Object> operationProps) {
        String key = null;
        if (data.getDynamicOperationProperties() != null) {
            key = data.getDynamicOperationProperties().getProperty(Constants.ID);
        }
        if (isBlank(key)) {
            Object value = operationProps.get(Constants.ID);
            key = value == null ? null : String.valueOf(value);
        }
        return isBlank(key) ? null : key.trim();
    }

    /** The dynamic document property with the given name, or null. */
    static String fromProperty(TrackedData data, String propertyName) {
        String key = data.getUserDefinedProperties().get(propertyName);
        return isBlank(key) ? null : key;
    }

    private static boolean isBlank(String value) {
        return value == null || value.trim().isEmpty();
    }
}

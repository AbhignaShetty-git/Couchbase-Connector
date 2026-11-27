package com.yourcompany.couchbase;

import java.math.BigInteger;

import com.couchbase.client.java.json.JsonArray;
import com.couchbase.client.java.json.JsonObject;

/**
 * Builds JSON Schema text for Boomi object definitions from a sample Couchbase document, so Map
 * shapes can show the document's fields. Uses the same $schema URI as the Snowflake connector.
 *
 * <p>Inference rules: JSON objects become object schemas, arrays take the type of their first
 * element, strings, booleans and numbers map to the matching JSON types (whole numbers become
 * "integer"), and null or unknown values carry no type constraint. Only the sample's fields are
 * described; a document with other fields is still valid input at runtime.
 */
final class DocumentSchemaBuilder {

    static final String SCHEMA_URI = "http://json-schema.org/schema";

    private DocumentSchemaBuilder() {
    }

    /** JSON Schema describing a document shaped like the sample. */
    static String forDocument(JsonObject sample) {
        JsonObject root = objectSchema(sample);
        root.put("$schema", SCHEMA_URI);
        return root.toString();
    }

    /** JSON Schema for the result payload of Create, Update, and Delete: id, cas, and status. */
    static String resultSchema() {
        JsonObject properties = JsonObject.create()
                .put("id", typed("string"))
                .put("cas", typed("integer"))
                .put("status", typed("string"));
        JsonObject root = JsonObject.create().put("type", "object").put("properties", properties);
        root.put("$schema", SCHEMA_URI);
        return root.toString();
    }

    private static JsonObject objectSchema(JsonObject object) {
        JsonObject properties = JsonObject.create();
        for (String name : object.getNames()) {
            properties.put(name, valueSchema(object.get(name)));
        }
        return JsonObject.create().put("type", "object").put("properties", properties);
    }

    private static JsonObject valueSchema(Object value) {
        if (value instanceof JsonObject) {
            return objectSchema((JsonObject) value);
        }
        if (value instanceof JsonArray) {
            return arraySchema((JsonArray) value);
        }
        if (value instanceof String) {
            return typed("string");
        }
        if (value instanceof Boolean) {
            return typed("boolean");
        }
        if (value instanceof Integer || value instanceof Long || value instanceof BigInteger) {
            return typed("integer");
        }
        if (value instanceof Number) {
            return typed("number");
        }
        // null or an unrecognised value: leave the type open
        return JsonObject.create();
    }

    private static JsonObject arraySchema(JsonArray array) {
        JsonObject schema = JsonObject.create().put("type", "array");
        if (array.size() > 0) {
            schema.put("items", valueSchema(array.get(0)));
        }
        return schema;
    }

    private static JsonObject typed(String type) {
        return JsonObject.create().put("type", type);
    }
}

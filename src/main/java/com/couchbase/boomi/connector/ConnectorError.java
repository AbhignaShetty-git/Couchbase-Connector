package com.couchbase.boomi.connector;

import com.boomi.connector.api.ConnectorException;
import com.couchbase.client.core.error.AuthenticationFailureException;
import com.couchbase.client.java.json.JsonObject;

/**
 * Builds the error payload the spec asks for: errorCode, errorMessage, timestamp, fieldName and
 * errorDetails, as JSON text.
 *
 * <p>Two levels. A step-level failure (a mandatory setting is blank) is thrown, and the process catches
 * it. A document-level failure (one document's data is wrong) is reported on that document only, and the
 * other documents continue.
 */
final class ConnectorError {

    private ConnectorError() {
    }

    /** A failure of one document. Its message is the JSON payload, and {@link #code} is its errorCode. */
    static final class DocumentFailure extends RuntimeException {
        private static final long serialVersionUID = 1L;
        final String code;

        DocumentFailure(String code, String json) {
            super(json);
            this.code = code;
        }
    }

    static String json(String errorCode, String errorMessage, String fieldName, String errorDetails) {
        return JsonObject.create()
                .put("errorCode", errorCode)
                .put("errorMessage", errorMessage)
                .put("timestamp", System.currentTimeMillis())
                .put("fieldName", fieldName == null ? "" : fieldName)
                .put("errorDetails", errorDetails == null ? "" : errorDetails)
                .toString();
    }

    /** A document-level failure. */
    static DocumentFailure document(String code, String message, String fieldName) {
        return new DocumentFailure(code, json(code, message, fieldName, null));
    }

    /** A step-level failure, thrown so the process can catch it. */
    static ConnectorException step(String code, String message, String fieldName) {
        return new ConnectorException(json(code, message, fieldName, null), code);
    }

    /** A step-level failure caused by a setting on the connection or the operation. */
    static ConnectorException configuration(String message) {
        return step("INVALID_CONFIGURATION", message, null);
    }

    /** A step-level configuration failure that has a cause. */
    static ConnectorException configuration(String message, Throwable cause) {
        return new ConnectorException(json("INVALID_CONFIGURATION", message, null, null), "INVALID_CONFIGURATION", cause);
    }

    /** True when Couchbase rejected the username, password or client certificate. */
    static boolean isAuthenticationFailure(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof AuthenticationFailureException) {
                return true;
            }
        }
        return false;
    }

    /** A step-level authentication failure: the connection settings are wrong, so every document would fail. */
    static ConnectorException authentication(Throwable cause) {
        return new ConnectorException(json("AUTHENTICATION_FAILED",
                "Couchbase rejected the username, password or client certificate. Check the Auth Type and the "
                        + "credentials on the connection.", "authType", String.valueOf(cause.getMessage())),
                "AUTHENTICATION_FAILED", cause);
    }

    /** Any other failure of one document, in the same payload. */
    static DocumentFailure asDocumentFailure(Throwable e) {
        if (e instanceof DocumentFailure) {
            return (DocumentFailure) e;
        }
        String code = e.getClass().getSimpleName();
        return new DocumentFailure(code, json(code, String.valueOf(e.getMessage()), null, null));
    }
}

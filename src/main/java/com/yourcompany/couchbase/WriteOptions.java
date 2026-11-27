package com.yourcompany.couchbase;

import java.util.ArrayList;
import java.util.List;

import com.boomi.connector.api.ConnectorException;
import com.boomi.connector.api.OperationContext;
import com.couchbase.client.core.msg.kv.DurabilityLevel;
import com.couchbase.client.java.json.JsonObject;
import com.couchbase.client.java.kv.MutateInSpec;
import com.couchbase.transactions.TransactionDurabilityLevel;

/**
 * Write settings shared by Create, Update and Delete: durability, CAS checks, and partial
 * (subdocument) updates. Each setting is an operation property shown in the Boomi shape.
 */
final class WriteOptions {

    /** Operation property names, matching the field ids in connector-descriptor.xml. */
    static final String DURABILITY = "durability";
    static final String CHECK_CAS = "checkCas";
    static final String PARTIAL_UPDATE = "partialUpdate";
    static final String CAS = "cas";

    /** Field inside an input document that carries its CAS when Check CAS is on for Update. */
    static final String CAS_FIELD = "cas";

    static final String DURABILITY_DEFAULT = "majority";

    static final String KV_TIMEOUT = "kvTimeout";
    static final String RETURN_APPLICATION_ERRORS = "returnApplicationErrors";
    static final String REJECT_DUPLICATE_KEYS = "rejectDuplicateKeys";
    static final String TREAT_EXISTING_AS_UPSERT = "treatExistingAsUpsert";
    static final String USE_TRANSACTION = "useTransaction";
    static final String TRANSACTION_TIMEOUT = "transactionTimeout";

    static final int KV_TIMEOUT_DEFAULT = 10;
    static final int TRANSACTION_TIMEOUT_DEFAULT = 120;

    private WriteOptions() {
    }

    /**
     * Maps the Durability Level setting to the Couchbase enum. A blank value means the default,
     * majority. Anything else that is not a known level is rejected before any document is written.
     *
     * @throws ConnectorException if the value is not a known durability level
     */
    static DurabilityLevel durabilityFrom(String value) {
        if (isBlank(value)) {
            return DurabilityLevel.MAJORITY;
        }
        switch (value.trim()) {
            case "none":
                return DurabilityLevel.NONE;
            case "majority":
                return DurabilityLevel.MAJORITY;
            case "majorityAndPersist":
                return DurabilityLevel.MAJORITY_AND_PERSIST_TO_ACTIVE;
            case "persistToMajority":
                return DurabilityLevel.PERSIST_TO_MAJORITY;
            default:
                throw new ConnectorException("Durability Level must be none, majority, majorityAndPersist "
                        + "or persistToMajority. Got '" + value + "'.");
        }
    }

    /**
     * Maps the Durability Level to the level used by transactions. Transactions take their own
     * durability setting, so the same choice is applied to the whole transaction.
     */
    static TransactionDurabilityLevel transactionDurabilityFrom(DurabilityLevel level) {
        switch (level) {
            case NONE:
                return TransactionDurabilityLevel.NONE;
            case MAJORITY:
                return TransactionDurabilityLevel.MAJORITY;
            case MAJORITY_AND_PERSIST_TO_ACTIVE:
                return TransactionDurabilityLevel.MAJORITY_AND_PERSIST_TO_ACTIVE;
            case PERSIST_TO_MAJORITY:
                return TransactionDurabilityLevel.PERSIST_TO_MAJORITY;
            default:
                throw new ConnectorException("Unsupported durability level for transactions: " + level);
        }
    }

    /** Reads a true/false operation property. A missing value counts as false. */
    static boolean flag(OperationContext context, String name) {
        return Boolean.parseBoolean(context.getOperationProperties().getProperty(name));
    }

    /**
     * Parses a CAS value typed into an operation property (used by Delete with Check CAS on).
     *
     * @throws ConnectorException if the value is blank or not a number
     */
    static long casFrom(String text) {
        if (isBlank(text)) {
            throw new ConnectorException("Check CAS is on, so the CAS property must be set to the document's CAS value.");
        }
        try {
            return Long.parseLong(text.trim());
        } catch (NumberFormatException e) {
            throw new ConnectorException("CAS must be a whole number. Got '" + text + "'.");
        }
    }

    /**
     * Builds one subdocument upsert per top-level field of the input document. Only these fields
     * change; the rest of the stored document is left alone. Field names with dots or brackets are
     * treated as paths, so they are not supported here.
     */
    static List<MutateInSpec> partialSpecs(JsonObject document) {
        List<MutateInSpec> specs = new ArrayList<>();
        for (String name : document.getNames()) {
            specs.add(MutateInSpec.upsert(name, document.get(name)));
        }
        if (specs.isEmpty()) {
            throw new ConnectorException("Partial update needs at least one field in the input document.");
        }
        return specs;
    }

    /**
     * Reads the KV Timeout setting in seconds. A blank value means the default (10 seconds). The value
     * must be a whole number greater than 0.
     *
     * @throws ConnectorException if the value is not a whole number greater than 0
     */
    static int kvTimeoutFrom(String text) {
        return positiveSeconds(text, KV_TIMEOUT_DEFAULT, "KV Timeout");
    }

    /**
     * Reads the Transaction Timeout setting in seconds. A blank value means the default (120 seconds).
     *
     * @throws ConnectorException if the value is not a whole number greater than 0
     */
    static int transactionTimeoutFrom(String text) {
        return positiveSeconds(text, TRANSACTION_TIMEOUT_DEFAULT, "Transaction Timeout");
    }

    private static int positiveSeconds(String text, int defaultValue, String label) {
        if (isBlank(text)) {
            return defaultValue;
        }
        try {
            int seconds = Integer.parseInt(text.trim());
            if (seconds > 0) {
                return seconds;
            }
        } catch (NumberFormatException e) {
            // fall through to the error below
        }
        throw new ConnectorException(label + " must be a whole number of seconds greater than 0. Got '" + text + "'.");
    }

    /**
     * Records a key in the batch and reports whether it was already seen. Used by Reject Duplicate
     * Keys: the second and later documents with the same key are rejected.
     */
    static boolean isDuplicate(java.util.Set<String> seenKeys, String key) {
        return !seenKeys.add(key);
    }

    private static boolean isBlank(String value) {
        return value == null || value.trim().isEmpty();
    }
}

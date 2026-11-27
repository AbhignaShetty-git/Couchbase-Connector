package com.yourcompany.couchbase;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import com.boomi.connector.api.ConnectorException;
import com.boomi.connector.api.ObjectData;
import com.boomi.connector.api.OperationContext;
import com.boomi.connector.api.OperationResponse;
import com.boomi.connector.api.OperationStatus;
import com.boomi.connector.api.UpdateRequest;
import com.boomi.connector.util.BaseUpdateOperation;
import com.couchbase.client.core.msg.kv.DurabilityLevel;
import com.couchbase.client.java.Collection;
import com.couchbase.client.java.json.JsonObject;
import com.couchbase.client.java.kv.MutateInOptions;
import com.couchbase.client.java.kv.MutateInResult;
import com.couchbase.client.java.kv.MutationResult;
import com.couchbase.client.java.kv.ReplaceOptions;
import com.couchbase.transactions.TransactionGetResult;

/**
 * Update: changes an existing document. The key comes from the 'id' operation property (or its
 * dynamic document property). A missing document fails with APPLICATION_ERROR (404).
 *
 * <ul>
 *   <li>Default: replaces the whole document with the input document.</li>
 *   <li>Partial Update: changes only the top-level fields in the input document.</li>
 *   <li>Check CAS: rejects the write (409) if the document changed since it was read. The CAS value
 *       comes from the input document's 'cas' field, which is removed before the write.</li>
 *   <li>Reject Duplicate Keys, Return Application Error Responses, KV Timeout, and Use Transaction work
 *       as on Create. Partial Update and Check CAS are not available with Use Transaction.</li>
 * </ul>
 */
public class UpdateOperation extends BaseUpdateOperation {

    protected UpdateOperation(OperationContext context) {
        super(context);
    }

    @Override
    protected void executeUpdate(UpdateRequest request, OperationResponse response) {
        OperationContext context = getContext();
        DurabilityLevel durability = WriteOptions.durabilityFrom(
                context.getOperationProperties().getProperty(WriteOptions.DURABILITY));
        boolean checkCas = WriteOptions.flag(context, WriteOptions.CHECK_CAS);
        boolean partial = WriteOptions.flag(context, WriteOptions.PARTIAL_UPDATE);
        boolean returnErrors = WriteOptions.flag(context, WriteOptions.RETURN_APPLICATION_ERRORS);
        boolean rejectDuplicates = WriteOptions.flag(context, WriteOptions.REJECT_DUPLICATE_KEYS);
        boolean useTransaction = WriteOptions.flag(context, WriteOptions.USE_TRANSACTION);
        int kvTimeout = WriteOptions.kvTimeoutFrom(context.getOperationProperties().getProperty(WriteOptions.KV_TIMEOUT));

        List<ObjectData> inputs = new ArrayList<>();
        for (ObjectData input : request) {
            inputs.add(input);
        }

        if (useTransaction && (partial || checkCas)) {
            throw new ConnectorException("Partial Update and Check CAS cannot be combined with Use Transaction. "
                    + "Turn off Use Transaction, or turn off these two settings.");
        }

        try (CouchbaseConnection connection = new CouchbaseConnection(context, kvTimeout)) {
            Collection collection = connection.collection();

            if (useTransaction) {
                int transactionTimeout = WriteOptions.transactionTimeoutFrom(
                        context.getOperationProperties().getProperty(WriteOptions.TRANSACTION_TIMEOUT));
                TransactionalBatch.run(connection, response, inputs,
                        WriteOptions.transactionDurabilityFrom(durability), transactionTimeout, kvTimeout, returnErrors,
                        (ctx, input, seenKeys) -> {
                            String key = CouchbaseConnection.operationKey(input, context);
                            if (key == null) {
                                throw new IllegalArgumentException(CouchbaseConnection.MISSING_KEY_MESSAGE);
                            }
                            if (rejectDuplicates && WriteOptions.isDuplicate(seenKeys, key)) {
                                throw new IllegalArgumentException("Duplicate key in this batch: " + key);
                            }
                            JsonObject document = CouchbaseConnection.readJsonDocument((ObjectData) input);
                            TransactionGetResult current = ctx.get(collection, key);
                            ctx.replace(current, document);
                            return new TransactionalBatch.Outcome(key, "updated");
                        });
                return;
            }

            ReplaceOptions replaceOptions = ReplaceOptions.replaceOptions().durability(durability);
            MutateInOptions mutateInOptions = MutateInOptions.mutateInOptions().durability(durability);
            Set<String> seenKeys = new HashSet<>();
            for (ObjectData input : inputs) {
                try {
                    String key = CouchbaseConnection.operationKey(input, context);
                    if (key == null) {
                        CouchbaseConnection.rejectDocument(response, input, "400", "MissingDocumentKey",
                                CouchbaseConnection.MISSING_KEY_MESSAGE, returnErrors);
                        continue;
                    }
                    if (rejectDuplicates && WriteOptions.isDuplicate(seenKeys, key)) {
                        CouchbaseConnection.rejectDocument(response, input, "409", "DuplicateKey",
                                "Duplicate key in this batch: " + key, returnErrors);
                        continue;
                    }
                    JsonObject document = CouchbaseConnection.readJsonDocument(input);
                    Long expectedCas = checkCas ? takeExpectedCas(document) : null;

                    MutationResult result = partial
                            ? partialUpdate(collection, key, document, mutateInOptions, expectedCas)
                            : replaceDocument(collection, key, document, replaceOptions, expectedCas);

                    response.addResult(input, OperationStatus.SUCCESS, "200", "Document updated",
                            CouchbaseConnection.resultPayload(response, key, result.cas(), "updated"));
                } catch (Exception e) {
                    CouchbaseConnection.failDocument(response, input, e, returnErrors);
                }
            }
        }
    }

    /** Removes the 'cas' field from the document and returns its value. */
    private static long takeExpectedCas(JsonObject document) {
        Object raw = document.get(WriteOptions.CAS_FIELD);
        if (!(raw instanceof Number)) {
            throw new IllegalArgumentException("Check CAS is on, but the input document has no numeric 'cas' field");
        }
        document.removeKey(WriteOptions.CAS_FIELD);
        return ((Number) raw).longValue();
    }

    private static MutationResult replaceDocument(Collection collection, String key, JsonObject document,
            ReplaceOptions options, Long expectedCas) {
        ReplaceOptions withCas = expectedCas == null ? options : options.cas(expectedCas);
        return collection.replace(key, document, withCas);
    }

    private static MutateInResult partialUpdate(Collection collection, String key, JsonObject document,
            MutateInOptions options, Long expectedCas) {
        MutateInOptions withCas = expectedCas == null ? options : options.cas(expectedCas);
        return collection.mutateIn(key, WriteOptions.partialSpecs(document), withCas);
    }
}

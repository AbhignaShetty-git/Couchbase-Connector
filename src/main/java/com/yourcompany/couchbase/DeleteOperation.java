package com.yourcompany.couchbase;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import com.boomi.connector.api.DeleteRequest;
import com.boomi.connector.api.ObjectIdData;
import com.boomi.connector.api.OperationContext;
import com.boomi.connector.api.OperationResponse;
import com.boomi.connector.api.OperationStatus;
import com.boomi.connector.util.BaseDeleteOperation;
import com.couchbase.client.core.msg.kv.DurabilityLevel;
import com.couchbase.client.java.Collection;
import com.couchbase.client.java.kv.MutationResult;
import com.couchbase.client.java.kv.RemoveOptions;
import com.couchbase.transactions.TransactionGetResult;

/**
 * Delete: removes one document per input, addressed by the 'id' operation property (or its dynamic
 * document property). A missing document fails with APPLICATION_ERROR (404).
 *
 * <ul>
 *   <li>Check CAS: rejects the delete (409) unless the document's CAS still matches the 'cas'
 *       operation property.</li>
 *   <li>Reject Duplicate Keys, Return Application Error Responses, KV Timeout, and Use Transaction work
 *       as on Create. Check CAS is not available with Use Transaction.</li>
 * </ul>
 */
public class DeleteOperation extends BaseDeleteOperation {

    protected DeleteOperation(OperationContext context) {
        super(context);
    }

    @Override
    protected void executeDelete(DeleteRequest request, OperationResponse response) {
        OperationContext context = getContext();
        DurabilityLevel durability = WriteOptions.durabilityFrom(
                context.getOperationProperties().getProperty(WriteOptions.DURABILITY));
        boolean checkCas = WriteOptions.flag(context, WriteOptions.CHECK_CAS);
        boolean returnErrors = WriteOptions.flag(context, WriteOptions.RETURN_APPLICATION_ERRORS);
        boolean rejectDuplicates = WriteOptions.flag(context, WriteOptions.REJECT_DUPLICATE_KEYS);
        boolean useTransaction = WriteOptions.flag(context, WriteOptions.USE_TRANSACTION);
        int kvTimeout = WriteOptions.kvTimeoutFrom(context.getOperationProperties().getProperty(WriteOptions.KV_TIMEOUT));

        if (useTransaction && checkCas) {
            throw new com.boomi.connector.api.ConnectorException(
                    "Check CAS cannot be combined with Use Transaction. Turn off one of them.");
        }

        List<ObjectIdData> inputs = new ArrayList<>();
        for (ObjectIdData input : request) {
            inputs.add(input);
        }

        RemoveOptions removeOptions = RemoveOptions.removeOptions().durability(durability);
        if (checkCas) {
            removeOptions = removeOptions.cas(WriteOptions.casFrom(
                    context.getOperationProperties().getProperty(WriteOptions.CAS)));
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
                            TransactionGetResult current = ctx.get(collection, key);
                            ctx.remove(current);
                            return new TransactionalBatch.Outcome(key, "deleted");
                        });
                return;
            }

            Set<String> seenKeys = new HashSet<>();
            for (ObjectIdData input : inputs) {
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
                    MutationResult result = collection.remove(key, removeOptions);
                    response.addResult(input, OperationStatus.SUCCESS, "200", "Document deleted",
                            CouchbaseConnection.resultPayload(response, key, result.cas(), "deleted"));
                } catch (Exception e) {
                    CouchbaseConnection.failDocument(response, input, e, returnErrors);
                }
            }
        }
    }
}

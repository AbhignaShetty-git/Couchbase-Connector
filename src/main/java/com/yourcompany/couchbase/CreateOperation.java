package com.yourcompany.couchbase;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import com.boomi.connector.api.ObjectData;
import com.boomi.connector.api.OperationContext;
import com.boomi.connector.api.OperationResponse;
import com.boomi.connector.api.OperationStatus;
import com.boomi.connector.api.UpdateRequest;
import com.boomi.connector.util.BaseUpdateOperation;
import com.couchbase.client.core.error.DocumentExistsException;
import com.couchbase.client.core.msg.kv.DurabilityLevel;
import com.couchbase.client.java.Collection;
import com.couchbase.client.java.json.JsonObject;
import com.couchbase.client.java.kv.InsertOptions;
import com.couchbase.client.java.kv.MutationResult;
import com.couchbase.client.java.kv.ReplaceOptions;
import com.couchbase.transactions.TransactionGetResult;

/**
 * Create: inserts each input document. The key is read from the document's 'id' field.
 *
 * <ul>
 *   <li>Durability Level: how many copies must confirm the write before it counts as saved.</li>
 *   <li>Treat Already-Existing as Upsert: if the key exists, replace the document instead of failing.</li>
 *   <li>Reject Duplicate Keys: a second document with the same key in the same batch is rejected.</li>
 *   <li>Return Application Error Responses: see CouchbaseConnection.failDocument.</li>
 *   <li>KV Timeout: how long one write may wait before it fails.</li>
 *   <li>Use Transaction: the whole batch is written in one transaction, or none of it is.</li>
 * </ul>
 */
public class CreateOperation extends BaseUpdateOperation {

    protected CreateOperation(OperationContext context) {
        super(context);
    }

    @Override
    protected void executeUpdate(UpdateRequest request, OperationResponse response) {
        OperationContext context = getContext();
        DurabilityLevel durability = WriteOptions.durabilityFrom(
                context.getOperationProperties().getProperty(WriteOptions.DURABILITY));
        boolean returnErrors = WriteOptions.flag(context, WriteOptions.RETURN_APPLICATION_ERRORS);
        boolean rejectDuplicates = WriteOptions.flag(context, WriteOptions.REJECT_DUPLICATE_KEYS);
        boolean upsertExisting = WriteOptions.flag(context, WriteOptions.TREAT_EXISTING_AS_UPSERT);
        boolean useTransaction = WriteOptions.flag(context, WriteOptions.USE_TRANSACTION);
        int kvTimeout = WriteOptions.kvTimeoutFrom(context.getOperationProperties().getProperty(WriteOptions.KV_TIMEOUT));

        List<ObjectData> inputs = new ArrayList<>();
        for (ObjectData input : request) {
            inputs.add(input);
        }

        try (CouchbaseConnection connection = new CouchbaseConnection(context, kvTimeout)) {
            Collection collection = connection.collection();

            if (useTransaction) {
                int transactionTimeout = WriteOptions.transactionTimeoutFrom(
                        context.getOperationProperties().getProperty(WriteOptions.TRANSACTION_TIMEOUT));
                TransactionalBatch.run(connection, response, inputs,
                        WriteOptions.transactionDurabilityFrom(durability), transactionTimeout, kvTimeout, returnErrors,
                        (ctx, input, seenKeys) -> {
                            JsonObject document = CouchbaseConnection.readJsonDocument((ObjectData) input);
                            String key = CouchbaseConnection.documentIdFrom(document);
                            if (rejectDuplicates && WriteOptions.isDuplicate(seenKeys, key)) {
                                throw new IllegalArgumentException("Duplicate key in this batch: " + key);
                            }
                            if (upsertExisting) {
                                Optional<TransactionGetResult> existing = ctx.getOptional(collection, key);
                                if (existing.isPresent()) {
                                    ctx.replace(existing.get(), document);
                                    return new TransactionalBatch.Outcome(key, "updated");
                                }
                            }
                            ctx.insert(collection, key, document);
                            return new TransactionalBatch.Outcome(key, "created");
                        });
                return;
            }

            InsertOptions insertOptions = InsertOptions.insertOptions().durability(durability);
            ReplaceOptions replaceOptions = ReplaceOptions.replaceOptions().durability(durability);
            Set<String> seenKeys = new HashSet<>();
            for (ObjectData input : inputs) {
                try {
                    JsonObject document = CouchbaseConnection.readJsonDocument(input);
                    String key = CouchbaseConnection.documentIdFrom(document);
                    if (rejectDuplicates && WriteOptions.isDuplicate(seenKeys, key)) {
                        CouchbaseConnection.rejectDocument(response, input, "409", "DuplicateKey",
                                "Duplicate key in this batch: " + key, returnErrors);
                        continue;
                    }
                    MutationResult result;
                    String status;
                    try {
                        result = collection.insert(key, document, insertOptions);
                        status = "created";
                    } catch (DocumentExistsException e) {
                        if (!upsertExisting) {
                            throw e;
                        }
                        result = collection.replace(key, document, replaceOptions);
                        status = "updated";
                    }
                    String code = "created".equals(status) ? "201" : "200";
                    response.addResult(input, OperationStatus.SUCCESS, code, "Document " + status,
                            CouchbaseConnection.resultPayload(response, key, result.cas(), status));
                } catch (Exception e) {
                    CouchbaseConnection.failDocument(response, input, e, returnErrors);
                }
            }
        }
    }
}

package com.couchbase.boomi.connector;

import com.boomi.connector.api.DeleteRequest;
import com.boomi.connector.api.ObjectIdData;
import com.boomi.connector.api.OperationContext;
import com.boomi.connector.api.OperationResponse;
import com.boomi.connector.api.OperationStatus;
import com.boomi.connector.util.BaseDeleteOperation;
import com.couchbase.client.core.error.DocumentNotFoundException;
import com.couchbase.client.core.msg.kv.DurabilityLevel;
import com.couchbase.client.java.Cluster;
import com.couchbase.client.java.Collection;
import com.couchbase.client.java.ReactiveCollection;
import com.couchbase.client.java.kv.RemoveOptions;
import com.couchbase.client.java.transactions.TransactionGetResult;
import com.couchbase.client.java.transactions.config.TransactionOptions;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * KV remove by document key, same bounded-concurrency batching as
 * {@link CouchbaseUpsertOperation}.
 *
 * <p>A CDC delete is naturally replayed (a crashed process, an at-least-once
 * source): removing a key that is already gone is not really a failure. The
 * "Treat Already-Deleted as Success" operation field (default on) makes that
 * idempotent instead of reporting APPLICATION_ERROR on every retry -- see
 * DocumentNotFoundException in the research doc's "Retryable vs terminal
 * exceptions" note, which classifies it as terminal / caller-decides rather
 * than something the SDK retries for you.
 */
public class CouchbaseDeleteOperation extends BaseDeleteOperation {

    protected CouchbaseDeleteOperation(OperationContext context) {
        super(context);
    }

    @Override
    protected void executeDelete(DeleteRequest request, OperationResponse response) {
        Logger logger = response.getLogger();
        Map<String, Object> operationProps = getContext().getOperationProperties();

        DurabilityLevel durability = CouchbaseConnectorConfig.durabilityLevel(operationProps);
        Duration timeout = CouchbaseConnectorConfig.kvTimeout(operationProps);
        int concurrency = CouchbaseConnectorConfig.batchConcurrency(operationProps);
        boolean treatMissingAsSuccess = CouchbaseConnectorConfig.treatMissingAsSuccess(operationProps);

        boolean transactional = CouchbaseConnectorConfig.useTransaction(operationProps);
        String documentIdField = CouchbaseConnectorConfig.documentIdField(operationProps);

        CouchbaseConnectorConfig config = CouchbaseConnectorConfig.from(getContext());
        Cluster cluster = CouchbaseClusterCache.getOrCreate(getContext(), config).cluster();

        // Group the batch by target keyspace, keeping arrival order inside each group
        // (see CouchbaseWriteOperation for why that is enough).
        Map<String, Keyspace> keyspaces = new LinkedHashMap<>();
        Map<String, List<ObjectIdData>> groups = new LinkedHashMap<>();
        for (ObjectIdData input : request) {
            Keyspace keyspace = Keyspace.resolve(getContext().getObjectTypeId(), input);
            keyspaces.putIfAbsent(keyspace.id(), keyspace);
            groups.computeIfAbsent(keyspace.id(), id -> new ArrayList<>()).add(input);
        }

        for (Map.Entry<String, List<ObjectIdData>> group : groups.entrySet()) {
            Keyspace keyspace = keyspaces.get(group.getKey());
            Collection blocking = cluster.bucket(keyspace.bucket())
                    .scope(keyspace.scope())
                    .collection(keyspace.collection());
            ReactiveCollection collection = blocking.reactive();
            List<ObjectIdData> inputs = group.getValue();

            if (transactional) {
                // One transaction per keyspace, not one for the whole batch.
                runTransactional(cluster, blocking, inputs, documentIdField, durability,
                        CouchbaseConnectorConfig.transactionTimeout(operationProps),
                        treatMissingAsSuccess, response, logger);
                continue;
            }

            RemoveOptions options = RemoveOptions.removeOptions()
                    .durability(durability)
                    .timeout(timeout);

            List<Outcome> outcomes = Flux.fromIterable(inputs)
                    .flatMap(input -> removeOne(collection, input, documentIdField, options), concurrency)
                    .collectList()
                    .block(timeout.plus(timeout).plusSeconds(5));

            if (outcomes == null) {
                throw new IllegalStateException("Delete batch produced no result (unexpected)");
            }
            for (Outcome outcome : outcomes) {
                if (outcome.error == null) {
                    response.addEmptyResult(outcome.input, OperationStatus.SUCCESS, "OK", "Deleted " + documentKey(outcome.input, documentIdField));
                } else if (treatMissingAsSuccess && outcome.error instanceof DocumentNotFoundException) {
                    response.addEmptyResult(outcome.input, OperationStatus.SUCCESS, "OK",
                            "Already absent: " + documentKey(outcome.input, documentIdField));
                } else {
                    logger.log(Level.WARNING, "Delete failed for document " + outcome.input.getObjectId(), outcome.error);
                    response.addEmptyResult(outcome.input, OperationStatus.APPLICATION_ERROR,
                            outcome.error.getClass().getSimpleName(), String.valueOf(outcome.error.getMessage()));
                }
            }
        }
    }

    private Mono<Outcome> removeOne(ReactiveCollection collection, ObjectIdData input,
            String documentIdField, RemoveOptions options) {
        String key;
        try {
            key = documentKey(input, documentIdField);
        } catch (RuntimeException e) {
            return Mono.just(new Outcome(input, e));
        }
        return collection.remove(key, options)
                .thenReturn(new Outcome(input, null))
                .onErrorResume(e -> Mono.just(new Outcome(input, e)));
    }

    /**
     * The key to remove: the Dynamic Document Property named by "Document ID
     * Property" if it is set, otherwise Boomi's own object id for the document.
     *
     * <p>The DDP is checked first so DELETE takes its key exactly the way
     * CREATE/UPDATE/UPSERT do -- the operation has always ADVERTISED a
     * "Document ID Property" field, and reading only getObjectId() meant that
     * field silently did nothing while carrying a label promising otherwise.
     * getObjectId() remains the fallback so a shape that feeds object ids the
     * platform's own way keeps working.
     */
    private static String documentKey(ObjectIdData input, String documentIdField) {
        String fromProperty = input.getUserDefinedProperties().get(documentIdField);
        if (fromProperty != null && !fromProperty.trim().isEmpty()) {
            return fromProperty;
        }
        String objectId = input.getObjectId();
        if (objectId == null || objectId.trim().isEmpty()) {
            throw new IllegalStateException(
                    "Missing document key: set the '" + documentIdField + "' dynamic document property "
                            + "before this Delete shape, or supply an object id");
        }
        return objectId;
    }

    /**
     * All-or-nothing delete: one transaction for the whole batch, so a failure
     * on the last key un-deletes the ones before it. Sequential by necessity --
     * a TransactionAttemptContext is not safe to drive from several threads, so
     * Batch Concurrency does not apply here. See CouchbaseWriteOperation's
     * class javadoc for the full list of what transactional mode trades away.
     */
    private void runTransactional(Cluster cluster, Collection collection, List<ObjectIdData> inputs,
            String documentIdField, DurabilityLevel durability, Duration transactionTimeout,
            boolean treatMissingAsSuccess, OperationResponse response, Logger logger) {

        TransactionOptions options = TransactionOptions.transactionOptions()
                .durabilityLevel(durability)
                .timeout(transactionTimeout);

        try {
            cluster.transactions().run(ctx -> {
                for (ObjectIdData input : inputs) {
                    String id = documentKey(input, documentIdField);
                    TransactionGetResult existing;
                    try {
                        existing = ctx.get(collection, id);
                    } catch (DocumentNotFoundException notFound) {
                        // Same idempotence rule as the default path, but it has
                        // to be decided INSIDE the attempt: letting this escape
                        // would roll back the keys already removed in this
                        // batch, so a replay would fail the whole delete rather
                        // than the one key that had already gone.
                        if (treatMissingAsSuccess) {
                            continue;
                        }
                        throw notFound;
                    }
                    ctx.remove(existing);
                }
            }, options);
        } catch (RuntimeException e) {
            logger.log(Level.WARNING, "Transactional delete batch of " + inputs.size()
                    + " document(s) did not commit", e);
            for (ObjectIdData input : inputs) {
                response.addEmptyResult(input, OperationStatus.APPLICATION_ERROR,
                        e.getClass().getSimpleName(), String.valueOf(e.getMessage()));
            }
            return;
        }

        for (ObjectIdData input : inputs) {
            response.addEmptyResult(input, OperationStatus.SUCCESS, "OK",
                    "Deleted " + documentKey(input, documentIdField) + " (committed with " + inputs.size()
                            + " document(s) in one transaction)");
        }
    }

    private static final class Outcome {
        final ObjectIdData input;
        final Throwable error;

        Outcome(ObjectIdData input, Throwable error) {
            this.input = input;
            this.error = error;
        }
    }
}

package com.couchbase.boomi.connector;

import com.boomi.connector.api.DeleteRequest;
import com.boomi.connector.api.ObjectIdData;
import com.boomi.connector.api.OperationContext;
import com.boomi.connector.api.OperationResponse;
import com.boomi.connector.api.OperationStatus;
import com.boomi.connector.api.Payload;
import com.boomi.connector.api.PayloadMetadata;
import com.boomi.connector.api.TrackedData;
import com.boomi.connector.util.BaseDeleteOperation;
import com.boomi.connector.util.PayloadUtil;
import com.couchbase.client.core.error.DocumentNotFoundException;
import com.couchbase.client.core.msg.kv.DurabilityLevel;
import com.couchbase.client.core.retry.RetryStrategy;
import com.couchbase.client.java.Cluster;
import com.couchbase.client.java.ReactiveCollection;
import com.couchbase.client.java.json.JsonObject;
import com.couchbase.client.java.kv.RemoveOptions;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * KV remove. The key is the Object ID entered for the step. Document ID Field names the key field in the
 * stored JSON. Each document gets its own outcome.
 */
public class CouchbaseDeleteOperation extends BaseDeleteOperation {

    protected CouchbaseDeleteOperation(OperationContext context) {
        super(context);
    }

    @Override
    protected void executeDelete(DeleteRequest request, OperationResponse response) {
        Logger logger = response.getLogger();
        Map<String, Object> operationProps = getContext().getOperationProperties();

        Object configuredField = operationProps.get(Constants.DOCUMENT_ID_FIELD);
        String documentIdField = configuredField == null ? null : String.valueOf(configuredField).trim();
        if (documentIdField == null || documentIdField.isEmpty()) {
            throw ConnectorError.step("MISSING_DOCUMENT_ID_FIELD",
                    "Document ID Field is mandatory: name the field in the stored JSON that holds the document key.",
                    "documentIdField");
        }

        CouchbaseConnectorConfig config = CouchbaseConnectorConfig.from(getContext());
        DurabilityLevel durability = CouchbaseConnectorConfig.durabilityLevel(operationProps);
        Duration timeout = CouchbaseConnectorConfig.kvTimeout(operationProps, config);
        int concurrency = CouchbaseConnectorConfig.batchConcurrency(operationProps);
        boolean treatMissingAsSuccess = CouchbaseConnectorConfig.treatMissingAsSuccess(operationProps);
        RetryStrategy retry = CouchbaseConnectorConfig.operationRetryStrategy(operationProps, config);

        Cluster cluster = CouchbaseClusterCache.getOrCreate(getContext(), config).cluster();
        String operationScope = CouchbaseConnectorConfig.operationScope(operationProps);
        String operationCollection = CouchbaseConnectorConfig.operationCollection(operationProps);

        RemoveOptions options = RemoveOptions.removeOptions()
                .durability(durability)
                .timeout(timeout)
                .retryStrategy(retry);

        List<ObjectIdData> inputs = new ArrayList<ObjectIdData>();
        for (ObjectIdData input : request) {
            inputs.add(input);
        }

        List<Outcome> outcomes = Flux.fromIterable(inputs)
                .flatMap(input -> removeOne(
                        collectionFor(cluster, input, config, operationScope, operationCollection),
                        input, options, treatMissingAsSuccess), concurrency)
                .collectList()
                .block(timeout.plus(timeout).plusSeconds(5));
        if (outcomes == null) {
            throw new IllegalStateException("Delete batch produced no result (unexpected)");
        }

        for (Outcome outcome : outcomes) {
            if (outcome.error != null && ConnectorError.isAuthenticationFailure(outcome.error)) {
                throw ConnectorError.authentication(outcome.error);
            }
        }
        if (!treatMissingAsSuccess) {
            for (Outcome outcome : outcomes) {
                if (outcome.error instanceof DocumentNotFoundException) {
                    throw ConnectorError.step("KEY_NOT_FOUND",
                            "Delete found no document with this key: " + outcome.documentKey, "objectId");
                }
            }
        }
        for (Outcome outcome : outcomes) {
            if (outcome.error != null) {
                ConnectorError.DocumentFailure failure = ConnectorError.asDocumentFailure(outcome.error);
                logger.log(Level.WARNING, failure.getMessage());
                response.addEmptyResult(outcome.input, OperationStatus.APPLICATION_ERROR, failure.code,
                        failure.getMessage());
            } else if (outcome.alreadyAbsent) {
                response.addEmptyResult(outcome.input, OperationStatus.SUCCESS, "OK",
                        "Already absent: " + outcome.documentKey);
            } else {
                response.addResult(outcome.input, OperationStatus.SUCCESS, "200",
                        "Deleted " + outcome.documentKey,
                        resultPayload(response, outcome.documentKey, outcome.cas));
            }
        }
    }

    /** The collection one document is removed from: its own dynamic override, else the operation's settings. */
    private ReactiveCollection collectionFor(Cluster cluster, TrackedData input, CouchbaseConnectorConfig config,
            String scope, String collection) {
        Keyspace keyspace = Keyspace.forDocument(getContext().getObjectTypeId(), config, scope, collection, input);
        return cluster.bucket(keyspace.bucket())
                .scope(keyspace.scope())
                .collection(keyspace.collection())
                .reactive();
    }

    private Mono<Outcome> removeOne(ReactiveCollection collection, ObjectIdData input, RemoveOptions options,
            boolean treatMissingAsSuccess) {
        return Mono.defer(() -> {
            String key;
            try {
                key = keyFor(input);
            } catch (RuntimeException e) {
                return Mono.just(new Outcome(input, "(unknown)", null, false, e));
            }
            return collection.remove(key, options)
                    .map(result -> new Outcome(input, key, result.cas(), false, null))
                    .onErrorResume(e -> {
                        if (treatMissingAsSuccess && e instanceof DocumentNotFoundException) {
                            return Mono.just(new Outcome(input, key, null, true, null));
                        }
                        return Mono.just(new Outcome(input, key, null, false, e));
                    });
        });
    }

    /** The key is the Object ID entered for this step. */
    private static String keyFor(ObjectIdData input) {
        String key = input.getObjectId();
        if (key == null || key.trim().isEmpty()) {
            throw ConnectorError.document("MISSING_DOCUMENT_KEY", DocumentKeys.MISSING_KEY_MESSAGE, "objectId");
        }
        return key.trim();
    }

    private static Payload resultPayload(OperationResponse response, String id, Long cas) {
        long value = cas == null ? 0L : cas;
        JsonObject body = JsonObject.create().put("id", id).put("cas", value).put("status", "deleted");
        PayloadMetadata metadata = response.createMetadata();
        metadata.setTrackedProperty("documentKey", id);
        metadata.setTrackedProperty("cas", String.valueOf(value));
        return PayloadUtil.toPayload(body.toString(), metadata);
    }

    private static final class Outcome {
        final ObjectIdData input;
        final String documentKey;
        final Long cas;
        final boolean alreadyAbsent;
        final Throwable error;

        Outcome(ObjectIdData input, String documentKey, Long cas, boolean alreadyAbsent, Throwable error) {
            this.input = input;
            this.documentKey = documentKey;
            this.cas = cas;
            this.alreadyAbsent = alreadyAbsent;
            this.error = error;
        }
    }
}

package com.couchbase.boomi.connector;

import com.boomi.connector.api.ConnectorException;
import com.boomi.connector.api.ObjectData;
import com.boomi.connector.api.TrackedData;
import com.boomi.connector.api.OperationContext;
import com.boomi.connector.api.OperationResponse;
import com.boomi.connector.api.OperationStatus;
import com.boomi.connector.api.Payload;
import com.boomi.connector.api.PayloadMetadata;
import com.boomi.connector.api.UpdateRequest;
import com.boomi.connector.util.PayloadUtil;
import com.boomi.connector.util.SizeLimitedUpdateOperation;
import com.couchbase.client.core.error.DocumentExistsException;
import com.couchbase.client.core.error.DocumentNotFoundException;
import com.couchbase.client.core.msg.kv.DurabilityLevel;
import com.couchbase.client.core.retry.RetryStrategy;
import com.couchbase.client.java.Cluster;
import com.couchbase.client.java.Collection;
import com.couchbase.client.java.ReactiveCollection;
import com.couchbase.client.java.json.JsonObject;
import com.couchbase.client.java.kv.InsertOptions;
import com.couchbase.client.java.kv.RemoveOptions;
import com.couchbase.client.java.kv.ReplaceOptions;
import com.couchbase.client.java.kv.UpsertOptions;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Shared machinery for CREATE / UPDATE / UPSERT, and for the mutation chosen per document by Infer
 * Mutation From Property. The operations differ in the KV verb and in which mismatch they treat
 * as an error (see {@link MutationKind}). Key resolution, batching and result reporting are the
 * same, so they live here once.
 *
 * <p>Each document is written on its own, with bounded concurrency (Batch Concurrency). The
 * connector gives no ordering guarantee between documents, including two changes to the same key:
 * the order of changes comes from the source system. Each document gets its own outcome.
 * Return Application Errors decides whether one failed document stops the rest of the batch.
 *
 * <p>Infer Mutation From Property disables the duplicate-key check, because a change feed can carry
 * several changes for the same key in one batch.
 */
abstract class CouchbaseWriteOperation extends SizeLimitedUpdateOperation {

    private static final String CAS_FIELD = "cas";

    private final MutationKind kind;

    protected CouchbaseWriteOperation(OperationContext context, MutationKind kind) {
        super(context);
        this.kind = kind;
    }

    @Override
    protected void executeSizeLimitedUpdate(UpdateRequest request, OperationResponse response) {
        Logger logger = response.getLogger();
        Map<String, Object> props = getContext().getOperationProperties();

        CouchbaseConnectorConfig config = CouchbaseConnectorConfig.from(getContext());
        Object configuredField = props.get(Constants.DOCUMENT_ID_FIELD);
        String documentIdField = configuredField == null ? null : String.valueOf(configuredField).trim();
        if (documentIdField == null || documentIdField.isEmpty()) {
            throw ConnectorError.step("MISSING_DOCUMENT_ID_FIELD",
                    "Document ID Field is mandatory: name the field in the JSON document that holds the document key.",
                    "documentIdField");
        }
        DurabilityLevel durability = CouchbaseConnectorConfig.durabilityLevel(props);
        Duration timeout = CouchbaseConnectorConfig.kvTimeout(props, config);
        Duration expiry = CouchbaseConnectorConfig.expiry(props);
        int concurrency = CouchbaseConnectorConfig.batchConcurrency(props);
        String inferFrom = CouchbaseConnectorConfig.inferMutationFrom(props);
        // The Infer operation carries the Mutation Type Document Property Name setting. A plain Upsert does not.
        // If the setting is there but blank, the operation is Infer with no name, which must fail the whole step.
        if (props.containsKey(Constants.INFER_MUTATION_FROM) && inferFrom == null) {
            throw ConnectorError.step("MISSING_MUTATION_PROPERTY_NAME",
                    "Mutation Type Document Property Name is mandatory for Infer from Document Property: name the "
                            + "dynamic document property that holds each document's operation.",
                    "inferMutationFrom");
        }
        boolean missingDeleteIsSuccess = CouchbaseConnectorConfig.treatMissingAsSuccess(props);
        boolean existingCreateIsUpsert = CouchbaseConnectorConfig.treatExistingAsUpsert(props);
        boolean rejectDuplicates = CouchbaseConnectorConfig.flag(props, Constants.REJECT_DUPLICATE_KEYS, false);
        boolean returnErrors = CouchbaseConnectorConfig.flag(props, Constants.RETURN_APPLICATION_ERRORS, false);
        boolean checkCas = CouchbaseConnectorConfig.flag(props, Constants.CHECK_CAS, false);
        boolean raiseOnExists = CouchbaseConnectorConfig.flag(props, Constants.RAISE_ON_KEY_ALREADY_EXISTS, false);
        boolean raiseOnNotFound = CouchbaseConnectorConfig.flag(props, Constants.RAISE_ON_KEY_NOT_FOUND, false);

        RetryStrategy retry = CouchbaseConnectorConfig.operationRetryStrategy(props, config);
        Cluster cluster = CouchbaseClusterCache.getOrCreate(getContext(), config).cluster();
        String operationScope = CouchbaseConnectorConfig.operationScope(props);
        String operationCollection = CouchbaseConnectorConfig.operationCollection(props);

        List<ObjectData> inputs = new ArrayList<ObjectData>();
        for (ObjectData input : request) {
            inputs.add(input);
        }

        // Parse everything before any write. Each document gets its key, its mutation and its body
        // here. The batch is size-limited by SizeLimitedUpdateOperation, so holding the bodies is bounded.
        List<Resolved> docs = new ArrayList<Resolved>(inputs.size());
        List<Outcome> rejected = new ArrayList<Outcome>();
        Set<String> seenKeys = new HashSet<String>();
        for (ObjectData input : inputs) {
            try {
                MutationKind applied = resolveKind(input, inferFrom);
                JsonObject body = JsonObject.fromJson(readAll(input));
                String key = keyFor(body, documentIdField);

                if (rejectDuplicates && inferFrom == null && !seenKeys.add(key)) {
                    rejected.add(new Outcome(input, key, applied, null,
                            new IllegalStateException("Duplicate key in this batch: " + key)));
                    continue;
                }

                boolean hasCas = false;
                long cas = 0L;
                if (applied == MutationKind.UPDATE && checkCas) {
                    Object value = body.get(CAS_FIELD);
                    if (value == null) {
                        throw new IllegalStateException("Check CAS is on, so the input document needs a 'cas' field.");
                    }
                    cas = CouchbaseConnectorConfig.casValue(String.valueOf(value));
                    body.removeKey(CAS_FIELD);
                    hasCas = true;
                }
                ReactiveCollection docCollection = collectionFor(cluster, input, config, operationScope, operationCollection);
                docs.add(new Resolved(input, key, applied, body, hasCas, cas, docCollection));
            } catch (RuntimeException | IOException e) {
                rejected.add(new Outcome(input, "(unknown)", kind, null, e));
            }
        }

        List<Outcome> outcomes = runConcurrent(docs, durability, timeout, concurrency,
                missingDeleteIsSuccess, existingCreateIsUpsert, returnErrors, retry, expiry);
        List<Outcome> all = new ArrayList<Outcome>(outcomes);
        all.addAll(rejected);
        for (Outcome outcome : all) {
            if (outcome.error != null && ConnectorError.isAuthenticationFailure(outcome.error)) {
                throw ConnectorError.authentication(outcome.error);
            }
        }
        if (raiseOnNotFound) {
            for (Outcome outcome : all) {
                if (outcome.applied == MutationKind.DELETE && outcome.error instanceof DocumentNotFoundException) {
                    throw ConnectorError.step("KEY_NOT_FOUND",
                            "Delete found no document with this key: " + outcome.documentKey, "documentIdField");
                }
            }
        }
        if (raiseOnExists) {
            for (Outcome outcome : all) {
                if (outcome.applied == MutationKind.CREATE && outcome.error instanceof DocumentExistsException) {
                    throw ConnectorError.step("KEY_ALREADY_EXISTS",
                            "Insert found a key that already exists: " + outcome.documentKey, "documentIdField");
                }
            }
        }

        for (Outcome outcome : all) {
            if (outcome.error == null) {
                response.addResult(outcome.input, OperationStatus.SUCCESS, "200",
                        outcome.applied.pastTense() + " " + outcome.documentKey,
                        resultPayload(response, outcome.documentKey, outcome.cas, outcome.applied.pastTense()));
            } else {
                ConnectorError.DocumentFailure failure = ConnectorError.asDocumentFailure(outcome.error);
                logger.log(Level.WARNING, failure.getMessage());
                response.addEmptyResult(outcome.input, OperationStatus.APPLICATION_ERROR, failure.code,
                        failure.getMessage());
            }
        }
    }

    /** The collection one document is written to: its own dynamic override, else the operation's settings. */
    private ReactiveCollection collectionFor(Cluster cluster, TrackedData input, CouchbaseConnectorConfig config,
            String scope, String collection) {
        Keyspace keyspace = Keyspace.forDocument(getContext().getObjectTypeId(), config, scope, collection, input);
        return cluster.bucket(keyspace.bucket())
                .scope(keyspace.scope())
                .collection(keyspace.collection())
                .reactive();
    }

    // ---- independent writes, per-document outcome ---------------------------

    private List<Outcome> runConcurrent(List<Resolved> docs,
            DurabilityLevel durability, Duration timeout, int concurrency, boolean missingDeleteIsSuccess,
            boolean existingCreateIsUpsert, boolean returnErrors, RetryStrategy retry, Duration expiry) {

        AtomicBoolean failed = new AtomicBoolean(false);
        InsertOptions insertOptions = InsertOptions.insertOptions().durability(durability).timeout(timeout)
                .retryStrategy(retry).expiry(expiry);
        UpsertOptions upsertOptions = UpsertOptions.upsertOptions().durability(durability).timeout(timeout)
                .retryStrategy(retry).expiry(expiry);
        RemoveOptions removeOptions = RemoveOptions.removeOptions().durability(durability).timeout(timeout).retryStrategy(retry);

        // No ordering between documents is required, so every document is a separate task, with
        // at most `concurrency` in flight at once.
        List<Outcome> outcomes = Flux.fromIterable(docs)
                .flatMap(r -> writeOne(r.collection, r, durability, timeout, missingDeleteIsSuccess,
                        existingCreateIsUpsert, returnErrors, failed, insertOptions, upsertOptions, removeOptions, retry,
                        expiry),
                        concurrency)
                .collectList()
                // reactor requires an explicit block() to bridge back into
                // Boomi's synchronous executeSizeLimitedUpdate contract
                .block(timeout.plus(timeout).plusSeconds(5));

        if (outcomes == null) {
            throw new IllegalStateException(kind + " batch produced no result (unexpected)");
        }
        return outcomes;
    }

    private Mono<Outcome> writeOne(ReactiveCollection collection, Resolved r, DurabilityLevel durability,
            Duration timeout, boolean missingDeleteIsSuccess, boolean existingCreateIsUpsert,
            boolean returnErrors, AtomicBoolean failed,
            InsertOptions insertOptions, UpsertOptions upsertOptions, RemoveOptions removeOptions,
            RetryStrategy retry, Duration expiry) {

        return Mono.defer(() -> {
            Mono<Long> write = mutation(collection, r, durability, timeout, missingDeleteIsSuccess,
                    existingCreateIsUpsert, insertOptions, upsertOptions, removeOptions, retry, expiry);
            return write
                    .map(cas -> new Outcome(r.input, r.key, r.kind, cas, null))
                    .defaultIfEmpty(new Outcome(r.input, r.key, r.kind, 0L, null))
                    // CasMismatchException / DurabilityAmbiguousException map to a per-document error,
                    // not a batch failure. The SDK has already exhausted transparent retries by the time
                    // an error reaches here.
                    .onErrorResume(e -> Mono.just(new Outcome(r.input, r.key, r.kind, null, e)));
        });
    }

    /** The KV call for one document, producing the new CAS. */
    private static Mono<Long> mutation(ReactiveCollection collection, Resolved r, DurabilityLevel durability,
            Duration timeout, boolean missingDeleteIsSuccess, boolean existingCreateIsUpsert,
            InsertOptions insertOptions, UpsertOptions upsertOptions, RemoveOptions removeOptions,
            RetryStrategy retry, Duration expiry) {

        final String key = r.key;
        final JsonObject body = r.body;
        Mono<Long> write;
        switch (r.kind) {
            case CREATE:
                write = collection.insert(key, body, insertOptions).map(res -> res.cas());
                if (existingCreateIsUpsert) {
                    // A replayed insert landing on the key its own earlier run created. Upsert rather
                    // than swallow the error: swallowing would leave the document at whatever the earlier
                    // run wrote.
                    write = write.onErrorResume(DocumentExistsException.class,
                            e -> collection.upsert(key, body, upsertOptions).map(res -> res.cas()));
                }
                break;
            case UPDATE:
                ReplaceOptions options = ReplaceOptions.replaceOptions()
                        .durability(durability).timeout(timeout).retryStrategy(retry).expiry(expiry);
                if (r.hasCas) {
                    options = options.cas(r.cas);
                }
                write = collection.replace(key, body, options).map(res -> res.cas());
                break;
            case DELETE:
                write = collection.remove(key, removeOptions).map(res -> res.cas());
                if (missingDeleteIsSuccess) {
                    // Removing a key that is already gone is not a failure for a replayed CDC delete.
                    write = write.onErrorResume(DocumentNotFoundException.class, e -> Mono.empty());
                }
                break;
            default:
                write = collection.upsert(key, body, upsertOptions).map(res -> res.cas());
                break;
        }
        return write;
    }

    /** The shape's own operation, unless a change-type property overrides it per document. */
    private MutationKind resolveKind(ObjectData input, String inferFrom) {
        if (inferFrom == null) {
            return kind;
        }
        String raw = input.getUserDefinedProperties().get(inferFrom);
        MutationKind inferred = MutationKind.fromChangeType(raw);
        if (inferred == null) {
            boolean blank = raw == null || raw.trim().isEmpty();
            throw ConnectorError.document(blank ? "MISSING_MUTATION_TYPE" : "INVALID_MUTATION_TYPE",
                    "Mutation Type Document Property '" + inferFrom + "' is "
                            + (blank ? "empty" : "'" + raw + "'") + ". Expected INSERT, UPSERT, REPLACE or DELETE.",
                    inferFrom);
        }
        return inferred;
    }

    /** The key for one document: the value of the Document ID Field in its JSON body. */
    private static String keyFor(JsonObject body, String documentIdField) {
        Object value = body.get(documentIdField);
        if (value == null || String.valueOf(value).trim().isEmpty()) {
            throw ConnectorError.document("MISSING_DOCUMENT_KEY",
                    "Document ID Field '" + documentIdField + "' is missing or empty in this document, so there is no document key.",
                    documentIdField);
        }
        return String.valueOf(value).trim();
    }

    // ---- result payloads, with the key and CAS as tracked properties ------

    private static Payload resultPayload(OperationResponse response, String id, long cas, String status) {
        JsonObject body = JsonObject.create().put("id", id).put("cas", cas).put("status", status);
        PayloadMetadata metadata = response.createMetadata();
        metadata.setTrackedProperty("documentKey", id);
        metadata.setTrackedProperty("cas", String.valueOf(cas));
        return PayloadUtil.toPayload(body.toString(), metadata);
    }

    private static byte[] readAll(ObjectData input) throws IOException {
        try (InputStream in = input.getData()) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[8 * 1024];
            int n;
            while ((n = in.read(buffer)) >= 0) {
                out.write(buffer, 0, n);
            }
            return out.toByteArray();
        }
    }

    /** A document with its key, mutation and body decided before any write. */
    private static final class Resolved {
        final ObjectData input;
        final String key;
        final MutationKind kind;
        /** Null for a DELETE, which carries no body. */
        final JsonObject body;
        final boolean hasCas;
        final long cas;
        /** The collection this document is written to (its own keyspace, possibly overridden per document). */
        final ReactiveCollection collection;

        Resolved(ObjectData input, String key, MutationKind kind, JsonObject body, boolean hasCas, long cas,
                ReactiveCollection collection) {
            this.collection = collection;
            this.input = input;
            this.key = key;
            this.kind = kind;
            this.body = body;
            this.hasCas = hasCas;
            this.cas = cas;
        }
    }

    private static final class Outcome {
        final ObjectData input;
        final String documentKey;
        /** What was actually applied. May differ per document when inferring. */
        final MutationKind applied;
        final Long cas;
        final Throwable error;

        Outcome(ObjectData input, String documentKey, MutationKind applied, Long cas, Throwable error) {
            this.input = input;
            this.documentKey = documentKey;
            this.applied = applied;
            this.cas = cas;
            this.error = error;
        }
    }
}

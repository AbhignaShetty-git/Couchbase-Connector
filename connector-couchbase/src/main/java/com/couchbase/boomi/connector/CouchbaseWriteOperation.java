package com.couchbase.boomi.connector;

import com.boomi.connector.api.ObjectData;
import com.boomi.connector.api.OperationContext;
import com.boomi.connector.api.OperationResponse;
import com.boomi.connector.api.OperationStatus;
import com.boomi.connector.api.UpdateRequest;
import com.boomi.connector.util.SizeLimitedUpdateOperation;
import com.couchbase.client.core.error.DocumentExistsException;
import com.couchbase.client.core.error.DocumentNotFoundException;
import com.couchbase.client.core.msg.kv.DurabilityLevel;
import com.couchbase.client.java.Cluster;
import com.couchbase.client.java.Collection;
import com.couchbase.client.java.ReactiveCollection;
import com.couchbase.client.java.json.JsonObject;
import com.couchbase.client.java.kv.InsertOptions;
import com.couchbase.client.java.kv.MutationResult;
import com.couchbase.client.java.kv.RemoveOptions;
import com.couchbase.client.java.kv.ReplaceOptions;
import com.couchbase.client.java.kv.UpsertOptions;
import com.couchbase.client.java.transactions.TransactionGetResult;
import com.couchbase.client.java.transactions.config.TransactionOptions;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Shared machinery for CREATE / UPDATE / UPSERT. The three differ only in the
 * KV verb and in which mismatch they treat as an error (see {@link
 * MutationKind}); batching, key extraction, body parsing and result reporting
 * are identical, so they live here once.
 *
 * <p><b>Two execution modes, and they are not interchangeable.</b>
 *
 * <p>Default (non-transactional) is the reactive bounded-concurrency batch from
 * docs/connector-deployment-research.md (repo root), section 6, with a
 * per-document outcome: one bad document in a batch of a hundred does not fail
 * the other ninety-nine (section 4, "Update operation contract & partial batch
 * results"). Writes land independently and a failure part-way through leaves
 * the earlier ones applied.
 *
 * <p>With "Use Transaction" on, the whole batch runs inside ONE Couchbase
 * distributed ACID transaction. That buys all-or-nothing -- a failure on
 * document ninety-nine rolls back the other ninety-eight -- and costs the
 * things that make the default fast and forgiving:
 *
 * <ul>
 *   <li><b>Partial success stops existing.</b> Every document in the batch gets
 *       the same verdict, because that is what atomic means. The per-document
 *       error detail the default mode reports is replaced by one transaction
 *       failure repeated across the batch.</li>
 *   <li><b>Writes are sequential.</b> A TransactionAttemptContext is not safe
 *       to drive from several threads, so Batch Concurrency is ignored here.
 *       A large batch is correspondingly slower.</li>
 *   <li><b>The batch must fit in one transaction.</b> Couchbase transactions
 *       hold their staged writes until commit; a very large batch is a long,
 *       lock-heavy transaction and a bigger rollback. Keep batches modest when
 *       this is on.</li>
 *   <li><b>Durability moves.</b> It is a property of the transaction, not of
 *       each KV call, so the Durability Level field is applied via
 *       TransactionOptions instead of per-operation options.</li>
 * </ul>
 */
abstract class CouchbaseWriteOperation extends SizeLimitedUpdateOperation {

    private final MutationKind kind;

    protected CouchbaseWriteOperation(OperationContext context, MutationKind kind) {
        super(context);
        this.kind = kind;
    }

    @Override
    protected void executeSizeLimitedUpdate(UpdateRequest request, OperationResponse response) {
        Logger logger = response.getLogger();
        Map<String, Object> props = getContext().getOperationProperties();

        String documentIdField = CouchbaseConnectorConfig.documentIdField(props);
        DurabilityLevel durability = CouchbaseConnectorConfig.durabilityLevel(props);
        Duration timeout = CouchbaseConnectorConfig.kvTimeout(props);
        int concurrency = CouchbaseConnectorConfig.batchConcurrency(props);
        boolean transactional = CouchbaseConnectorConfig.useTransaction(props);
        String inferFrom = CouchbaseConnectorConfig.inferMutationFrom(props);
        boolean missingDeleteIsSuccess = CouchbaseConnectorConfig.treatMissingAsSuccess(props);
        boolean existingCreateIsUpsert = CouchbaseConnectorConfig.treatExistingAsUpsert(props);

        CouchbaseConnectorConfig config = CouchbaseConnectorConfig.from(getContext());
        Cluster cluster = CouchbaseClusterCache.getOrCreate(getContext(), config).cluster();

        // Group the batch by target keyspace. Arrival order is kept inside each
        // group, so writes to the same key still run in order; a key only exists
        // inside its own collection, so groups never need to be ordered together.
        Map<String, Keyspace> keyspaces = new LinkedHashMap<String, Keyspace>();
        Map<String, List<ObjectData>> groups = new LinkedHashMap<String, List<ObjectData>>();
        for (ObjectData input : request) {
            Keyspace keyspace = Keyspace.resolve(getContext().getObjectTypeId(), input);
            keyspaces.putIfAbsent(keyspace.id(), keyspace);
            groups.computeIfAbsent(keyspace.id(), id -> new ArrayList<ObjectData>()).add(input);
        }

        for (Map.Entry<String, List<ObjectData>> group : groups.entrySet()) {
            Keyspace keyspace = keyspaces.get(group.getKey());
            Collection collection = cluster.bucket(keyspace.bucket())
                    .scope(keyspace.scope())
                    .collection(keyspace.collection());
            List<ObjectData> inputs = group.getValue();

            if (transactional) {
                // One transaction per keyspace: a batch that spans keyspaces commits
                // once for each of them, not as a single all-or-nothing unit.
                runTransactional(cluster, collection, inputs, documentIdField, inferFrom,
                        missingDeleteIsSuccess, existingCreateIsUpsert, durability,
                        CouchbaseConnectorConfig.transactionTimeout(props), response, logger);
            } else {
                runConcurrent(collection.reactive(), inputs, documentIdField, inferFrom,
                        missingDeleteIsSuccess, existingCreateIsUpsert, durability, timeout,
                        concurrency, response, logger);
            }
        }
    }

    // ---- default mode: independent writes, per-document outcome ------------

    private void runConcurrent(ReactiveCollection collection, List<ObjectData> inputs,
            String documentIdField, String inferFrom, boolean missingDeleteIsSuccess,
            boolean existingCreateIsUpsert, DurabilityLevel durability, Duration timeout,
            int concurrency, OperationResponse response, Logger logger) {

        InsertOptions insertOptions = InsertOptions.insertOptions().durability(durability).timeout(timeout);
        ReplaceOptions replaceOptions = ReplaceOptions.replaceOptions().durability(durability).timeout(timeout);
        UpsertOptions upsertOptions = UpsertOptions.upsertOptions().durability(durability).timeout(timeout);
        RemoveOptions removeOptions = RemoveOptions.removeOptions().durability(durability).timeout(timeout);

        // Order matters WITHIN a key and does not ACROSS keys.
        //
        // A CDC batch routinely carries several changes for the same row --
        // insert then update then delete -- and firing those concurrently
        // applies them in whatever order the event loop happens to finish. That
        // is not a theoretical race: a batch of c,u,d for one key, run flat out,
        // reliably leaves the row present with its pre-update body, because the
        // delete and the update both lose to the insert.
        //
        // So: group by document key, run each key's changes in order with
        // concatMap, and keep the bounded concurrency ACROSS keys, where there
        // is no ordering constraint to honour. Throughput is unchanged for the
        // normal case of one change per key.
        //
        // Grouping is done in plain Java rather than with Reactor's groupBy
        // because groupBy deadlocks when the number of distinct groups exceeds
        // the flatMap concurrency -- which is precisely the shape of a large
        // CDC batch.
        Map<String, List<Resolved>> byKey = new LinkedHashMap<String, List<Resolved>>();
        List<Outcome> rejected = new ArrayList<Outcome>();
        for (ObjectData input : inputs) {
            try {
                Resolved r = new Resolved(input, documentKey(input, documentIdField),
                        resolveKind(input, inferFrom));
                List<Resolved> bucket = byKey.get(r.key);
                if (bucket == null) {
                    bucket = new ArrayList<Resolved>();
                    byKey.put(r.key, bucket);
                }
                bucket.add(r);
            } catch (RuntimeException e) {
                rejected.add(new Outcome(input, "(unknown)", kind, e));
            }
        }

        List<Outcome> outcomes = Flux.fromIterable(byKey.values())
                .flatMap(sameKey -> Flux.fromIterable(sameKey)
                        .concatMap(r -> writeOne(collection, r, missingDeleteIsSuccess,
                                existingCreateIsUpsert, insertOptions, replaceOptions,
                                upsertOptions, removeOptions)),
                        concurrency)
                .collectList()
                // reactor requires an explicit block() to bridge back into
                // Boomi's synchronous executeSizeLimitedUpdate contract
                .block(timeout.plus(timeout).plusSeconds(5));

        if (outcomes == null) {
            throw new IllegalStateException(kind + " batch produced no result (unexpected)");
        }
        outcomes = new ArrayList<Outcome>(outcomes);
        outcomes.addAll(rejected);
        for (Outcome outcome : outcomes) {
            if (outcome.error == null) {
                response.addEmptyResult(outcome.input, OperationStatus.SUCCESS, "OK",
                        outcome.applied.pastTense() + " " + outcome.documentKey);
            } else {
                logger.log(Level.WARNING,
                        outcome.applied + " failed for document " + outcome.documentKey, outcome.error);
                response.addEmptyResult(outcome.input, OperationStatus.APPLICATION_ERROR,
                        outcome.error.getClass().getSimpleName(),
                        String.valueOf(outcome.error.getMessage()));
            }
        }
    }

    private Mono<Outcome> writeOne(ReactiveCollection collection, Resolved r,
            boolean missingDeleteIsSuccess, boolean existingCreateIsUpsert,
            InsertOptions insertOptions, ReplaceOptions replaceOptions,
            UpsertOptions upsertOptions, RemoveOptions removeOptions) {
        final ObjectData input = r.input;
        final String key = r.key;
        final MutationKind resolved = r.kind;
        final JsonObject body;
        try {
            // A delete carries no body worth parsing, and a CDC tombstone
            // frequently has none at all -- parsing it anyway would fail the
            // document for the wrong reason. Parsed here rather than up front so
            // a large batch does not hold every body in memory at once.
            body = resolved == MutationKind.DELETE ? null : JsonObject.fromJson(readAll(input));
        } catch (RuntimeException | IOException e) {
            return Mono.just(new Outcome(input, key, resolved, e));
        }

        Mono<MutationResult> write;
        switch (resolved) {
            case CREATE:
                write = collection.insert(key, body, insertOptions);
                break;
            case UPDATE:
                write = collection.replace(key, body, replaceOptions);
                break;
            case DELETE:
                write = collection.remove(key, removeOptions);
                break;
            default:
                write = collection.upsert(key, body, upsertOptions);
                break;
        }
        if (resolved == MutationKind.CREATE && existingCreateIsUpsert) {
            // A replayed insert landing on the key its own earlier run created.
            // Upsert rather than swallow the error: swallowing would leave the
            // document at whatever the earlier run wrote, which is only the same
            // thing if nothing changed in between.
            write = write.onErrorResume(DocumentExistsException.class,
                    e -> collection.upsert(key, body, upsertOptions));
        }
        if (resolved == MutationKind.DELETE && missingDeleteIsSuccess) {
            // Removing a key that is already gone is not a failure for a
            // replayed CDC delete -- same rule CouchbaseDeleteOperation applies.
            write = write.onErrorResume(DocumentNotFoundException.class, e -> Mono.empty());
        }
        return write.thenReturn(new Outcome(input, key, resolved, null))
                // CasMismatchException / DurabilityAmbiguousException are the
                // "caller must decide" terminal exceptions this connector maps
                // to a per-document APPLICATION_ERROR rather than failing the
                // whole batch -- see the research doc's "Retryable vs terminal
                // exceptions" note. The SDK's BestEffortRetryStrategy has
                // already exhausted transparent retries (e.g.
                // TemporaryFailureException) by the time we see anything here.
                // A delete that resolved to "already absent" completes empty,
                // so thenReturn never fires; defaultIfEmpty supplies the success.
                .defaultIfEmpty(new Outcome(input, key, resolved, null))
                .onErrorResume(e -> Mono.just(new Outcome(input, key, resolved, e)));
    }

    /** The shape's own operation, unless a change-type property overrides it per document. */
    private MutationKind resolveKind(ObjectData input, String inferFrom) {
        if (inferFrom == null) {
            return kind;
        }
        String raw = input.getUserDefinedProperties().get(inferFrom);
        MutationKind inferred = MutationKind.fromChangeType(raw);
        if (inferred == null) {
            throw new IllegalStateException("Cannot infer the mutation for this document: dynamic "
                    + "document property '" + inferFrom + "' was "
                    + (raw == null || raw.trim().isEmpty() ? "not set" : "'" + raw + "'")
                    + ". Expected a CDC change type: c/create, u/update, d/delete, r/read.");
        }
        return inferred;
    }

    // ---- transactional mode: one attempt for the whole batch ---------------

    private void runTransactional(Cluster cluster, Collection collection, List<ObjectData> inputs,
            String documentIdField, String inferFrom, boolean missingDeleteIsSuccess,
            boolean existingCreateIsUpsert, DurabilityLevel durability,
            Duration transactionTimeout, OperationResponse response, Logger logger) {

        // Parse everything BEFORE opening the transaction. A malformed body is
        // the caller's mistake, not a reason to start an attempt and roll it
        // back -- and failing here keeps the all-or-nothing contract honest
        // without touching the cluster at all.
        List<Parsed> parsed = new ArrayList<Parsed>(inputs.size());
        for (ObjectData input : inputs) {
            try {
                MutationKind applied = resolveKind(input, inferFrom);
                parsed.add(new Parsed(input, documentKey(input, documentIdField), applied,
                        applied == MutationKind.DELETE ? null : JsonObject.fromJson(readAll(input))));
            } catch (RuntimeException | IOException e) {
                logger.log(Level.WARNING, "Transactional " + kind
                        + " batch rejected before it started: unreadable document", e);
                failAll(inputs, response, e.getClass().getSimpleName(),
                        "Batch not attempted: " + e.getMessage());
                return;
            }
        }

        TransactionOptions options = TransactionOptions.transactionOptions()
                .durabilityLevel(durability)
                .timeout(transactionTimeout);

        try {
            cluster.transactions().run(ctx -> {
                for (Parsed doc : parsed) {
                    switch (doc.applied) {
                        case CREATE:
                            if (existingCreateIsUpsert) {
                                // Same replay rule as the concurrent path. Decided
                                // inside the attempt so a replayed insert does not
                                // roll back the rest of the batch with it.
                                TransactionGetResult already;
                                try {
                                    already = ctx.get(collection, doc.key);
                                } catch (DocumentNotFoundException absent) {
                                    already = null;
                                }
                                if (already == null) {
                                    ctx.insert(collection, doc.key, doc.body);
                                } else {
                                    ctx.replace(already, doc.body);
                                }
                            } else {
                                ctx.insert(collection, doc.key, doc.body);
                            }
                            break;
                        case UPDATE:
                            ctx.replace(ctx.get(collection, doc.key), doc.body);
                            break;
                        case DELETE:
                            // Decided INSIDE the attempt: letting a missing key
                            // escape would roll back the rest of the batch, so a
                            // replayed delete would fail everything rather than
                            // the one key that had already gone.
                            try {
                                ctx.remove(ctx.get(collection, doc.key));
                            } catch (DocumentNotFoundException notFound) {
                                if (!missingDeleteIsSuccess) {
                                    throw notFound;
                                }
                            }
                            break;
                        default:
                            // No transactional upsert verb exists: the documented
                            // pattern is get-then-insert-or-replace. The catch is
                            // narrow on purpose -- DocumentNotFoundException from
                            // ctx.get is the expected "new key" signal, and
                            // anything else must propagate so the attempt rolls
                            // back rather than being swallowed into an insert.
                            TransactionGetResult existing;
                            try {
                                existing = ctx.get(collection, doc.key);
                            } catch (DocumentNotFoundException notFound) {
                                existing = null;
                            }
                            if (existing == null) {
                                ctx.insert(collection, doc.key, doc.body);
                            } else {
                                ctx.replace(existing, doc.body);
                            }
                            break;
                    }
                }
            }, options);
        } catch (RuntimeException e) {
            // TransactionFailedException (rolled back) and
            // TransactionCommitAmbiguousException (commit may or may not have
            // landed) are both reported per document, because the caller's unit
            // of work here IS the batch. The ambiguous case is deliberately not
            // dressed up as success: the only honest answer is that it is
            // unknown, and the message says so.
            logger.log(Level.WARNING, "Transactional " + kind + " batch of "
                    + parsed.size() + " document(s) did not commit", e);
            failAll(inputs, response, e.getClass().getSimpleName(),
                    String.valueOf(e.getMessage()));
            return;
        }

        for (Parsed doc : parsed) {
            response.addEmptyResult(doc.input, OperationStatus.SUCCESS, "OK",
                    doc.applied.pastTense() + " " + doc.key + " (committed with "
                            + parsed.size() + " document(s) in one transaction)");
        }
    }

    private static void failAll(List<ObjectData> inputs, OperationResponse response,
            String code, String message) {
        for (ObjectData input : inputs) {
            response.addEmptyResult(input, OperationStatus.APPLICATION_ERROR, code, message);
        }
    }

    // ---- shared helpers ----------------------------------------------------

    private static String documentKey(ObjectData input, String documentIdField) {
        // Dynamic Document Properties are string-typed key/value pairs set by
        // a preceding Set Properties / Data Process shape -- see the research
        // doc's "Dynamic Document Properties (DDPs)" note.
        //
        // getUserDefinedProperties(), NOT getDynamicOperationProperties().
        // TrackedData exposes three different property maps and only this one
        // holds DDPs:
        //
        //   getUserDefinedProperties()       <- DDPs; a script sets these with
        //                                       document.dynamic.userdefined.<name>
        //   getDynamicProperties()           <- the document's standard properties
        //   getDynamicOperationProperties()  <- Dynamic OPERATION properties, a
        //                                       separate feature for overriding
        //                                       operation fields per document
        //
        // Reading the operation map compiled, deployed and ran; it simply
        // always came back null, so EVERY document failed with the
        // "Missing document key" message below -- which blames the caller for
        // not setting a property the caller had in fact set correctly.
        String value = input.getUserDefinedProperties().get(documentIdField);
        if (value == null || value.trim().isEmpty()) {
            throw new IllegalStateException(
                    "Missing document key: set the '" + documentIdField + "' dynamic document property "
                            + "before this shape (Operation field \"Document ID Property\")");
        }
        return value;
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

    /** An input with its key and mutation already decided, before any body is read. */
    private static final class Resolved {
        final ObjectData input;
        final String key;
        final MutationKind kind;

        Resolved(ObjectData input, String key, MutationKind kind) {
            this.input = input;
            this.key = key;
            this.kind = kind;
        }
    }

    private static final class Parsed {
        final ObjectData input;
        final String key;
        final MutationKind applied;
        /** Null for a DELETE, which carries no body. */
        final JsonObject body;

        Parsed(ObjectData input, String key, MutationKind applied, JsonObject body) {
            this.input = input;
            this.key = key;
            this.applied = applied;
            this.body = body;
        }
    }

    private static final class Outcome {
        final ObjectData input;
        final String documentKey;
        /** What was actually applied -- may differ per document when inferring. */
        final MutationKind applied;
        final Throwable error;

        Outcome(ObjectData input, String documentKey, MutationKind applied, Throwable error) {
            this.input = input;
            this.documentKey = documentKey;
            this.applied = applied;
            this.error = error;
        }
    }
}

package com.yourcompany.couchbase;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import com.boomi.connector.api.OperationResponse;
import com.boomi.connector.api.TrackedData;
import com.boomi.connector.api.OperationStatus;
import com.couchbase.transactions.AttemptContext;
import com.couchbase.transactions.TransactionDurabilityLevel;
import com.couchbase.transactions.Transactions;
import com.couchbase.transactions.config.PerTransactionConfig;
import com.couchbase.transactions.config.PerTransactionConfigBuilder;
import com.couchbase.transactions.config.TransactionConfigBuilder;

/**
 * Runs a whole batch inside one Couchbase transaction (the Use Transaction setting). Either every
 * document in the batch is written, or none is.
 *
 * <p>If any document fails, the transaction is rolled back. The failing document gets the real
 * error, and every other document gets APPLICATION_ERROR saying it was rolled back. A failure that
 * is not caused by one document, such as a server timeout, is reported on every document.
 */
final class TransactionalBatch {

    /** Writes one input document inside the transaction. Returns the key and the status word. */
    interface Step {
        Outcome apply(AttemptContext ctx, TrackedData input, Set<String> seenKeys) throws Exception;
    }

    /** Key and status ("created", "updated" or "deleted") of one document written by a step. */
    static final class Outcome {
        final String key;
        final String status;

        Outcome(String key, String status) {
            this.key = key;
            this.status = status;
        }
    }

    private TransactionalBatch() {
    }

    static void run(CouchbaseConnection connection, OperationResponse response, List<? extends TrackedData> inputs,
            TransactionDurabilityLevel durability, int transactionTimeoutSeconds, int kvTimeoutSeconds,
            boolean returnApplicationErrors, Step step) {
        TransactionConfigBuilder config = TransactionConfigBuilder.create()
                .expirationTime(Duration.ofSeconds(transactionTimeoutSeconds))
                .keyValueTimeout(Duration.ofSeconds(kvTimeoutSeconds));
        PerTransactionConfig perTransaction = PerTransactionConfigBuilder.create()
                .durabilityLevel(durability)
                .build();

        // The library may retry the lambda, so each attempt starts from empty state.
        final List<Outcome> outcomes = new ArrayList<>();
        final int[] failedAt = {-1};
        final Exception[] failure = {null};

        try (Transactions transactions = Transactions.create(connection.cluster(), config)) {
            transactions.run(ctx -> {
                outcomes.clear();
                failedAt[0] = -1;
                failure[0] = null;
                Set<String> seenKeys = new HashSet<>();
                for (int i = 0; i < inputs.size(); i++) {
                    try {
                        outcomes.add(step.apply(ctx, inputs.get(i), seenKeys));
                    } catch (Exception e) {
                        failedAt[0] = i;
                        failure[0] = e;
                        throw new IllegalStateException(e.getMessage(), e);
                    }
                }
            }, perTransaction);
        } catch (RuntimeException e) {
            reportRollback(response, inputs, failedAt[0], failure[0] != null ? failure[0] : e,
                    returnApplicationErrors);
            return;
        }

        for (int i = 0; i < inputs.size(); i++) {
            Outcome outcome = outcomes.get(i);
            String code = "created".equals(outcome.status) ? "201" : "200";
            response.addResult(inputs.get(i), OperationStatus.SUCCESS, code, "Document " + outcome.status,
                    CouchbaseConnection.statusPayload(response, outcome.key, outcome.status));
        }
    }

    private static void reportRollback(OperationResponse response, List<? extends TrackedData> inputs, int failedAt,
            Exception reason, boolean returnApplicationErrors) {
        if (CouchbaseConnection.isServerLevel(reason)) {
            throw CouchbaseConnection.serverError(reason);
        }
        for (int i = 0; i < inputs.size(); i++) {
            TrackedData input = inputs.get(i);
            if (failedAt < 0 || i == failedAt) {
                CouchbaseConnection.failDocument(response, input, reason, returnApplicationErrors);
            } else {
                CouchbaseConnection.rejectDocument(response, input, "409", "RolledBack",
                        "Rolled back: another document in this transaction failed", returnApplicationErrors);
            }
        }
    }
}

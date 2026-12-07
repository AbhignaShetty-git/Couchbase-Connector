package com.couchbase.boomi.connector;

/**
 * The three write shapes this connector exposes, and the KV verb behind each.
 *
 * <p>They differ only in what they do when the key's existence does not match
 * the caller's expectation, and that difference is the entire point of having
 * three instead of one:
 *
 * <ul>
 *   <li>{@link #CREATE} -> {@code insert}: fails with DocumentExistsException
 *       if the key is already there. Use it when a duplicate means the upstream
 *       sent something twice and you want to hear about it.</li>
 *   <li>{@link #UPDATE} -> {@code replace}: fails with
 *       DocumentNotFoundException if the key is absent. Use it when writing a
 *       document that must already exist, so a missing one is a real error
 *       rather than a silent insert.</li>
 *   <li>{@link #UPSERT} -> {@code upsert}: neither check. The right default for
 *       a replayable CDC feed, where the same change may legitimately arrive
 *       more than once.</li>
 * </ul>
 */
enum MutationKind {
    CREATE("Inserted"),
    UPDATE("Replaced"),
    UPSERT("Upserted"),
    DELETE("Deleted");

    private final String pastTense;

    MutationKind(String pastTense) {
        this.pastTense = pastTense;
    }

    String pastTense() {
        return pastTense;
    }

    /**
     * Map the value of the Mutation Type Document Property onto the write it asks for. The names are
     * INSERT (insert: fails if the key exists), REPLACE (replace: fails if the key is missing), UPSERT
     * (always writes) and DELETE (remove).
     *
     * <p>Returns null for anything else. The caller fails that document rather than guessing.
     */
    static MutationKind fromChangeType(String raw) {
        if (raw == null) {
            return null;
        }
        switch (raw.trim().toUpperCase()) {
            case "INSERT":
                return CREATE;
            case "REPLACE":
                return UPDATE;
            case "UPSERT":
                return UPSERT;
            case "DELETE":
                return DELETE;
            default:
                return null;
        }
    }
}

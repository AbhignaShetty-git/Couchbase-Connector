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
    CREATE("Created"),
    UPDATE("Updated"),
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
     * Map a CDC change-type code onto the mutation it implies.
     *
     * <p>The vocabulary is Postgres/Debezium's: {@code c} create, {@code u}
     * update, {@code d} delete, {@code r} read (the initial snapshot). Long
     * spellings are accepted too so a hand-built feed does not have to adopt
     * single letters.
     *
     * <p>{@code r}/read/snapshot maps to UPSERT, not CREATE, on purpose: a
     * snapshot row is a statement about current state, and a re-run of a
     * snapshot must not fail on rows it already loaded.
     *
     * <p>Returns null for anything unrecognised. The caller fails that document
     * rather than guessing -- silently defaulting an unknown change type to
     * UPSERT would turn a malformed feed into invented writes.
     */
    static MutationKind fromChangeType(String raw) {
        if (raw == null) {
            return null;
        }
        String v = raw.trim().toLowerCase();
        if (v.isEmpty()) {
            return null;
        }
        if (v.equals("c") || v.equals("i") || v.equals("create") || v.equals("insert")) {
            return CREATE;
        }
        if (v.equals("u") || v.equals("update")) {
            return UPDATE;
        }
        if (v.equals("d") || v.equals("delete")) {
            return DELETE;
        }
        if (v.equals("r") || v.equals("read") || v.equals("snapshot") || v.equals("upsert")) {
            return UPSERT;
        }
        return null;
    }
}

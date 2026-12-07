# boomi-couchbase-connector

A custom Boomi **Connector SDK** connector for Couchbase, built on the
Couchbase Java SDK instead of hand-built SQL++ over the generic HTTP
connector. See
[`docs/connector-deployment-research.md`](../docs/connector-deployment-research.md)
for the architecture research this implementation follows; comments
throughout the source point back to specific sections of it.

## Why this exists

This connector was extracted from a larger Boomi CDC platform project, where
Couchbase was originally reached through Boomi's generic HTTP connector:
N1QL statements built as request bodies, POSTed to the Query REST endpoint
(a `CB-SQLPP-Execute` operation in that platform's process definitions).
That path has a real, documented failure mode --
`assertQuerySuccess.groovy` exists only because **Couchbase returns HTTP 200
on a failed statement**, so without that Data Process step the Try/Catch in
the process never fires and a lost batch advances the CDC cursor anyway.

This connector removes that whole class of bug by talking to Couchbase
through its own SDK: KV operations report success/failure per document
(there is no "200 with an error body" to mis-parse), and the query path uses
real bind parameters instead of string-built SQL++.

## What's implemented

| Boomi operation type | Class | Couchbase mechanism |
|---|---|---|
| Browse | `CouchbaseBrowser` | `system:keyspaces` for object types, `system:indexes` for index metadata, `ConnectionTester` for Test Connection |
| CREATE (sink) | `CouchbaseCreateOperation` | KV `insert` -- an existing key fails that document rather than overwriting it |
| UPDATE (sink) | `CouchbaseUpdateOperation` | KV `replace` -- a missing key fails that document rather than creating it |
| UPSERT (sink) | `CouchbaseUpsertOperation` | KV `upsert`, neither check |
| DELETE (sink) | `CouchbaseDeleteOperation` | KV `remove`; "already deleted" is idempotent-success by default |
| GET (source) | `CouchbaseGetOperation` | KV `get` by document key |
| QUERY (source) | `CouchbaseQueryOperation` | Parameterized SQL++, `adhoc(false)`, filter tree translated to bind parameters (never string-concatenated) |

CREATE / UPDATE / UPSERT share `CouchbaseWriteOperation`: they differ only in
the KV verb and in which existence mismatch they treat as an error.

### Inferring the mutation from the data

Set **Infer Mutation From Property** to the name of a Dynamic Document Property
carrying each document's CDC change type, and one connector shape handles a
mixed stream: `c`/`i` insert, `u` replace, `d` remove, `r` (snapshot) upsert.
The shape's own operation becomes just an entry point. An unrecognised value
fails that document rather than defaulting -- turning an unknown change type
into an upsert would invent writes out of a malformed feed.

Changes for the **same key are applied in input order**; concurrency is kept
only across different keys. This is load-bearing, not a nicety: a CDC batch
carrying insert-then-update-then-delete for one row, run flat out, reliably
leaves the row present with its pre-update body because the delete and the
update both lose the race to the insert. That was a real defect, caught by
`scripts/verify-connector-infer.sh` before it was fixed.

### Transactions

**Use Transaction** runs the whole batch as one Couchbase distributed ACID
transaction -- including a mixed batch of inferred inserts, replaces and
removes. It is off by default, and the default is right for idempotent CDC.
What it trades away, all enforced by the implementation rather than just
documented:

- **Partial success stops existing.** Every document gets the same verdict.
- **Writes become sequential.** A `TransactionAttemptContext` is not safe to
  drive from several threads, so Batch Concurrency is ignored.
- **Durability moves** to the transaction, via `TransactionOptions`.
- **An ambiguous commit is reported as failure**, not success. The only honest
  answer when `TransactionCommitAmbiguousException` is thrown is that it is
  unknown.

The Couchbase `Cluster` is cached per connection identity in a
`ConnectorCache` subclass (`CouchbaseClusterCache`) and lives for the Atom
JVM's lifetime -- see that class's Javadoc for why it has to disconnect
explicitly rather than rely on any cache-eviction callback (there isn't
one).

## What's *not* implemented (be aware before you rely on this)

- **Boomi's dedicated Delete SHAPE cannot reach `CouchbaseDeleteOperation`.**
  The operation is implemented and correct, but a Delete shape needs Object IDs,
  and with no ID parameters configured the platform tries to parse them out of
  the input documents as XML and fails before the connector is called:
  `ConnectorException: Object IDs are required` / `SAXParseException: Content is
  not allowed in prolog`. Wiring it up needs a per-document Object ID parameter
  on the shape, and boomictl's parameter vocabulary has no dynamic *document*
  property source to bind one to. Deletes driven by **Infer Mutation From
  Property** avoid this entirely -- they arrive as ordinary documents in an
  UpdateRequest and never touch Boomi's ObjectId path -- which is how the
  verification suite covers delete.
- **No sub-document/partial update.** UPDATE replaces the whole document, and
  there is no CAS field, so a read-modify-write against concurrent writers is
  not safe here.

- **Query filter operators**: `CouchbaseQueryOperation.mapOperator()` only
  handles `EQUALS`, `NOT_EQUALS`, `GREATER_THAN(_OR_EQUAL[S])`,
  `LESS_THAN(_OR_EQUAL[S])`, and `LIKE`. It throws on anything else rather
  than guessing. Boomi's canonical operator-id set for a connector-declared
  filter has not been confirmed against a live Atom UI -- extend the switch
  once you've seen what a real Query shape actually sends.
- **Index-aware field picklists in the Browse UI.** `ObjectDefinitions`
  exposes a `getOperationFields()` list (`com.boomi.connector.api.ui.
  BrowseField`) that looks like the right place to surface "only fields
  with a supporting index" as a picklist when building a Query shape.
  `IndexMetadata` already loads everything needed (`system:indexes`
  `index_key`/`condition`/`state`) -- wiring it into `BrowseField` is the
  natural next step, just not done here.
- **Selected-field projection.** Query always does `SELECT keyspace_alias.*`
  (the whole document); `OperationContext#getSelectedFields()` is not yet
  used to build a partial projection.
- **No Listen operation.** This repo's CDC signal comes from Postgres, not
  Couchbase, so only the sink (write-to-Couchbase) and a basic source
  (read-from-Couchbase) directions were built.

## Building

```bash
cd connector-couchbase
gradle build    # or ./gradlew build once you've run `gradle wrapper` locally
```

`build.gradle` resolves the Connector SDK from the **public** S3-hosted
Maven repo Boomi publishes releases to
(`https://boomisdk.s3.amazonaws.com/releases`) -- no partner account or
special credentials needed to build, only to *upload* the result (see
Deploying). Pinned versions live in `gradle.properties`; they were verified
present in that repo's `maven-metadata.xml` and this project's Java sources
were **compiled and type-checked against the actual downloaded jars**
(`connector-sdk-api` 2.31.0, `connector-sdk-util` 2.31.0, `common-sdk`
1.1.11, `boomi-util` 3.0.14, `java-client`/`core-io` 3.12.2) as part of
writing them -- this is real, verified API usage, not guessed from
documentation alone.

`gradle build` packages `build/distributions/*.zip`:
`META-INF/connector-config.xml`, `META-INF/connector-descriptor.xml`, and
`META-INF/MANIFEST.MF` (the plain, standard-header manifest the upload
endpoint itself reads -- see "Deploying") all at the archive root's
`META-INF/`, this connector's classes plus every runtime dependency
(Couchbase SDK, Reactor, its shaded Netty/Jackson) under `lib/`. Both
`connector-config.xml` *and* `connector-descriptor.xml` have to be directly
under `META-INF/` in the outer zip -- confirmed the hard way, see
"Deploying" below; a jar-classpath copy of `connector-descriptor.xml`
alone is not enough for this specific endpoint, whatever the Atom's own
loader would have accepted. `strictClassLoading="true"` in
`connector-config.xml` means all of that rides inside the CAR instead of
resolving against the Atom's own `/lib` -- see the research doc, section 4,
for why that matters specifically for Couchbase's shaded Netty.

## Deploying

**Status: step 1 done.** This connector was uploaded to Couchbase's own
Boomi partner account (`couchbase-IA7NMW`) via `scripts/publish_connector.py`
on 2026-09-08 and confirmed live with a `200` from the Connector Deployment
API:

```
name:               Couchbase Connector
groupType:          couchbase-IA7NMW-couchb
classificationType: couchbase-IA7NMW-couchb-dev   <- use this as connectorType
                                                       when building a Connection
classification:     dev
version:            1
visibility:         PRIVATE                        <- no Boomi approval needed
strictClassLoading: true
connectorSDKVersion: 2.31.0
```

`classificationType` is the connector's opaque, permanent API identifier
(same role as the built-in connectors `python3 -m boomictl connectors`
lists) -- that's the value a Connection component's `connectorType` needs.
Note that `boomictl connectors` itself does *not* show this connector even
now; that command queries a different, standard-Platform-API listing that
apparently doesn't reflect custom private SDK connectors, at least not
immediately -- it is not evidence of anything having gone wrong.

**What getting there actually took**, since it differs from what the
research doc and the reference connector project implied:

- The endpoint is `POST /{accountId}/ConnectorArchive/upload`,
  `multipart/form-data`, field `connectorArchive` (+ optional
  `sha256Checksum`) -- confirmed from developer.boomi.com's API reference,
  not from a worked example (none was found).
- **First attempt** (hand-rolled `urllib`, 120s socket timeout): the ~30MB
  upload outlived the read timeout waiting for the server's response.
  Re-running with a longer timeout (600s) was safe -- the failed attempt
  never got far enough to create anything server-side.
- **Second attempt**: a real `500` --
  `"Could not find any valid connector descriptor file. Expecting config
  file to be located at META-INF/connector-descriptor.xml in the archive
  file."` This is what actually pinned down the archive layout above; the
  reference connector's `build.gradle` only explicitly copies
  `connector-config.xml` into `META-INF/` and relies on
  `connector-descriptor.xml` merely riding inside its jar's classpath
  resources, which this endpoint's own archive-layout check does not
  accept. `build.gradle` here now copies both.
- **Third attempt**: `200`, the JSON above.

Remaining steps, not yet attempted:

1. Share it as a Resource to the account group containing your child
   account(s) -- documented only as a UI procedure
   (Settings > Account Groups > Resources tab); whether the `AccountGroup`
   Platform API's `Resources` array accepts this programmatically is the
   one thing the research doc flags as genuinely unverified.
2. Deploy the Atom container from the **RHEL** variant
   (`boomi/atom:...-rhel`), not Alpine -- Couchbase's Netty native
   transport needs glibc and will fail to bootstrap on musl.
3. Build an actual Connection component against
   `classificationType: couchbase-IA7NMW-couchb-dev` and exercise Browse /
   Upsert / Query for real -- nothing above proves the *connector's own
   code* is correct at runtime, only that the archive was accepted and
   registered.

## RBAC on the Couchbase user

Grant this connector's Couchbase user:

- **Query Select** on the target bucket/scope/collection(s),
- **Query System Catalog** (Browse reads `system:indexes` and
  `system:keyspaces` -- without this role, Browse fails outright, since it
  always runs against this same connection, on the Atom, per
  `requireConnectionForBrowse="true"`),
- the KV roles needed for whichever of Upsert/Delete/Get you actually use.

Do **not** grant **Query Use Sequential Scans**, and do **not** create a
primary index on production keyspaces. With both withheld, a Query
operation whose filter has no supporting secondary index *fails* instead of
silently falling back to a full scan -- a structural guardrail enforced at
the database layer, not just in this connector's code. `CouchbaseBrowser`
logs a warning at Browse time if a keyspace has no secondary index at all,
but the RBAC grants are what actually make full scans impossible.

## Credentials per child account

Set a placeholder password on the shared connector template; override the
real one per environment via the Platform API's `EnvironmentExtensions`
object (`usesEncryption=true`, `encryptedValueSet=true`), through the
Partner API's `overrideAccount` against each child -- see the research doc,
section 5. No real credential should live in the connection component
that gets shared to every child account.

# Couchbase Connector for Boomi

A custom Boomi connector for Couchbase, built with the Boomi Connector SDK
(2.31.0) and the Couchbase Java SDK (3.12.2).

Each document reports its own success or failure, so a failed write can't be
mistaken for a success.

## Contents

- [Operations](#operations)
- [Connection settings](#connection-settings)
- [Operation settings](#operation-settings)
- [Runtime properties](#runtime-properties)
- [Mutations from the data](#mutations-from-the-data)
- [Certificates and TLS](#certificates-and-tls)
- [Build](#build)
- [Couchbase permissions](#couchbase-permissions)

## Operations

- **CREATE**: inserts a new document. Fails if the key already exists, unless **Raise on Key Already Exists** is off.
- **UPSERT**: inserts the document, or replaces it if the key already exists.
- **INFER_FROM_DOCUMENT_PROPERTY**: applies insert, update, delete, or upsert based on each document's change type. See [Mutations from the data](#mutations-from-the-data).
- **GET**: reads one document by its key.
- **UPDATE**: replaces an existing document. Fails if the key doesn't exist.
- **DELETE**: removes a document. A missing key counts as success, unless **Raise on Key Not Found** is on.
- **QUERY**: runs a filtered SQL++ query and returns whole documents.

## Connection settings

| Field | What it does |
|---|---|
| Connection String | The cluster address. Use `couchbases://` for TLS. |
| Auth Type | **Basic** (username and password) or **Client Certificate authentication**. |
| Username, Password | Used with Basic auth. The password is stored encrypted. |
| Client Certificate | A private certificate, with its key. Used with Client Certificate authentication. |
| Use SSL | Turns TLS on. Required for either certificate option. |
| Certificate | The CA certificate that signed the Couchbase server certificate. Optional. Leave it empty to use the default trust. |
| Bucket | The default bucket for every operation on this connection. |
| KV, Query, and Connect timeouts | Connection-wide defaults. A single operation can set its own KV timeout. |
| Retry Strategy | How the SDK retries transient failures. |

## Operation settings

| Field | What it does |
|---|---|
| Scope, Collection | The target scope and collection. |
| Durability Level | KV durability for writes. |
| Document ID Field | The document field that holds the key. |
| Expiration (seconds) | Document expiry on write. |
| Raise on Key Already Exists | Create only. Fails a document whose key already exists. |
| Raise on Key Not Found | Delete only. Fails a document whose key is missing. |
| Mutation Type Document Property Name | Names the document property that carries the change type. See [Mutations from the data](#mutations-from-the-data). |
| Target Document Structure | A sample JSON document that defines the object's shape. |

## Runtime properties

These can be set at runtime, so a parent process can point an operation at a
different target:

- **Bucket**
- **Scope**
- **Collection**

## Mutations from the data

Set **Mutation Type Document Property Name** to a document property holding each
document's CDC change type. One connector shape can then handle a mixed stream:

| Value | Action |
|---|---|
| `INSERT` | Insert. Fails if the key already exists. |
| `REPLACE` | Replace. Fails if the key doesn't exist. |
| `UPSERT` | Insert or replace, whether or not the key exists. |
| `DELETE` | Remove the document. |

Values are case-insensitive, and surrounding spaces are ignored. A missing or
unrecognized value fails that document. It is not treated as an upsert.

Changes to the **same key are applied in input order**. Concurrency applies
only across different keys. This prevents an insert, update, and delete for one
row from racing each other.

## Certificates and TLS

Certificate pickers list only components of their own type:

- **Client Certificate** lists private certificates (components with a key).
- **Certificate** lists public certificates (CA-only components).

To verify the server, create a **Public Certificate (X.509)** component in Boomi
for the CA that signed the server certificate, then select it in
**Certificate**. To authenticate the client, select a private certificate in
**Client Certificate** and set Auth Type to Client Certificate authentication.

Both certificate options require **Use SSL**. Client certificate authentication
also needs a `couchbases://` connection string.

## Build

The Gradle project is at the repository root:

```bash
./gradlew distZip
```

Dependencies come from Boomi's public SDK repository
(`https://boomisdk.s3.amazonaws.com/releases`), so building needs no partner
account. Versions are pinned in `gradle.properties`.

The archive is written to `build/distributions/` and contains:

- `META-INF/connector-descriptor.xml`, `META-INF/connector-config.xml`, and
  `META-INF/MANIFEST.MF`. The upload requires the descriptor at this location.
- `lib/`: the connector's classes and their runtime dependencies. The connector
  config sets `strictClassLoading="true"`, so these load from the archive.

If Gradle can't download dependencies (for example, a `PKIX` certificate error
behind a corporate proxy), assemble the archive by hand. Compile
`src/main/java` with `javac --release 8` against the SDK jar, then package the
classes, the dependency jars, and the three `META-INF` files with `jar` and `zip`.

## Couchbase permissions

Give the connector's Couchbase user:

- **Query Select** on the target bucket, scopes, and collections.
- **Query System Catalog**. Browse reads `system:keyspaces` and `system:indexes`
  with the connection's credentials, and fails without this role.
- The KV roles for the operations you use: Upsert, Delete, and Get.

Don't grant **Query Use Sequential Scans**, and don't create a primary index on
production keyspaces. Then a Query with no supporting secondary index fails
instead of scanning every document. Browse logs a warning when a keyspace has no
secondary index.

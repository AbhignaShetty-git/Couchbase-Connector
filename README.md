# boomi-couchbase-connector

A custom Boomi **Connector SDK** connector for Couchbase, plus `boomictl`, a
dependency-free Python CLI for declaring Boomi integrations as JSON and
applying them to the Platform API. Both were extracted from a larger Boomi
CDC platform project; this repo keeps just the two pieces that are useful on
their own.

| Component | What it is |
|---|---|
| [`connector-couchbase/`](connector-couchbase/) | A Java Connector SDK connector that talks to Couchbase through its own SDK (KV ops + parameterized SQL++) instead of hand-built N1QL over the generic HTTP connector. Supports CREATE/UPDATE/UPSERT/DELETE/GET/QUERY, mixed-mutation inference from a CDC-style change-type field, and Couchbase distributed ACID transactions. |
| [`boomictl/`](boomictl/) | A Python package/CLI (`python3 -m boomictl`) that turns a JSON manifest into the Connection/Operation/Profile/Map/Process XML the AtomSphere Platform API expects, and reads it back the other way (`export` → `adopt`). Used here to build and deploy integrations that use the connector, and to publish the connector itself. |

See each directory's own README for details. [`docs/connector-deployment-research.md`](docs/connector-deployment-research.md)
has the background research on distributing a custom connector from a Boomi
partner account to child sub-accounts, which the connector's implementation
and `scripts/publish_connector.py` follow.

## Repository layout

```
.
├── connector-couchbase/   the Java connector (Gradle project)
│   ├── src/main/java/...   CouchbaseConnector + Browse/CREATE/UPDATE/UPSERT/DELETE/GET/QUERY operations
│   ├── src/main/resources/ connector-config.xml, connector-descriptor.xml, MANIFEST.MF
│   ├── icon/                connector icon (SVG source + preview PNGs) + its own publish script
│   ├── scripts/              publish_connector.py, publish_icon.py (upload CAR / icon to Boomi)
│   └── build.gradle, gradle.properties, settings.gradle, gradlew
├── boomictl/              the Python package (manifest.py, components.py, api.py, cli.py, ...)
├── tests/                 boomictl's unit suite (no network, no credentials) + fixtures
└── docs/                  background research referenced by the connector's README
```

## Prerequisites

- **Java 17+**: the Gradle wrapper (`./gradlew`) downloads everything else — the Connector SDK
  jars come from Boomi's public S3-hosted Maven repo, no partner account needed to *build*. Only
  *uploading* the result needs real credentials.
- **Python 3.10+** for `boomictl` — no third-party packages, standard library only.

## Building the connector

```bash
cd connector-couchbase
./gradlew build
```

This produces `build/distributions/boomi-couchbase-connector-<version>.zip` — the connector
archive (CAR) ready to upload. See [`connector-couchbase/README.md`](connector-couchbase/README.md)
for what's implemented, what isn't, and the exact archive layout Boomi's upload endpoint requires.

## Running the boomictl tests

```bash
python3 -m unittest discover -s tests -v
```

No network access or Boomi credentials required — the suite drives `boomictl` against an
in-process mock of the AtomSphere API (`tests/mock_boomi_api.py`).

## Using boomictl

```bash
export BOOMI_ACCOUNT_ID=your-account-ABC123
export BOOMI_USER='BOOMI_TOKEN.you@example.com'
export BOOMI_API_TOKEN='...'

python3 -m boomictl whoami
python3 -m boomictl inspect  tests/fixtures/cdc-watermark.json
python3 -m boomictl apply    tests/fixtures/cdc-watermark.json --dry-run
python3 -m boomictl export   <componentId> -o exports/<componentId>.xml
python3 -m boomictl adopt    exports/<componentId>.xml --key my_key
python3 -m boomictl connectors --filter couchbase
```

`tests/fixtures/cdc-watermark.json` is a complete, realistic manifest (connections, profiles, a
field-mapping map, and a branching process DAG) kept as a test fixture — see
[`tests/fixtures/README.md`](tests/fixtures/README.md) — and doubles as a worked example of the
manifest format. Credentials always come from the environment, never from flags, since flags land
in shell history and `ps` output.

## Publishing the connector to Boomi

```bash
cp .env.example .env && $EDITOR .env   # fill in BOOMI_ACCOUNT_ID / BOOMI_USER / BOOMI_API_TOKEN -- .env is gitignored

cd connector-couchbase
./gradlew build
set -a; . ../.env; set +a
python3 scripts/publish_connector.py build/distributions/boomi-couchbase-connector-<version>.zip --execute
python3 scripts/publish_icon.py <classificationType> --execute
```

Both scripts print the exact request (dry-run by default) and require `--execute` to actually
touch the account. See [`connector-couchbase/README.md`](connector-couchbase/README.md#deploying)
for the full deployment story, including the archive-layout gotcha that cost three upload attempts
to pin down, and [`connector-couchbase/icon/README.md`](connector-couchbase/icon/README.md) for the
icon upload's own constraints.

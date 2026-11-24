# Test fixtures

`cdc-watermark.json` is a complete boomictl manifest kept here **only** as a
test input. It is not deployed and is not part of the POC.

It lives here rather than in `integrations/` because the suite needs a manifest
that exercises boomictl features the shipping pipeline does not use — a Map
shape with field mappings, a branching DAG, and a watermark that must advance
only after an assert succeeds. Pointing those tests at
`integrations/pg-cdc-to-couchbase.json` instead would either weaken them to
what that four-shape process happens to contain, or couple the suite to a file
that exists to be deployed, not to be asserted on.

The Groovy under `scripts/` is here for the same reason: `${file:...}`
references resolve relative to the manifest, so the fixture has to carry its
own.

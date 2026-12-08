# Connector icon

`couchbase-connector.svg` is the source and the thing that actually gets
uploaded — Boomi wants SVG. The PNGs are only for previewing how the mark holds
up when the platform scales it down:

```bash
for s in 16 32 64 128 256; do
  rsvg-convert -w $s -h $s couchbase-connector.svg -o couchbase-connector-$s.png
done
```

## Uploading

```bash
cp ../.env.example ../.env && $EDITOR ../.env   # fill in BOOMI_ACCOUNT_ID / BOOMI_USER / BOOMI_API_TOKEN -- .env is gitignored, skip if you already have one

set -a; . ../.env; set +a
python3 scripts/publish_icon.py couchbase-IA7NMW-couch2-dev --execute
```

That posts to the Connector **Management** API — a different surface from the
CAR upload in `publish_connector.py`, which is the Connector *Deployment* API:

```
POST /{accountId}/ConnectorIcon/{classificationType}/upload
multipart/form-data; part `connectorIcon` (+ optional `sha256Checksum`)
```

Constraints, all enforced server-side and all checked locally first by the
script so a rejection is legible: SVG, under 100KB, and the file must begin
with `<svg` — an XML declaration or a leading comment fails the structure
check. A success returns the body `{true}`. `GET` the same path without
`/upload` reads back exactly what is stored, which is the only way to confirm
it landed without opening the UI.

### The icon URL is cached until 2094

`GET .../ConnectorIcon/{classificationType}` comes back as:

```
Content-Type: image/svg+xml
Expires: Mon, 04 Oct 2094 14:47:43 GMT
```

Far-future `Expires`, no `ETag`, no `Cache-Control: no-cache`. So a browser
that requested this URL while the connector still had no icon has cached that
answer effectively forever, and uploading one afterwards does not dislodge it.
A 200 from the upload and a correct `GET` prove the platform has it; they
prove nothing about what a given browser will draw.

After a first upload, or after replacing an icon, force revalidation:
hard-reload (Cmd/Ctrl+Shift+R), or open the platform in a private window.
Budget for this when changing the artwork later, too -- everyone who has
already loaded the old one keeps it until their cache is cleared.

**The icon belongs to one `classificationType`, not to the connector by name.**
Every CAR upload mints a *new* connector, so a newly published build starts
with no icon and needs this run again against its new `classificationType`.

`ConnectorGroupIcon`, the group-level equivalent the API overview lists next to
`ConnectorIcon`, is not addressable on this account — it answers
`Unknown objectType for get operation`, and its `/upload` path rejects both
POST and PUT with a 405. Only the per-connector icon is set here.

## On the artwork

Deliberately *not* a copy of the Couchbase wordmark or the official logo file:
a plain droplet-and-bars mark in Couchbase red, drawn here, safe to edit. No
interior detail finer than about 6px at 128, so it survives being scaled to a
16px row icon. Swap in the real brand asset if this connector is ever published
beyond a private account — at which point brand review, not this file, is the
authority.

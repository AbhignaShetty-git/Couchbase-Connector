#!/usr/bin/env python3
"""Upload the connector's icon via the Connector MANAGEMENT API.

A different API from scripts/publish_connector.py's, despite sharing a base
URL. That one uploads the CAR (Connector *Deployment* API); this one sets the
icon shown against the connector:

    POST /{accountId}/ConnectorIcon/{classificationType}/upload

multipart/form-data, part `connectorIcon` (+ optional `sha256Checksum`).
Per developer.boomi.com's ConnectorIcon reference the file should be SVG, must
begin with `<svg` (the structure is validated server-side), and must be under
100KB. A 200 returns the body `{true}`; GET the same path without `/upload`
to read back what is stored.

Note that the icon is addressed by classificationType, so it belongs to one
published connector. Every CAR upload mints a NEW connector (that endpoint has
no update operation and rejects a duplicate display name), so a newly
published build starts with no icon and needs this run again against its new
classificationType.

`ConnectorGroupIcon`, the group-level equivalent listed in the API overview,
answers "Unknown objectType for get operation" on this account -- it is not
addressable here, so only the per-connector icon is set.

Same credential source and same dry-run-by-default posture as
publish_connector.py.
"""

from __future__ import annotations

import argparse
import base64
import hashlib
import os
import sys
import urllib.error
import urllib.request
import uuid

DEFAULT_BASE_URL = "https://api.boomi.com/connector/api/rest/v1"
MAX_BYTES = 100_000


def die(msg: str) -> None:
    print(f"error: {msg}", file=sys.stderr)
    sys.exit(1)


def main() -> int:
    ap = argparse.ArgumentParser(description=__doc__,
                                 formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("classification_type",
                    help="e.g. couchbase-IA7NMW-couch2-dev -- from the CAR upload response")
    ap.add_argument("icon", nargs="?", default="icon/couchbase-connector.svg")
    ap.add_argument("--execute", action="store_true",
                    help="actually upload; without it, prints the request and exits")
    ap.add_argument("--base-url", default=DEFAULT_BASE_URL)
    ap.add_argument("--timeout", type=int, default=180)
    args = ap.parse_args()

    if not os.path.isfile(args.icon):
        die(f"{args.icon} does not exist")
    with open(args.icon, "rb") as f:
        blob = f.read()

    # Check locally what the server checks, so a rejection is legible here
    # rather than as an opaque 400/500 after a round trip.
    if len(blob) > MAX_BYTES:
        die(f"{args.icon} is {len(blob):,} bytes; the limit is {MAX_BYTES:,}")
    if not blob.lstrip()[:4] == b"<svg":
        die(f"{args.icon} must begin with '<svg' -- an XML declaration or comment "
            f"before it fails the server-side structure check")

    account = os.environ.get("BOOMI_ACCOUNT_ID", "")
    user = os.environ.get("BOOMI_USER", "")
    token = os.environ.get("BOOMI_API_TOKEN", "")
    missing = [n for n, v in (("BOOMI_ACCOUNT_ID", account), ("BOOMI_USER", user),
                              ("BOOMI_API_TOKEN", token)) if not v]
    if missing:
        die(f"missing environment variables: {', '.join(missing)} -- "
            f"source .env first (set -a; . ./.env; set +a)")

    digest = hashlib.sha256(blob).hexdigest()
    url = f"{args.base_url}/{account}/ConnectorIcon/{args.classification_type}/upload"

    boundary = f"----boomi-icon-{uuid.uuid4().hex}"
    parts = [
        (f"--{boundary}\r\n"
         f'Content-Disposition: form-data; name="sha256Checksum"\r\n\r\n'
         f"{digest}\r\n").encode(),
        (f"--{boundary}\r\n"
         f'Content-Disposition: form-data; name="connectorIcon"; '
         f'filename="{os.path.basename(args.icon)}"\r\n'
         f"Content-Type: image/svg+xml\r\n\r\n").encode(),
        blob,
        f"\r\n--{boundary}--\r\n".encode(),
    ]
    body = b"".join(parts)

    print(f"  POST {url}")
    print(f"  connectorIcon: {args.icon} ({len(blob):,} bytes, sha256={digest})")
    if not args.execute:
        print("\n  dry run -- nothing sent. Re-run with --execute to upload.")
        return 0

    req = urllib.request.Request(
        url, data=body, method="POST",
        headers={
            "Authorization": "Basic " + base64.b64encode(
                f"{user}:{token}".encode()).decode("ascii"),
            "Content-Type": f"multipart/form-data; boundary={boundary}",
            "Accept": "application/json",
        })
    try:
        with urllib.request.urlopen(req, timeout=args.timeout) as resp:
            print(f"\n  <- {resp.status} {resp.read().decode('utf-8', 'replace')}")
    except urllib.error.HTTPError as e:
        print(f"\n  <- {e.code}", file=sys.stderr)
        print(e.read().decode("utf-8", "replace"), file=sys.stderr)
        return 1
    except urllib.error.URLError as e:
        die(f"connection failed: {e.reason}")
    return 0


if __name__ == "__main__":
    sys.exit(main())

#!/usr/bin/env python3
"""Upload the connector CAR to Boomi via the Connector Deployment API.

This is a DIFFERENT API surface than boomictl/api.py's Client: that one
talks to the standard Platform API (`api.boomi.com/api/rest/v1`, JSON/XML
component objects). This talks to the Connector Deployment API
(`api.boomi.com/connector/api/rest/v1`), which is multipart/form-data and
has exactly one operation relevant here:

    POST /{accountId}/ConnectorArchive/upload

Same credential source (.env's BOOMI_ACCOUNT_ID / BOOMI_USER /
BOOMI_API_TOKEN, same "BOOMI_TOKEN.<email>" Basic-auth convention as
boomictl.api.Client) and the same safety posture: dry-run by default,
prints the exact request it would make, and requires an explicit --execute
to actually touch the account. See
../README.md, "Deploying", and
"docs/connector-deployment-research.md (repo root)", section 1.

Per the ConnectorArchive API reference (developer.boomi.com/docs/api/
connectors/ConnectorArchive): requires the CONNECTOR_SUBMISSION privilege
and the CONNECTOR_ADMINISTRATION feature on the account, and the zip must
contain a META-INF/MANIFEST.MF with at least a display-name. The exact
MANIFEST.MF header spelling used here (Display-Name / Classification /
Connector-Version) follows standard Java manifest header convention; it is
NOT independently confirmed against a live upload, since doing so is
exactly the live call this script gates behind --execute.
"""

from __future__ import annotations

import argparse
import base64
import hashlib
import mimetypes
import os
import sys
import urllib.error
import urllib.request
import uuid

DEFAULT_BASE_URL = "https://api.boomi.com/connector/api/rest/v1"


def die(msg: str) -> None:
    print(f"error: {msg}", file=sys.stderr)
    sys.exit(1)


def warn(msg: str) -> None:
    print(f"warning: {msg}", file=sys.stderr)


def build_multipart(archive_path: str, sha256: str) -> tuple[bytes, str]:
    boundary = f"----boomi-publish-{uuid.uuid4().hex}"
    filename = os.path.basename(archive_path)
    content_type = mimetypes.guess_type(filename)[0] or "application/zip"

    with open(archive_path, "rb") as f:
        file_bytes = f.read()

    parts: list[bytes] = []

    def field(name: str, value: str) -> None:
        parts.append(
            (f"--{boundary}\r\n"
             f'Content-Disposition: form-data; name="{name}"\r\n\r\n'
             f"{value}\r\n").encode("utf-8"))

    field("sha256Checksum", sha256)

    parts.append(
        (f"--{boundary}\r\n"
         f'Content-Disposition: form-data; name="connectorArchive"; filename="{filename}"\r\n'
         f"Content-Type: {content_type}\r\n\r\n").encode("utf-8"))
    parts.append(file_bytes)
    parts.append(f"\r\n--{boundary}--\r\n".encode("utf-8"))

    return b"".join(parts), boundary


def main() -> int:
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("archive", help="path to the connector CAR zip, e.g. build/distributions/boomi-couchbase-connector-0.1.0.zip")
    ap.add_argument("--execute", action="store_true",
                     help="actually perform the upload against the live account. Without this flag, "
                          "prints the exact request (method, URL, headers with the token redacted, "
                          "and a summary of the multipart body) and exits without sending it.")
    ap.add_argument("--base-url", default=DEFAULT_BASE_URL)
    ap.add_argument("--timeout", type=int, default=600,
                     help="socket read timeout in seconds (default 600 -- the archive is ~30MB and the "
                          "server does real work -- jar scanning, manifest parsing -- before responding)")
    args = ap.parse_args()

    if not os.path.isfile(args.archive):
        die(f"{args.archive} does not exist -- build it first")

    account = os.environ.get("BOOMI_ACCOUNT_ID", "")
    user = os.environ.get("BOOMI_USER", "")
    token = os.environ.get("BOOMI_API_TOKEN", "")

    missing = [n for n, v in (("BOOMI_ACCOUNT_ID", account), ("BOOMI_USER", user), ("BOOMI_API_TOKEN", token)) if not v]
    if missing:
        die(f"missing environment variables: {', '.join(missing)} -- source .env first (set -a; . ./.env; set +a)")
    if not user.startswith("BOOMI_TOKEN."):
        warn(f"BOOMI_USER is '{user}' -- when using an API token this must be 'BOOMI_TOKEN.{user}'. "
             f"A 401 here looks like a bad password.")

    with open(args.archive, "rb") as f:
        digest = hashlib.sha256(f.read()).hexdigest()

    url = f"{args.base_url}/{account}/ConnectorArchive/upload"
    body, boundary = build_multipart(args.archive, digest)
    auth = "Basic " + base64.b64encode(f"{user}:{token}".encode("utf-8")).decode("ascii")

    print(f"  POST {url}")
    print(f"  Authorization: Basic <redacted>")
    print(f"  Content-Type: multipart/form-data; boundary={boundary}")
    print(f"  connectorArchive: {args.archive} ({len(body):,} bytes multipart body, sha256={digest})")

    if not args.execute:
        print("\n  dry run -- nothing sent. Re-run with --execute to actually upload to this account.")
        return 0

    req = urllib.request.Request(
        url, data=body, method="POST",
        headers={
            "Authorization": auth,
            "Content-Type": f"multipart/form-data; boundary={boundary}",
            "Accept": "application/json",
        },
    )
    try:
        with urllib.request.urlopen(req, timeout=args.timeout) as resp:
            text = resp.read().decode("utf-8", "replace")
            print(f"\n  <- {resp.status}")
            print(text)
    except urllib.error.HTTPError as e:
        body_text = e.read().decode("utf-8", "replace")
        print(f"\n  <- {e.code}", file=sys.stderr)
        print(body_text, file=sys.stderr)
        return 1
    except urllib.error.URLError as e:
        die(f"connection failed: {e.reason}")

    return 0


if __name__ == "__main__":
    sys.exit(main())
